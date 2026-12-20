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
```

## 验证

```bash
curl http://<设备IP>:8080/api/info                 # capabilities 应全部为 false（除 none）
ffprobe rtsp://<设备IP>:8554/cam                  # 触发按需采集并拉流
curl http://<设备IP>:8888/cam/index.m3u8          # HLS 播放列表
```

网页控制页：`http://<设备IP>:8080/`（WebRTC/HLS 会自动选择），M11 上云台与灯光区块自动隐藏。

## 限制

- **开机自启**：没有 Magisk 就无法在开机时自动运行守护脚本。需要开机自启的设备请先
  刷入 Magisk，再把 `service.sh` 放到 `/data/adb/service.d/`；否则每次重启后手动执行
  第 3 步的命令，或另行配置自启。
- **API Token**：应用进程不是 root，读不到 root 创建的 `/data/local/tmp/e11-edge-camera/`
  （0700）。M11 上默认不启用 API Token；如要启用，请让该目录和文件对应用可读
  （例如 `chmod 0755` 目录、`chmod 0644` token 文件），并知悉这降低了局域网内读取门槛。
- 云台、LED / IR-CUT / 补光、RKNN NPU 相关功能在 M11 上无硬件基础，接口按“不支持”
  返回，网页不再显示对应控件；哭声检测、动作检测、事件短片与 Home Assistant 集成不受影响。
