# 19 控制 Android 被控端 · 测试手册（2026-12-02 实测跑通）

> 随机端口功能的 Android 侧验证方法，全部步骤当日实测有效。
> 控制端 = 19（Linux），被控端 = OPPO 手机（com.orbit APK）。
> shell 用 **PowerShell**；19 上的远程脚本用 base64 传输（避免引号事故）。

## 0. 拓扑与凭证

| 角色 | 值 |
|---|---|
| 19（控制端） | `ssh nakoruru@192.168.3.19`，sudo 密码见 `.secrets.local.yml`（sudo_password） |
| 19 GUI 配置 | `/etc/xdg/orbit/orbit.yml`：`target-device-code`/`target-password` 见 `.secrets.local.yml`（Android 连接码，从 `com.orbit` logcat 的 `renderConnectionCode` 解出） |
| Android（被控端） | OPPO aurorapro / 24031PN0DC，adb IP `192.168.3.73`，mDNS `adb-c619ea6b-FE5VSu._adb-tls-connect._tcp` |
| adb | `D:\android\sdk\platform-tools\adb.exe` |
| app 包名 | **`com.orbit`**（被控端，含 Go daemon/sunshine；`com.connect_screen.mirror` 是另一个 app，别启错） |
| 连接路径 | 19 → easytier 隧道（手机 10.x.x.x）→ 手机 sunshine 协商端口 |

连接验证日志（19 GUI）：`/tmp/orbit_gui.log`（每次重启 GUI 覆盖）。

## 1. 环境前提（一次性）

- **19 部署最新 orbit/orbitd**（GUI 在 `/opt/orbit/Orbit.AppDir/usr/bin/orbit`，root nohup 起 orbitd，**不做 systemd**）。
- **手机装新 APK**（见 `BUILD.md`），启动后确认连接码：
  ```powershell
  & $adb shell "logcat -d -t 400 | grep -a renderConnectionCode"
  # 期望: connectionCode: <见 .secrets.local.yml: android_target_device_code>
  ```
- **19 的 GUI 自动化只能靠 `ORBIT_AUTOCONNECT=1`**（19 是 Wayland，XTEST 键鼠注入全部无效，scrot/X11 截图也不行）。

## 2. 标准测试流程（每一轮）

### ① 重启手机 app（必做——投屏断开后 app 会自杀，不重启则 19 连接报 `ErrInvalidAuthOrPeerNotExist`）

```powershell
$adb = 'D:\android\sdk\platform-tools\adb.exe'
& $adb shell "am force-stop com.orbit; sleep 1; monkey -p com.orbit -c android.intent.category.LAUNCHER 1"
Start-Sleep 8
& $adb shell "ps -A | grep com.orbit"   # 有进程即成功
```

### ② 19 重启 GUI 并自动发起连接

```powershell
$script = @'
pkill -x orbit; sleep 2
export DISPLAY=:0 XAUTHORITY=/run/user/1000/.mutter-Xwaylandauth.KHBHZ3 GDK_BACKEND=x11 ORBIT_AUTOCONNECT=1
nohup /opt/orbit/Orbit.AppDir/usr/bin/orbit >/tmp/orbit_gui.log 2>&1 &
disown
sleep 40
echo "=== 协商端口 ==="
grep -a "tryConnectRemote.*port:" /tmp/orbit_gui.log | tail -1
echo "=== 连接结果 ==="
grep -a -E "CONNECTED|timeout|ErrInvalid" /tmp/orbit_gui.log | tail -3
echo "=== stream 实际参数(分辨率) ==="
ps -eo args | grep "moonlight.*stream" | grep -v grep | head -1 || echo none
'@
$b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($script))
ssh -o BatchMode=yes nakoruru@192.168.3.19 "echo $b64 | base64 -d | bash"
```

### ③ 判定（全在上面输出里）

