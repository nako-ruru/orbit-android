#include <jni.h>
#include <atomic>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include "logging.h"
#include "config.h"
#include "nvhttp.h"
#include "globals.h"
#include "sunshine.h"
#include "stream.h"
#include "rtsp.h"
#include "audio.h"
#include "moonlight-common-c/src/Input.h"
#include "video_colorspace.h"

#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <boost/endian/buffers.hpp>

using namespace std::literals;

extern "C" {

static std::unique_ptr<logging::deinit_t> deinit;
static JavaVM* jvm = nullptr;
static jclass sunshineServerClass = nullptr;
static jclass sunshineMouseClass = nullptr;

// 当前会话的音频采样队列。
// captureAudioLoop 和 JNI 音频读取线程会并发访问，必须加锁保护。
static audio::sample_queue_t samples = nullptr;
static std::mutex samplesMutex;

// 声明全局变量来存储音频录制状态
static std::thread audioRecordingThread;
static std::mutex audioRecordingMutex;
// 每一轮录制使用独立的令牌，避免上一轮的读取线程误认为新一轮已经开始又重新工作
static std::shared_ptr<std::atomic<bool>> audioRecordingToken;

static audio::sample_queue_t getSamples() {
    std::lock_guard lg {samplesMutex};
    return samples;
}

static void setSamples(audio::sample_queue_t newSamples) {
    std::lock_guard lg {samplesMutex};
    samples = std::move(newSamples);
}

// join 为 true 时等待读取线程退出（调用前必须确保 Java 侧已经停止 AudioRecord，
// 否则阻塞中的 read 可能让 join 卡住）；为 false 时仅让线程自行退出。
static void stopAudioRecordingInternal(bool join) {
    std::thread oldThread;
    {
        std::lock_guard lg {audioRecordingMutex};
        if (audioRecordingToken) {
            audioRecordingToken->store(false);
            audioRecordingToken.reset();
        }
        if (audioRecordingThread.joinable()) {
            oldThread = std::move(audioRecordingThread);
        }
    }

    if (!oldThread.joinable()) {
        return;
    }
    if (join) {
        oldThread.join();
    } else {
        oldThread.detach();
    }
}

// 缓存常用的方法ID
static jmethodID handleTouchPacketMethod = nullptr;
static jmethodID handleAbsMouseMoveMethod = nullptr;
static jmethodID handleLeftMouseButtonMethod = nullptr;

// 在全局变量区域添加新的缓存变量
static jclass sunshineKeyboardClass = nullptr;
static jmethodID handleKeyboardMethod = nullptr;

JNIEXPORT void JNICALL
Java_com_connect_1screen_mirror_job_SunshineServer_start(JNIEnv *env, jclass clazz) {
    env->GetJavaVM(&jvm);


    jclass serverClass = env->FindClass("com/connect_screen/mirror/job/SunshineServer");
    if (serverClass != nullptr) {
        sunshineServerClass = (jclass)env->NewGlobalRef(serverClass);
        env->DeleteLocalRef(serverClass);
    } else {
        BOOST_LOG(error) << "无法在启动时找到 SunshineServer 类"sv;
    }
    
    jclass mouseClass = env->FindClass("com/connect_screen/mirror/job/SunshineMouse");
    if (mouseClass != nullptr) {
        sunshineMouseClass = (jclass)env->NewGlobalRef(mouseClass);
        env->DeleteLocalRef(mouseClass);
        
        // 在类引用创建后立即缓存常用方法ID
        handleTouchPacketMethod = env->GetStaticMethodID(sunshineMouseClass, "handleTouchPacket", "(IIIFFFFF)V");
        handleAbsMouseMoveMethod = env->GetStaticMethodID(sunshineMouseClass, "handleAbsMouseMovePacket", "(FFFF)V");
        handleLeftMouseButtonMethod = env->GetStaticMethodID(sunshineMouseClass, "handleLeftMouseButton", "(Z)V");
        
        if (!handleTouchPacketMethod || !handleAbsMouseMoveMethod || !handleLeftMouseButtonMethod) {
            BOOST_LOG(warning) << "无法缓存一个或多个输入处理方法ID"sv;
        }
    } else {
        BOOST_LOG(error) << "无法在启动时找到 SunshineMouse 类"sv;
    }
    
    // 在现有类引用创建后添加 SunshineKeyboard 类的缓存
    jclass keyboardClass = env->FindClass("com/connect_screen/mirror/job/SunshineKeyboard");
    if (keyboardClass != nullptr) {
        sunshineKeyboardClass = (jclass)env->NewGlobalRef(keyboardClass);
        env->DeleteLocalRef(keyboardClass);
        
        // 缓存键盘处理方法ID
        handleKeyboardMethod = env->GetStaticMethodID(sunshineKeyboardClass, "handleKeyboardEvent", "(IZI)V");
        
        if (!handleKeyboardMethod) {
            BOOST_LOG(warning) << "无法缓存键盘处理方法ID"sv;
        }
    } else {
        BOOST_LOG(error) << "无法在启动时找到 SunshineKeyboard 类"sv;
    }
    
    deinit = logging::init(1, "/dev/null");
    BOOST_LOG(info) << "start sunshine server"sv;
    mail::man = std::make_shared<safe::mail_raw_t>();
    task_pool.start(1);
    
    std::thread httpThread {nvhttp::start};
    rtsp_stream::rtpThread();
    httpThread.join();
}

JNIEXPORT void JNICALL
Java_com_connect_1screen_mirror_job_SunshineServer_setSunshineName(JNIEnv *env, jclass clazz, jstring sunshine_name) {
    const char *str = env->GetStringUTFChars(sunshine_name, nullptr);
    config::nvhttp.sunshine_name = str;
    env->ReleaseStringUTFChars(sunshine_name, str);
}

JNIEXPORT void JNICALL
Java_com_connect_1screen_mirror_job_SunshineServer_setPkeyPath(JNIEnv *env, jclass clazz, jstring path) {
    const char *str = env->GetStringUTFChars(path, nullptr);
    config::nvhttp.pkey = str;
    env->ReleaseStringUTFChars(path, str);
}

JNIEXPORT void JNICALL
Java_com_connect_1screen_mirror_job_SunshineServer_setCertPath(JNIEnv *env, jclass clazz, jstring path) {
    const char *str = env->GetStringUTFChars(path, nullptr);
    config::nvhttp.cert = str;
    env->ReleaseStringUTFChars(path, str);
}

JNIEXPORT void JNICALL
Java_com_connect_1screen_mirror_job_SunshineServer_setFileStatePath(JNIEnv *env, jclass clazz, jstring path) {
    const char *str = env->GetStringUTFChars(path, nullptr);
    config::nvhttp.file_state = str;
    env->ReleaseStringUTFChars(path, str);
}

JNIEXPORT void JNICALL
Java_com_connect_1screen_mirror_job_SunshineServer_setHttpPort(JNIEnv *env, jclass clazz, jint port) {
    config::sunshine.port = (std::uint16_t) port;
}

// 读回协商端口：config::sunshine.port 是端口的唯一可信源（协商时写入、
// network.cpp 实际绑定时读取），Java 侧状态机只读不缓存。
JNIEXPORT jint JNICALL
Java_com_connect_1screen_mirror_job_SunshineServer_getHttpPort(JNIEnv *env, jclass clazz) {
    return (jint) config::sunshine.port;
}

JNIEXPORT void JNICALL
Java_com_connect_1screen_mirror_job_SunshineServer_submitPin(JNIEnv *env, jclass clazz, jstring pin) {
    const char *pinStr = env->GetStringUTFChars(pin, nullptr);
    nvhttp::pin(pinStr, "some-moonlight");
    env->ReleaseStringUTFChars(pin, pinStr);
}

JNIEXPORT void JNICALL
Java_com_connect_1screen_mirror_job_SunshineServer_cleanup(JNIEnv *env, jclass clazz) {
    if (sunshineServerClass != nullptr) {
        env->DeleteGlobalRef(sunshineServerClass);
        sunshineServerClass = nullptr;
        
        // 清除缓存的方法ID
        handleTouchPacketMethod = nullptr;
        handleAbsMouseMoveMethod = nullptr;
        handleLeftMouseButtonMethod = nullptr;
    }
    
    // 在清理部分添加对 SunshineKeyboard 类的清理
    if (sunshineKeyboardClass != nullptr) {
        env->DeleteGlobalRef(sunshineKeyboardClass);
        sunshineKeyboardClass = nullptr;
        handleKeyboardMethod = nullptr;
    }
    
    // 其他清理工作...
}

JNIEXPORT void JNICALL
Java_com_connect_1screen_mirror_job_SunshineServer_startAudioRecording(JNIEnv *env, jclass clazz, jobject audioRecord, jint framesPerPacket) {
    // 复用进程时可能还有上一轮会话的读取线程没有退出，先让它结束，避免对
    // 一个 joinable 的 std::thread 重新赋值导致 std::terminate。
    stopAudioRecordingInternal(false);

    // 创建 AudioRecord 的全局引用，以便在线程中使用
    jobject globalAudioRecord = env->NewGlobalRef(audioRecord);
    if (globalAudioRecord == nullptr) {
        BOOST_LOG(error) << "无法创建 AudioRecord 的全局引用"sv;
        return;
    }
    
    // 获取 AudioRecord 类和方法 ID
    jclass audioRecordClass = env->GetObjectClass(globalAudioRecord);
    if (audioRecordClass == nullptr) {
        BOOST_LOG(error) << "无法获取 AudioRecord 类"sv;
        env->DeleteGlobalRef(globalAudioRecord);
        return;
    }
    jmethodID readMethod = env->GetMethodID(audioRecordClass, "read", "([FIII)I");
    env->DeleteLocalRef(audioRecordClass);

    if (!readMethod) {
        BOOST_LOG(error) << "无法获取 AudioRecord 方法"sv;
        env->DeleteGlobalRef(globalAudioRecord);
        return;
    }
    
    std::lock_guard lg {audioRecordingMutex};
    audioRecordingToken = std::make_shared<std::atomic<bool>>(true);
    auto activeToken = audioRecordingToken;
    audioRecordingThread = std::thread([globalAudioRecord, readMethod, framesPerPacket, activeToken]() {
        JNIEnv *threadEnv;
        jint result = jvm->AttachCurrentThread(&threadEnv, nullptr);
        if (result != JNI_OK) {
            BOOST_LOG(error) << "无法将音频线程附加到 JVM"sv;
            return;
        }
        
        // 创建缓冲区
        jfloatArray buffer = threadEnv->NewFloatArray(framesPerPacket * 2); // 立体声，每帧两个通道
        
        try {
            while (activeToken->load()) {
                // 读取音频数据
                jint samplesRead = threadEnv->CallIntMethod(globalAudioRecord, readMethod, buffer, 0, framesPerPacket * 2, 0);

                if (!activeToken->load()) {
                    break;
                }

                if (samplesRead > 0) {
                    auto currentSamples = getSamples();
                    if (currentSamples) {
                        // 获取缓冲区数据
                        jfloat *audioData = threadEnv->GetFloatArrayElements(buffer, nullptr);
                        if (audioData) {
                            // 将音频数据转换为 std::vector<float>
                            std::vector<float> audioSamples(audioData, audioData + samplesRead);

                            // 将音频数据传递给 Sunshine 的音频处理系统
                            currentSamples->raise(std::move(audioSamples));

                            // 释放缓冲区
                            threadEnv->ReleaseFloatArrayElements(buffer, audioData, JNI_ABORT);
                        }
                    }
                } else if (samplesRead < 0) {
                    // AudioRecord 已被停止（或者出错），直接结束读取线程
                    BOOST_LOG(info) << "音频读取已结束，返回值: "sv << samplesRead;
                    break;
                }
            }
        } catch (...) {
            BOOST_LOG(error) << "音频录制过程中发生异常"sv;
        }

        if (buffer != nullptr) {
            threadEnv->DeleteLocalRef(buffer);
        }
        threadEnv->DeleteGlobalRef(globalAudioRecord);

        // 分离线程
        jvm->DetachCurrentThread();
    });
}

JNIEXPORT void JNICALL
Java_com_connect_1screen_mirror_job_SunshineServer_stopAudioRecording(JNIEnv *env, jclass clazz) {
    stopAudioRecordingInternal(true);
}

JNIEXPORT void JNICALL
Java_com_connect_1screen_mirror_job_SunshineServer_enableH265(JNIEnv *env, jclass clazz) {
    video::active_hevc_mode = 2;
}

JNIEXPORT jboolean JNICALL
Java_com_connect_1screen_mirror_job_SunshineServer_exitServer(JNIEnv *env, jclass clazz) {
    auto broadcast_shutdown_event = mail::man->event<bool>(mail::broadcast_shutdown);
    broadcast_shutdown_event->raise(true);
    if (stream::session::getRunningSessions() == 0) {
        return JNI_FALSE;
    }
    BOOST_LOG(info) << "退出 Sunshine 服务器"sv;
    for (int i = 0; i < 5; i++) {
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
        if (stream::session::getRunningSessions() == 0) {
            return JNI_TRUE;
        }
    }
    return JNI_TRUE;
}

// stopServer: raise 全局 mail::shutdown —— nvhttp::start（1187 view 等待 → stop 两个
// http server → join → 返回）与 rtpThread（RTSP）都监听该事件，raise 后 HTTP/HTTPS/RTSP
// 全部退出、端口释放，SunshineServer.start() 的 httpThread.join 解除、线程结束。
// 与 exitServer 的区别：exitServer 只 raise broadcast_shutdown（停视频会话），
// nvhttp/RTSP 不监听它，端口不会释放——不能用于 stop/restart。
JNIEXPORT jboolean JNICALL
Java_com_connect_1screen_mirror_job_SunshineServer_stopServer(JNIEnv *env, jclass clazz) {
    if (!mail::man) {
        return JNI_FALSE;
    }
    auto shutdown_event = mail::man->event<bool>(mail::shutdown);
    shutdown_event->raise(true);
    // broadcast_shutdown 让 stream/broadcast 线程也退出（它们不监听 mail::shutdown），
    // 否则旧 mail::man 析构时这些线程还持有引用。
    auto broadcast_shutdown_event = mail::man->event<bool>(mail::broadcast_shutdown);
    broadcast_shutdown_event->raise(true);
    // 停线程池：否则二次 start 时给 joinable 线程赋值会 std::terminate
    task_pool.stop();
    BOOST_LOG(info) << "JNI stopServer: raised mail::shutdown + broadcast_shutdown, task_pool stopped"sv;
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_connect_1screen_mirror_job_SunshineServer_raiseResolutionChange(JNIEnv *env, jclass clazz, jint width, jint height) {
auto resolution_change_event = mail::man->event<std::pair<std::uint32_t, std::uint32_t>>(mail::resolution_change);
resolution_change_event->raise(std::make_pair(
        static_cast<std::uint32_t>(width),
        static_cast<std::uint32_t>(height)));
BOOST_LOG(info) << "JNI raise resolution change: " << width << "x" << height;
}

}

namespace sunshine_callbacks {
    void callJavaOnPinRequested() {
        if (jvm == nullptr) {
            BOOST_LOG(error) << "JVM 指针为空"sv;
            return;
        }
        
        if (sunshineServerClass == nullptr) {
            BOOST_LOG(error) << "SunshineServer 类引用为空"sv;
            return;
        }

        JNIEnv *env;
        jint result = jvm->AttachCurrentThread(&env, nullptr);
        if (result != JNI_OK) {
            BOOST_LOG(error) << "无法附加到 Java 线程"sv;
            return;
        }

        jmethodID onPinRequestedMethod = env->GetStaticMethodID(sunshineServerClass, "onPinRequested", "()V");
        if (onPinRequestedMethod == nullptr) {
            BOOST_LOG(error) << "找不到 onPinRequested 方法"sv;
            jvm->DetachCurrentThread();
            return;
        }

        env->CallStaticVoidMethod(sunshineServerClass, onPinRequestedMethod);

        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }

        jvm->DetachCurrentThread();
    }

    void createVirtualDisplay(JNIEnv *env, jint width, jint height, jint frameRate, jint packetDuration, jobject surface, jboolean shouldMute) {
        if (jvm == nullptr) {
            BOOST_LOG(error) << "JVM 指针为空"sv;
            return;
        }

        if (sunshineServerClass == nullptr) {
            BOOST_LOG(error) << "SunshineServer 类引用为空"sv;
            return;
        }

        jmethodID createVirtualDisplayMethod = env->GetStaticMethodID(sunshineServerClass, "createVirtualDisplay", "(IIIILandroid/view/Surface;Z)V");
        if (createVirtualDisplayMethod == nullptr) {
            BOOST_LOG(error) << "找不到 createVirtualDisplay 方法"sv;
            return;
        }

        env->CallStaticVoidMethod(sunshineServerClass, createVirtualDisplayMethod, width, height, frameRate, packetDuration, surface, shouldMute);

        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }

        // 调用方(captureVideoLoop)的线程本来就是 Attach 状态，这里不能 Detach。
        // 否则会销毁该线程的 local ref 表，后面 DeleteLocalRef(javaSurface) 会拿到失效引用而 abort。
    }

    void stopVirtualDisplay() {
        JNIEnv *env;
        jint result = jvm->AttachCurrentThread(&env, nullptr);
        if (result != JNI_OK) {
            BOOST_LOG(error) << "无法附加到 Java 线程"sv;
            return;
        }
        if (jvm == nullptr) {
            BOOST_LOG(error) << "JVM 指针为空"sv;
            return;
        }

        if (sunshineServerClass == nullptr) {
            BOOST_LOG(error) << "SunshineServer 类引用为空"sv;
            return;
        }

        jmethodID stopVirtualDisplayMethod = env->GetStaticMethodID(sunshineServerClass, "stopVirtualDisplay", "()V");
        if (stopVirtualDisplayMethod == nullptr) {
            BOOST_LOG(error) << "找不到 stopVirtualDisplay 方法"sv;
            return;
        }

        env->CallStaticVoidMethod(sunshineServerClass, stopVirtualDisplayMethod);

        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }

        // 同上：调用线程(captureVideoLoop)本来就 Attach 着，Detach 会让后续 local ref 失效。
    }
    void resizeVirtualDisplay(JNIEnv *env, jint width, jint height, jobject surface) {
        if (jvm == nullptr) {
            BOOST_LOG(error) << "JVM 指针为空"sv;
            return;
        }

        if (sunshineServerClass == nullptr) {
            BOOST_LOG(error) << "SunshineServer 类引用为空"sv;
            return;
        }

        // 映射 Java 层新设计的 resizeVirtualDisplay 方法
        jmethodID resizeVirtualDisplayMethod = env->GetStaticMethodID(sunshineServerClass, "resizeVirtualDisplay", "(IILandroid/view/Surface;)V");
        if (resizeVirtualDisplayMethod == nullptr) {
            BOOST_LOG(error) << "找不到 resizeVirtualDisplay 方法"sv;
            return;
        }

        // 调用 Java 方法更新尺寸和 Surface
        env->CallStaticVoidMethod(sunshineServerClass, resizeVirtualDisplayMethod, width, height, surface);

        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }

        // 注意：这里绝对不能调用 jvm->DetachCurrentThread()，否则外层主循环线程的 env 会直接失效崩溃！
    }

    void showEncoderError(const char* errorMessage) {
        if (jvm == nullptr || sunshineServerClass == nullptr) {
            BOOST_LOG(error) << "JVM 或 SunshineServer 类引用为空"sv;
            return;
        }

        JNIEnv *env;
        jint result = jvm->AttachCurrentThread(&env, nullptr);
        if (result != JNI_OK) {
            BOOST_LOG(error) << "无法附加到 Java 线程"sv;
            return;
        }

        jmethodID showErrorMethod = env->GetStaticMethodID(sunshineServerClass, "showEncoderError", "(Ljava/lang/String;)V");
        if (showErrorMethod == nullptr) {
            BOOST_LOG(error) << "找不到 showEncoderError 方法"sv;
            jvm->DetachCurrentThread();
            return;
        }

        jstring jErrorMessage = env->NewStringUTF(errorMessage);
        env->CallStaticVoidMethod(sunshineServerClass, showErrorMethod, jErrorMessage);
        env->DeleteLocalRef(jErrorMessage);

        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }

        jvm->DetachCurrentThread();
    }
    void captureVideoLoop(void *channel_data, safe::mail_t mail, const video::config_t& config, const audio::config_t& audioConfig) {
        JNIEnv *env;
        jint result = jvm->AttachCurrentThread(&env, nullptr);
        if (result != JNI_OK) {
            BOOST_LOG(error) << "无法附加到 Java 线程"sv;
            return;
        }
        auto shutdown_event = mail->event<bool>(mail::shutdown);
        auto idr_events = mail->event<bool>(mail::idr);

        // 【修改点 1】：订阅你 JNI 抛出的 resolution_change 事件 (带有新宽高的 pair)
        auto rotation_event = mail::man->event<std::pair<std::uint32_t, std::uint32_t>>(mail::resolution_change);

        // 引入局部变量，用于在运行期安全修改分辨率（替代只读的 config.width/height）
        uint32_t current_width = config.width;
        uint32_t current_height = config.height;
        bool need_reinit_components = true; // 默认第一次进入时必须初始化一次

        // 提升核心组件指针的生命周期到整个函数级别
        AMediaFormat *format = nullptr;
        AMediaCodec *codec = nullptr;
        ANativeWindow* inputSurface = nullptr;
        jobject javaSurface = nullptr;

        // 添加更详细的客户端配置日志
        BOOST_LOG(info) << "客户端请求视频配置:"sv;
        BOOST_LOG(info) << "  - 分辨率: "sv << config.width << "x"sv << config.height;
        BOOST_LOG(info) << "  - 帧率: "sv << config.framerate;
        BOOST_LOG(info) << "  - 视频格式: "sv << (config.videoFormat == 1 ? "HEVC" : "H.264");
        BOOST_LOG(info) << "  - 色度采样: "sv << (config.chromaSamplingType == 1 ? "YUV 4:4:4" : "YUV 4:2:0");
        BOOST_LOG(info) << "  - 动态范围: "sv << (config.dynamicRange ? "HDR" : "SDR");
        BOOST_LOG(info) << "  - 编码器色彩空间模式: 0x"sv << std::hex << config.encoderCscMode << std::dec;

        // 获取并记录详细的色彩空间信息
        bool isHdr = false;
        video::sunshine_colorspace_t colorspace = colorspace_from_client_config(config, isHdr);
        BOOST_LOG(info) << "色彩空间配置:"sv;
        BOOST_LOG(info) << "  - 色彩空间: "sv << static_cast<int>(colorspace.colorspace);
        BOOST_LOG(info) << "  - 位深度: "sv << colorspace.bit_depth;
        BOOST_LOG(info) << "  - 色彩范围: "sv << (colorspace.full_range ? "Full" : "Limited");

        // 编码循环数据缓存
        std::vector<uint8_t> codecConfigData;  // 用于存储完整的编解码器配置数据
        int64_t frameIndex = 0;

        // 进入核心主循环
        while (!shutdown_event->peek()) {

            // 【修改点 2】：在循环最前端检测 JNI 递过来的横竖屏分辨率变更事件
            if (rotation_event && rotation_event->peek()) {
                auto new_res = rotation_event->pop();
                current_width = new_res->first;   // 提取新宽度
                current_height = new_res->second; // 提取新高度
                need_reinit_components = true;   // 激活状态机进行就地热刷新
                BOOST_LOG(info) << "接收到 JNI 转屏通知，准备就地重建编码器与虚拟显示器..."sv;
            }

            // 【修改点 3】：状态机触发——自释放并重新一条龙实例化所有核心级组件
            if (need_reinit_components) {
                need_reinit_components = false; // 重置标记

                // 核心变动：判断是否为第一次进入
                bool is_first_time = (codec == nullptr);

                // 如果不是第一次运行（说明是由转屏触发），仅释放编码器，【不再调用 stopVirtualDisplay()】
                if (!is_first_time) {
                    BOOST_LOG(info) << "正在清理旧的编码器组件（保留VirtualDisplay）..."sv;
                    AMediaCodec_stop(codec);
                    if (inputSurface) { ANativeWindow_release(inputSurface); inputSurface = nullptr; }
                    AMediaCodec_delete(codec); codec = nullptr;
                    if (format) { AMediaFormat_delete(format); format = nullptr; }
                    javaSurface = nullptr; // 直接置空即可，不要调用 DeleteLocalRef
                    codecConfigData.clear();
                }

                BOOST_LOG(info) << "正在重新创建全套组件，当前分辨率: "sv << current_width << "x"sv << current_height;

                // 以下完全保留你原版的 MediaFormat 配置（仅将宽高替换为动态的 current_width/height）
                format = AMediaFormat_new();
                AMediaFormat_setString(format, AMEDIAFORMAT_KEY_MIME, config.videoFormat == 1 ? "video/hevc" : "video/avc");

                auto encodeFrameRate = config.framerate < 60 ? 60 : config.framerate;
                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_WIDTH, current_width);  // 动态替换
                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_HEIGHT, current_height); // 动态替换
                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_BIT_RATE, config.bitrate * 1000);
                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_OPERATING_RATE, encodeFrameRate);
                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_CAPTURE_RATE, encodeFrameRate);
                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_FRAME_RATE, encodeFrameRate);
                AMediaFormat_setInt32(format, "max-fps-to-encoder", encodeFrameRate);
                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_I_FRAME_INTERVAL, 3);
                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_COLOR_FORMAT, 2130708361);
                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_LATENCY, 0);
                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_COMPLEXITY, 10);
                AMediaFormat_setInt32(format, "max-bframes", 0);

                if (config.videoFormat == 1) {
                    if (colorspace.bit_depth == 10) { AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_PROFILE, 2); }
                    else { AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_PROFILE, 1); }
                    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_LEVEL, 65536);
                } else {
                    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_PROFILE, 0x08);
                    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_LEVEL, 0x200);
                    AMediaFormat_setInt32(format, "vendor.qti-ext-enc-low-latency.enable", 1);
                }

                switch (colorspace.colorspace) {
                    case video::colorspace_e::rec601: AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_COLOR_STANDARD, 4); break;
                    case video::colorspace_e::rec709: AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_COLOR_STANDARD, 1); break;
                    case video::colorspace_e::bt2020:
                    case video::colorspace_e::bt2020sdr: AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_COLOR_STANDARD, 6); break;
                }

                AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_COLOR_RANGE, colorspace.full_range ? 1 : 2);

                if (isHdr) { AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_COLOR_TRANSFER, 6); }
                else { AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_COLOR_TRANSFER, 3); }

                // 打印最终的媒体格式颜色配置
                int32_t colorStandard = 0, colorRange = 0, colorTransfer = 0;
                AMediaFormat_getInt32(format, AMEDIAFORMAT_KEY_COLOR_STANDARD, &colorStandard);
                AMediaFormat_getInt32(format, AMEDIAFORMAT_KEY_COLOR_RANGE, &colorRange);
                AMediaFormat_getInt32(format, AMEDIAFORMAT_KEY_COLOR_TRANSFER, &colorTransfer);

                BOOST_LOG(info) << "最终媒体格式颜色配置:"sv;
                BOOST_LOG(info) << "  - COLOR_STANDARD: "sv << colorStandard;
                BOOST_LOG(info) << "  - COLOR_RANGE: "sv << colorRange << (colorRange == 1 ? " (FULL)" : " (LIMITED)");
                BOOST_LOG(info) << "  - COLOR_TRANSFER: "sv << colorTransfer;

                codec = AMediaCodec_createEncoderByType(config.videoFormat == 1 ? "video/hevc" : "video/avc");
                if (!codec) {
                    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_WIDTH, 1920);
                    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_HEIGHT, 1080);
                    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_OPERATING_RATE, 60);
                    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_CAPTURE_RATE, 60);
                    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_FRAME_RATE, 60);
                    AMediaFormat_setInt32(format, "max-fps-to-encoder", 60);
                    codec = AMediaCodec_createEncoderByType("video/avc");
                }
                if (!codec) {
                    BOOST_LOG(error) << "无法创建编码器"sv;
                    AMediaFormat_delete(format);
                    return;
                }

                media_status_t status = AMediaCodec_configure(codec, format, nullptr, nullptr, AMEDIACODEC_CONFIGURE_FLAG_ENCODE);
                if (status != AMEDIA_OK) {
                    std::string errorMsg = "无法配置编码器，错误码: " + std::to_string(status);
                    BOOST_LOG(error) << errorMsg;
                    showEncoderError(errorMsg.c_str());
                    AMediaCodec_delete(codec); AMediaFormat_delete(format);
                    return;
                }

                media_status_t surfaceStatus = AMediaCodec_createInputSurface(codec, &inputSurface);
                if (surfaceStatus != AMEDIA_OK) {
                    BOOST_LOG(error) << "无法创建输入Surface，错误码: "sv << surfaceStatus;
                    AMediaCodec_delete(codec); AMediaFormat_delete(format);
                    return;
                }

                if (jvm == nullptr) {
                    BOOST_LOG(error) << "JVM 指针为空，无法创建 Surface"sv;
                    ANativeWindow_release(inputSurface); AMediaCodec_delete(codec); AMediaFormat_delete(format);
                    return;
                }

                // 安全防护：确保当前底层物理线程依然处于 Attach 状态
                if (jvm->GetEnv((void**)&env, JNI_VERSION_1_6) == JNI_EDETACHED) {
#ifdef __ANDROID__
                    jvm->AttachCurrentThreadAsDaemon(&env, nullptr);
#else
                    jvm->AttachCurrentThread(&env, nullptr);
#endif
                }

                javaSurface = ANativeWindow_toSurface(env, inputSurface);
                if (javaSurface == nullptr) {
                    BOOST_LOG(error) << "无法将 ANativeWindow 转换为 Surface"sv;
                    jvm->DetachCurrentThread(); ANativeWindow_release(inputSurface); AMediaCodec_delete(codec); AMediaFormat_delete(format);
                    return;
                }

                bool shouldMute = true;
                if (audioConfig.flags[audio::config_t::HOST_AUDIO]) {
                    BOOST_LOG(info) << "音频配置: 声音将在主机端(Sunshine服务器)播放"sv;
                    shouldMute = false;
                } else {
                    BOOST_LOG(info) << "音频配置: 声音将在客户端(Moonlight)播放"sv;
                }

                // 核心修改：根据运行期状态决定是全新创建还是动态缩放尺寸
                if (is_first_time) {
                    createVirtualDisplay(env, current_width, current_height, config.framerate, audioConfig.packetDuration, javaSurface, shouldMute);
                } else {
                    resizeVirtualDisplay(env, current_width, current_height, javaSurface);
                }

                status = AMediaCodec_start(codec);
                if (status != AMEDIA_OK) {
                    BOOST_LOG(error) << "无法启动编码器，错误码: "sv << status;
                    javaSurface = nullptr;
                    jvm->DetachCurrentThread();
                    ANativeWindow_release(inputSurface);
                    AMediaCodec_delete(codec);
                    AMediaFormat_delete(format);
                    return;
                }

                BOOST_LOG(info) << "全套组件已在工作线程内成功刷新启动！"sv;
                continue;
            }

            bool requested_idr_frame = false;
            if (idr_events->peek()) {
                requested_idr_frame = true;
                idr_events->pop();
            }

            if (requested_idr_frame) {
                AMediaFormat* params = AMediaFormat_new();
                AMediaFormat_setInt32(params, "request-sync", 0);
                media_status_t status = AMediaCodec_setParameters(codec, params);
                if (status != AMEDIA_OK) {
                    BOOST_LOG(warning) << "请求 IDR 帧失败，错误码: "sv << status;
                } else {
                    BOOST_LOG(info) << "已请求 IDR 帧"sv;
                }
                AMediaFormat_delete(params);
            }

            AMediaCodecBufferInfo bufferInfo;
            ssize_t outputBufferIndex = AMediaCodec_dequeueOutputBuffer(codec, &bufferInfo, 1000000);

            if (outputBufferIndex >= 0) {
                size_t bufferSize = bufferInfo.size;
                uint8_t* buffer = nullptr;
                size_t out_size = 0;

                buffer = AMediaCodec_getOutputBuffer(codec, outputBufferIndex, &out_size);
                if (buffer != nullptr) {
                    if (bufferInfo.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG) {
                        BOOST_LOG(info) << "收到编解码器配置数据，大小: "sv << bufferSize;
                        codecConfigData.assign(buffer, buffer + bufferSize);
                        BOOST_LOG(info) << "保存完整的编解码器配置数据，大小: "sv << codecConfigData.size();
                    } else {
                        bool isKeyFrame = (bufferInfo.flags & AMEDIACODEC_BUFFER_FLAG_KEY_FRAME) != 0;
                        BOOST_LOG(verbose) << "收到" << (isKeyFrame ? "关键帧" : "普通帧") << "，大小: "sv << bufferSize;
                        frameIndex++;

                        if(isKeyFrame) {
                            if (!codecConfigData.empty()) {
                                std::vector<uint8_t> frameData;
                                frameData.insert(frameData.end(), codecConfigData.begin(), codecConfigData.end());
                                frameData.insert(frameData.end(), buffer, buffer + bufferSize);
                                BOOST_LOG(verbose) << "发送关键帧(带配置数据)，总大小: "sv << frameData.size();
                                stream::postFrame(std::move(frameData), frameIndex, true, channel_data);
                            } else {
                                BOOST_LOG(error) << "没有编解码器配置数据，无法发送完整关键帧"sv;
                            }
                        } else {
                            std::vector<uint8_t> frameData;
                            frameData.insert(frameData.end(), buffer, buffer + bufferSize);
                            stream::postFrame(std::move(frameData), frameIndex, false, channel_data);
                        }
                    }
                }
                AMediaCodec_releaseOutputBuffer(codec, outputBufferIndex, false);
            } else if (outputBufferIndex == AMEDIACODEC_INFO_TRY_AGAIN_LATER) {
                BOOST_LOG(verbose) << "编码器超时，等待输出缓冲区"sv;
                continue;
            } else if (outputBufferIndex == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
                AMediaFormat* format = AMediaCodec_getOutputFormat(codec);
                BOOST_LOG(info) << "编码器输出格式已更改"sv;
                AMediaFormat_delete(format);
            } else if (outputBufferIndex == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) {
                BOOST_LOG(info) << "编码器输出缓冲区已更改"sv;
            } else {
                BOOST_LOG(error) << "编码器出错，错误码: "sv << outputBufferIndex;
                break;
            }
        }

        // 整个会话完全终结时的最终释放
        stopVirtualDisplay();
        if (codec) {
            AMediaCodec_stop(codec);
            AMediaCodec_delete(codec);
        }
        if (inputSurface) { ANativeWindow_release(inputSurface); }
        if (format) { AMediaFormat_delete(format); }

        // 最终解绑安全检查
        bool was_detached = jvm->GetEnv((void**)&env, JNI_VERSION_1_6) == JNI_EDETACHED;
        if (was_detached) {
            jvm->AttachCurrentThread(&env, nullptr);
        }
        // 重新 Attach 后 local ref 表是全新的，之前拿到的 javaSurface 已经失效，不能再删；
        // 线程 Detach 时这些 local ref 会被自动释放。
        if (javaSurface && !was_detached) { env->DeleteLocalRef(javaSurface); }

        jvm->DetachCurrentThread();
    }

    void captureAudioLoop(void *channel_data, safe::mail_t mail, const audio::config_t& config) {
        auto shutdown_event = mail->event<bool>(mail::shutdown);

        auto session_samples = std::make_shared<audio::sample_queue_t::element_type>(30);
        setSamples(session_samples);

        // encodeThread 会一直阻塞在 samples->pop() 上，必须等会话结束时主动 stop 队列，
        // 否则 session::join() 永远等不到 audioThread 退出，整个 RTSP 服务都会被卡死。
        std::thread encoderThread {[session_samples, config, channel_data]() {
            encodeThread(session_samples, config, channel_data);
        }};

        shutdown_event->view();

        session_samples->stop();
        if (encoderThread.joinable()) {
            encoderThread.join();
        }

        setSamples(nullptr);
    }

    float from_netfloat(netfloat f) {
        return boost::endian::endian_load<float, sizeof(float), boost::endian::order::little>(f);
    }

    void callJavaOnTouch(SS_TOUCH_PACKET* touchPacket) {
        if (jvm == nullptr) {
            BOOST_LOG(error) << "JVM 指针为空"sv;
            return;
        }
        
        if (sunshineMouseClass == nullptr || handleTouchPacketMethod == nullptr) {
            BOOST_LOG(error) << "SunshineServer 类引用或方法ID为空"sv;
            return;
        }

        JNIEnv *env;
        jint result = jvm->AttachCurrentThread(&env, nullptr);
        if (result != JNI_OK) {
            BOOST_LOG(error) << "无法附加到 Java 线程"sv;
            return;
        }

        // 使用缓存的方法ID
        env->CallStaticVoidMethod(sunshineMouseClass, handleTouchPacketMethod,
                                 static_cast<int>(touchPacket->eventType),
                                 static_cast<int>(touchPacket->rotation),
                                 static_cast<int>(touchPacket->pointerId),
                                 from_netfloat(touchPacket->x),
                                 from_netfloat(touchPacket->y),
                                 from_netfloat(touchPacket->pressureOrDistance),
                                 from_netfloat(touchPacket->contactAreaMajor),
                                 from_netfloat(touchPacket->contactAreaMinor));

        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }

        jvm->DetachCurrentThread();
    }

    void callJavaOnAbsMouseMove(NV_ABS_MOUSE_MOVE_PACKET* packet) {
        if (jvm == nullptr) {
            BOOST_LOG(error) << "JVM 指针为空"sv;
            return;
        }
        
        if (sunshineMouseClass == nullptr || handleAbsMouseMoveMethod == nullptr) {
            BOOST_LOG(error) << "SunshineServer 类引用或方法ID为空"sv;
            return;
        }

        JNIEnv *env;
        jint result = jvm->AttachCurrentThread(&env, nullptr);
        if (result != JNI_OK) {
            BOOST_LOG(error) << "无法附加到 Java 线程"sv;
            return;
        }

        // 使用缓存的方法ID
        float x = util::endian::big(packet->x);
        float y = util::endian::big(packet->y);
        float width = (float) util::endian::big(packet->width);
        float height = (float) util::endian::big(packet->height);
        
        BOOST_LOG(info) << "调用 Java 处理鼠标移动: "sv << x << ","sv << y << " 在 "sv << width << "*"sv << height << " 范围内";

        env->CallStaticVoidMethod(sunshineMouseClass, handleAbsMouseMoveMethod, x, y, width, height);

        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }

        jvm->DetachCurrentThread();
    }

    void callJavaOnMouseButton(std::uint8_t button, bool release) {
        BOOST_LOG(info) << "on mouse button "sv << static_cast<int>(button) << " release "sv << release;
        
        if (jvm == nullptr) {
            BOOST_LOG(error) << "JVM 指针为空"sv;
            return;
        }
        
        if (sunshineMouseClass == nullptr) {
            BOOST_LOG(error) << "SunshineServer 类引用为空"sv;
            return;
        }

        JNIEnv *env;
        jint result = jvm->AttachCurrentThread(&env, nullptr);
        if (result != JNI_OK) {
            BOOST_LOG(error) << "无法附加到 Java 线程"sv;
            return;
        }

        // 根据按钮类型调用不同的 Java 方法
        if (button == BUTTON_LEFT && handleLeftMouseButtonMethod != nullptr) {
            env->CallStaticVoidMethod(sunshineMouseClass, handleLeftMouseButtonMethod, release);
        } else {
            // 对于其他按钮类型，可以添加更多的处理逻辑
            BOOST_LOG(info) << "未处理的鼠标按钮类型: "sv << static_cast<int>(button);
        }

        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }

        jvm->DetachCurrentThread();
    }

    void callJavaOnConnectScreenClientDiscovered(std::string connectScreenClient) {
        if (jvm == nullptr) {
            BOOST_LOG(error) << "JVM 指针为空"sv;
            return;
        }
        
        if (sunshineServerClass == nullptr) {
            BOOST_LOG(error) << "SunshineServer 类引用为空"sv;
            return;
        }

        JNIEnv *env;
        jint result = jvm->AttachCurrentThread(&env, nullptr);
        if (result != JNI_OK) {
            BOOST_LOG(error) << "无法附加到 Java 线程"sv;
            return;
        }

        jmethodID onClientDiscoveredMethod = env->GetStaticMethodID(sunshineServerClass, "onConnectScreenClientDiscovered", "(Ljava/lang/String;)V");
        if (onClientDiscoveredMethod == nullptr) {
            BOOST_LOG(error) << "找不到 onConnectScreenClientDiscovered 方法"sv;
            jvm->DetachCurrentThread();
            return;
        }

        jstring jClientName = env->NewStringUTF(connectScreenClient.c_str());
        env->CallStaticVoidMethod(sunshineServerClass, onClientDiscoveredMethod, jClientName);
        env->DeleteLocalRef(jClientName);

        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }

        jvm->DetachCurrentThread();
    }

    void callJavaSetConnectScreenServerUuid(std::string uuid) {
        if (jvm == nullptr) {
            BOOST_LOG(error) << "JVM 指针为空"sv;
            return;
        }
        
        if (sunshineServerClass == nullptr) {
            BOOST_LOG(error) << "SunshineServer 类引用为空"sv;
            return;
        }

        JNIEnv *env;
        jint result = jvm->AttachCurrentThread(&env, nullptr);
        if (result != JNI_OK) {
            BOOST_LOG(error) << "无法附加到 Java 线程"sv;
            return;
        }

        jmethodID setServerUuidMethod = env->GetStaticMethodID(sunshineServerClass, "setConnectScreenServerUuid", "(Ljava/lang/String;)V");
        if (setServerUuidMethod == nullptr) {
            BOOST_LOG(error) << "找不到 setConnectScreenServerUuid 方法"sv;
            jvm->DetachCurrentThread();
            return;
        }

        jstring jUuid = env->NewStringUTF(uuid.c_str());
        env->CallStaticVoidMethod(sunshineServerClass, setServerUuidMethod, jUuid);
        env->DeleteLocalRef(jUuid);

        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }

        jvm->DetachCurrentThread();
    }

    void callJavaOnKeyboard(uint16_t modcode, bool release, uint8_t flags) {
        if (jvm == nullptr) {
            BOOST_LOG(error) << "JVM 指针为空"sv;
            return;
        }
        
        if (sunshineKeyboardClass == nullptr || handleKeyboardMethod == nullptr) {
            BOOST_LOG(error) << "SunshineKeyboard 类引用或方法ID为空"sv;
            return;
        }

        JNIEnv *env;
        jint result = jvm->AttachCurrentThread(&env, nullptr);
        if (result != JNI_OK) {
            BOOST_LOG(error) << "无法附加到 Java 线程"sv;
            return;
        }

        // 直接使用缓存的类引用和方法ID
        env->CallStaticVoidMethod(sunshineKeyboardClass, handleKeyboardMethod, 
            static_cast<jint>(modcode),
            static_cast<jboolean>(release),
            static_cast<jint>(flags));

        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }

        jvm->DetachCurrentThread();
    }
}
