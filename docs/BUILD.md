# Connect-Screen 构建手册（2026-12-02 实测有效配方）

> 本文由负责随机端口全端验证的会话整理，所有步骤均在本机实际跑通。
> shell 一律用 **PowerShell**（不要用 bash/MSYS2，编码和参数展开会出事）。

## 0. 仓库与产物概览

| 产物 | 位置 | 构建方式 |
|---|---|---|
| `orbit.aar`（Go daemon/sunshine，15.5MB） | `app-mirror/libs/orbit.aar` | **WSL gomobile**（源码在 orbital-client 仓库） |
| `app-mirror-debug.apk`（~97.7MB） | `app-mirror/build/outputs/apk/debug/` | 本机 `gradlew.bat` |
| 装机 | 手机（OPPO aurorapro，192.168.3.73） | `adb install -r` |

**注意**：`app-mirror/libs/` 在 `.gitignore` 里（`.gitignore:26`），`orbit.aar` **不进版本库**，每次都是本地放。
**如果合并的分支只动了 Java 层，不用重建 AAR**（libs/ 里现有的直接用）；
只有 **orbital-client 的 Go 代码**（`./cmd/aar` 及其依赖）变了才需要第 1 步。

## 1. AAR 构建（WSL gomobile，仅 Go 代码变了才需要）

在 PowerShell 里执行（脚本已在 `%TEMP%\build_aar4.sh`，内容如下，也可直接写个 .sh 丢进 WSL 跑）：

```bash
#!/bin/bash
set -x
# 关键：javac 必须用 WSL 里的 JDK25（.bashrc:127 的 export，非交互 shell 不会自动加载）
export PATH=/usr/local/jdk-25.0.1/bin:/home/wsl/go/bin:/usr/local/go/bin:$PATH
javac -version
export ANDROID_HOME=/mnt/d/android/sdk
export ANDROID_NDK_HOME=/home/wsl/android-ndk-r27d
export GOPATH=/home/wsl/go
export GOPROXY=https://goproxy.cn,direct
cd /mnt/d/projects/orbital-client
gomobile bind -target=android/arm64 -androidapi 21 -v \
  -o /mnt/d/projects/connect-screen/app-mirror/libs/orbit.aar ./cmd/aar \
  || { echo AAR_FAIL; exit 1; }
echo AAR_OK
ls -la /mnt/d/projects/connect-screen/app-mirror/libs/orbit.aar
```

**AAR 的源码在 `D:\projects\orbital-client`**（不是本仓库），gomobile 路径 `/home/wsl/go/bin/gomobile`。

**坑**：
- **绝不用 Windows 原生 gomobile**（用户明确要求），也不要用 `javac.exe`（经 WSL interop 会挂死 8 分钟）。
- 成功标志：`AAR_OK` + 文件约 **15,576,285 bytes**。

## 2. APK 构建（本机 PowerShell）

```powershell
cd D:\projects\connect-screen

# 2.1 submodule 必须初始化（缺了会挂，见下方症状）
git -c http.proxy=http://127.0.0.1:7897 -c https.proxy=http://127.0.0.1:7897 `
    submodule update --init --recursive

# 2.2 构建
$env:JAVA_HOME = 'D:\java\jdk-23'
.\gradlew.bat :app-mirror:assembleDebug
```

成功：`BUILD SUCCESSFUL in ~1m18s` →
`app-mirror\build\outputs\apk\debug\app-mirror-debug.apk`

### submodule 缺失的两个症状（都是同一个原因）
- `No rule to make target '.../moonlight-common-c/src/AudioStream.c'`
  → 主 submodule 没 init：`app/src/main/jni/moonlight-core/moonlight-common-c`
- `fatal error: 'enet/enet.h' file not found`
  → **嵌套** submodule 没 init：`moonlight-common-c/enet`
- 一条命令解决：`git submodule update --init --recursive`（GitHub 要挂上面的 127.0.0.1:7897 代理）

### Kotlin jvmTarget 坑（已在 `app-mirror/build.gradle` 修好，确认别丢了）
`build.gradle` 末尾必须有：
```gradle
KotlinCompile { kotlinOptions { jvmTarget = '21' } }
```
否则 KGP 2.0.21 默认 jvmTarget 跟随 Gradle daemon JVM（本机 JDK23 → 22），撞 build.gradle 写死的
`sourceCompatibility/targetCompatibility = 21`，报 `compileDebugKotlin` JVM-target 不匹配。
（CI 用 JDK21 天然对齐，所以只有本地踩。）

## 3. 装机 + 启动

```powershell
$adb = 'D:\android\sdk\platform-tools\adb.exe'
& $adb install -r 'D:\projects\connect-screen\app-mirror\build\outputs\apk\debug\app-mirror-debug.apk'

# 启动被控端 app —— 包名 com.orbit！不是 com.connect_screen.mirror（那是易屏连，另一个 app）
& $adb shell "monkey -p com.orbit -c android.intent.category.LAUNCHER 1"
```

- 手机 adb 通道：mDNS `adb-c619ea6b-FE5VSu._adb-tls-connect._tcp`，IP `192.168.3.73`，设备 OPPO aurorapro / 24031PN0DC。
- 覆盖安装（`-r`）会保留连接码和数据；连接码当前是 `<见 .secrets.local.yml: android_target_device_code>` / 密码 `<见 .secrets.local.yml: android_target_password>`。
- 验证启动：`& $adb shell "ps -A | grep com.orbit"` 有进程即成功。
- **已知行为**：投屏断开后 app 会自杀（ExitAll），下轮测试前重新 `am force-stop` + 启动即可，不用修。

## 4. 构建之外的一句话背景

本仓库当前在 `fix/sunshine-port-simple` 分支（随机端口 Java 层 `findFreeSunshineBase` 等在
提交 `76d01b5`）；配套的 Go 侧在 **orbital-client 的 `fix/sunshine-random-ports` 分支**
（squash 后单提交 `28f1e45`）。AAR 由后者构建产出。
