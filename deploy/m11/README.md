# AIUniBOX-M11 部署说明（边缘摄像头分支）

本目录是 E11 项目在 **AIUniBOX-M11（Amlogic S905L3AP-B，Android 9 / API 28 / armeabi-v7a）** 上的部署适配。
完整改造记录见 [docs/M11_PORT.md](../../docs/M11_PORT.md)。

## 与 E11 (Magisk) 部署的差异

| 项目 | E11 | M11 |
| --- | --- | --- |
| root | Magisk `su` | 无 su / Magisk；`adb shell` 本身是 root（userdebug 固件） |
| 硬件控制 | `/vendor/bin/hw/ipcamera_test`、`/sys/class/leds` | 均不存在；云台/灯光/NPU 自动停用 |
| HTTP 客户端（hook 用） | Magisk BusyBox wget / curl | 固件无 curl/wget，改用自带 `toybox nc`（netcat）手写 HTTP/1.0 |
| 进程锁 | BusyBox `flock file cmd` | toybox `flock` 只支持 fd 模式，改用 `mkdir` 原子锁 |
| 开机自启 | `/data/adb/service.d/`（Magisk） | 无 Magisk 时需 `adb shell` 手动启动守护脚本 |

## 文件

```text
mediamtx.yml        MediaMTX v1.9+ 最小配置（RTSP 8554 / HLS 8888 / WebRTC 8889）
service.sh          MediaMTX 与应用的开机/守护脚本（与 ../magisk/service.sh 相同）
stream_demand.sh    runOnDemand：读者到达时唤醒应用并续租
hook_on.sh          runOnRead：登记观看者
hook_off.sh         runOnUnread：注销观看者
camera_common.sh    M11 适配版共用库（nc HTTP + mkdir 锁）
```

MediaMTX 可执行文件不在仓库中，请从 [MediaMTX 官方发布页](https://github.com/bluenviron/mediamtx/releases) 下载 `linux_armv7` 包。

## 部署步骤

```bash
D=192.168.101.40:5555   # 你的设备地址

# 1) APK（由 android-app 构建，仅 armeabi-v7a）
adb -s $D install --no-incremental -r app-debug.apk
adb -s $D shell pm grant org.e11camera.edge android.permission.CAMERA
adb -s $D shell pm grant org.e11camera.edge android.permission.RECORD_AUDIO

# 2) MediaMTX 与脚本
adb -s $D push mediamtx                    /data/local/tmp/bin/mediamtx
adb -s $D push mediamtx.yml service.sh stream_demand.sh hook_on.sh hook_off.sh camera_common.sh /data/local/tmp/bin/
adb -s $D shell "chmod 0755 /data/local/tmp/bin/mediamtx /data/local/tmp/bin/*.sh"

# 3) 启动守护（adb 是 root，不需要 su）
adb -s $D shell "nohup /system/bin/sh /data/local/tmp/bin/service.sh >/data/local/tmp/e11_camera_service.log 2>&1 &"

# 4) 让应用能读取并执行 MediaMTX（自启后由应用拉起）
adb -s $D shell "chmod 0755 /data/local/tmp/bin"
```

## 验证

```bash
# 管理接口需要 HTTP Basic 认证，默认 admin/admin，请在网页修改
curl -u admin:admin http://<设备IP>:8080/api/info
# capabilities 应全部为 false；RTSP 同样需要凭据
ffprobe -rtsp_transport tcp "rtsp://admin:admin@<设备IP>:8554/cam"
```

网页控制页：`http://<设备IP>:8080/`，首次用 admin/admin 登录，登录后可在
「修改登录凭据」区块设置用户名和密码。

## 自启

- 应用由 `BootReceiver` 在开机后拉起（已实测）。
- MediaMTX 由应用启动（应用内生成带认证配置后拉起），因此重启后 RTSP/HLS/WebRTC 自动可用。
- `service.sh` 仍是 root 守护（健康检查/重启）；没有 Magisk 时需手动执行，或按需配置。

## 限制

- **开机自启**：应用由 `BootReceiver` 开机拉起，并自动启动 MediaMTX；root 守护
  `service.sh`（健康检查/重启）仍需手动执行，需要常驻守护时刷入 Magisk 用
  `/data/adb/service.d/`。
- **凭据**：管理接口与 RTSP/HLS/WebRTC 均启用 HTTP Basic 认证。默认 `admin/admin`，
  首次登录后请立即在网页修改；凭据哈希保存在应用私有目录，MediaMTX 需要的明文
  副本同样存放在应用私有目录。
- **无端侧识别**：M11 分支已停用姿态/哭声/动作/NPU 检测、事件存储、Bark 通知与
  事件短片，网页对应区块不再显示；仅保留采集、编码、推流、网页控制与 HA 接入。
- 云台、LED / IR-CUT / 补光相关功能在 M11 上无硬件基础，网页不显示对应控件。