| 断言 | 成功特征 |
|---|---|
| 随机端口协商 | `tryConnectRemote ... port:<N>`，**N ≠ 47989 默认组** |
| 连接成功 | `state.CONNECTED`（首帧到达，约发起后 10-25 秒） |
| stream 在推流 | `ps` 里有 `moonlight stream <ip>:<port> Desktop --resolution 864x1920 ...` |
| 失败-离线 | `error.ErrInvalidAuthOrPeerNotExist` → 手机 app 自杀，回 ① 重来 |
| 失败-超时 | `timeout` / 无 `CONNECTED` → 查手机 app 是否活着、easytier 是否连上 |

### ④ 清理（**每轮必做**）

```powershell
# 19：杀 moonlight 残留（defunct 僵尸无害，可忽略）
# 手机：若占过端口，杀掉 nc
```

```powershell
$script = @'
pkill -9 -f moonlight; sleep 1
echo "moonlight: $(pgrep -cf moonlight || echo 0)"
'@
# base64 方式同上
```

## 3. 占用测试（验证"组内被占 → 换组"）

1. **先让 app 起好并记录当前组**（TCP 连续端口 / 上一轮协商端口）：
   ```powershell
   & $adb shell "grep -a 'tryConnectRemote.*port:' /tmp/..."  # 或从 19 日志取
   ```
2. **占组内 1 个 UDP 按需端口**（base+9）：
   ```powershell
   $inner = 'nohup nc -l -u -p <base+9> >/dev/null 2>&1 & sleep 1; ss -uln | grep <base+9>'
   $b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($inner))
   & $adb shell "echo $b64 | base64 -d | sh"
   # 确认出现 UNCONN ... *:<port>
   ```
3. **19 重新连接**（流程 ②），断言：**协商端口 ≠ 被占组**（当日实测：占 47989 组的 47998 → 协商到 1284）。
4. **清理**：杀 nc（`for pid in $(ls /proc | ...); do kill -9 $pid; done`，或按 cmdline 找 `nc -l -u -p <port>`）。

**注意**：`portsFree` 组结构 = TCP `base-5/base/base+21` + UDP `base+9/+10/+11`（`AndroidSunshineProvider.java`）。
手机上 `ss` 是独立命令（`toybox ss` 不存在）；`grep /proc/net/udp` 会漏 IPv6 双栈记录的 `*:port`，**用 `ss -uln` 确认**。

## 4. 已验证结论（2026-12-02，可作回归基准）

| 项 | 结果 |
|---|---|
| 三轮协商端口 | `61198` / `5529` / `1284`（全非默认组 47989） |
| 占组内 1 端口触发换组 | 占 47998 → 协商 1284 ✓ CONNECTED |
| 连接成功率 | 3/3 CONNECTED |
| 分辨率 | `864x1920`（1440x3200 等比缩放，长边封顶 1920，**画面正常**；1080 也验证过） |
| 已知行为 | 投屏断开后 app 自杀（重新打开即可，不修）；moonlight 残留需手动杀 |

## 5. 坑速查

| 症状 | 原因/处理 |
|---|---|
| `ErrInvalidAuthOrPeerNotExist` | 手机 app 自杀 → 流程 ① 重启 app |
| 19 GUI 连接无反应、日志停在 `connect.starting` | `ORBIT_AUTOCONNECT` 没带上 / 页面未加载完，等 40s 再判 |
| 19 上键鼠/截屏操作全无效 | Wayland XTEST 不可用，别折腾，只用 AUTOCONNECT |
| ssh 里 `$(...)`、`$var` 被 PowerShell 吃掉 | 远程脚本一律 base64：`[Convert]::ToBase64String(...)` → `echo <b64> \| base64 -d \| bash` |
| `moonlight: 1` 杀不掉 | `<defunct>` 僵尸（父进程未回收），无害，忽略 |
| 手机 `ss: Permission denied` / `toybox ss` 不存在 | 用 `ss`（独立命令）或 `/proc/net/tcp`（hex 端口） |
| sudo 下找不到 go / HOME 不对 | `echo "$TEST_SUDO_PW" \| sudo -S bash -c '...'` 整段包裹，PATH 手动补 |
| 测完有残留 | 19 `pkill -9 -f moonlight`；手机杀 `nc`；GUI 关掉（用户要求不留 moonlight） |
