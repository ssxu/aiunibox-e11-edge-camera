# M11 移植记录（m11-port 分支）

把 AIUniBOX-E11 Edge Camera 移植到 **AIUniBOX-M11**（晶晨 S905L3AP-B）的实验记录。
分支：`m11-port`。E11 的行为保持不变，M11 通过能力探测自动降级缺失硬件的功能。

## 两台设备差异

| 项目 | E11 | M11 |
| --- | --- | --- |
| SoC | Rockchip RK3566 | Amlogic S905L3AP-B |
| Android / API | 11 / 30 | 9 / 28 |
| ABI | arm64-v8a | armeabi-v7a（32 位用户态） |
| GPU | Mali-G52 | Mali-G31（OpenGL ES 3.2） |
| NPU | RKNN（约 1 TOPS） | 无 RKNN 运行库 |
| 硬件控制 | `ipcamera_test` + `/sys/class/leds` | 均不存在 |
| root | Magisk su | adb root（userdebug），无 su |

结论：采集、MediaCodec 硬编、GLES 时间戳、RTSP/WebRTC/HLS、网页控制页、YAMNet 哭声
检测与事件链路可完整移植；云台、LED/IR-CUT/补光、RKNN NPU 视觉实验在 M11 上停用。

## 构建配置改动

- `android-app/build.gradle`：AGP 8.2.2 → 8.9.2（匹配本机 SDK 36 与 Gradle 8.13）。
- `gradle/wrapper/gradle-wrapper.properties`：Gradle 8.7 → 8.13。
- `app/build.gradle`：
  - `compileSdk 34 → 36`、`buildToolsVersion 34.0.0 → 36.0.0`
  - `minSdk 30 → 28`、`targetSdk 34 → 28`（Android 9 设备）
  - `abiFilters 'arm64-v8a' → 'armeabi-v7a'`
  - 移除 CMake/RKNN 外部构建（仓库不含 RKNN SDK，M11 也无从构建 JNI）
  - `versionCode 18`、`versionName "1.9.3-m11.1"`
- `AndroidManifest.xml`：应用名改为 `AIUniBOX-M11 Edge Camera`。

## 代码改动

- 新增 `DeviceCapabilities.kt`：探测厂商工具（`hasVendorTool`）、sysfs LED（需 root）、
  云台（工具+root）与 NPU；供控制器与网页能力接口共用。
- `MotorController.kt`：无硬件时点动/预置位直接返回 false，`getPosition()` 返回空。
- `LedController.kt`：无 sysfs/root 或厂商工具时跳过 shell 写入，避免无效 root 尝试与日志刷屏。
- `ApiSecurity.kt`：shell 失败（无 su）时不再把 `ERROR:` 误判为 token 而意外启用鉴权。
- `ViewerWatcher.kt`：观看租约判定改用 `/proc/uptime` 作为时间基准。M11 固件的
  `SystemClock.elapsedRealtime()` 不含休眠时间，而 root hook 写入的时间戳来自
  `/proc/uptime`，两者不同源会导致租约刚写入就判为过期、网页一直显示“无人观看”。
- `WebServer.kt`：`/api/info` 增加 `capabilities`（motor/led/vendorTool/npu），供网页决定是否显示控件。
- `index.html`：页面标题改 M11；启动时读取 `/api/info`，隐藏“画面方向（云台）”与“灯光与夜视”区块。
- `MainActivity.kt`：标题与提示文案改为 M11 口径。
- Kotlin 源码中 `ArrayDeque.addLast(...)` 调用改为 `add(...)`（10 处）：当前工具链下
  `addLast` 解析失败，`add` 在所有受支持的 ArrayDeque 实现上语义一致（尾部追加）。
- `ViewerWatcher.kt`：
  - `FileObserver(File, int)` 改为 `FileObserver(String, int)`。File 构造器是 API 29
    才加入的，Android 9 运行时会抛 `NoSuchMethodError`（非 Exception，原 catch 不捕获），
    周期任务静默终止、网页永远显示无人观看；本次真机排查中定位并修复。
  - 观看租约判定必须使用 `SystemClock.elapsedRealtime()`；`/api/info` 增加 `elapsedMs`
    字段，部署脚本写标记时从该接口取同一时钟，避免 `/proc/uptime` 口径差异。
- `GuardianEventStore.kt`：`List.removeLast()` 改为 `removeAt(events.lastIndex)`，
  后者在 API 28 可用（java.util.List.removeLast 需 API 35）。lintDebug 已确认无 NewApi 错误。
- `deploy/m11/`：M11 部署适配（详见该目录 README）。相对 `deploy/magisk` 的关键变化是
  `camera_common.sh` 增加 toybox nc HTTP 后端和 mkdir 原子锁，并支持 directBootAware
  应用的 `/data/user_de/0` 数据目录。

## 真机验证（192.168.101.40，2026-12-20）

| 验证项 | 结果 |
| --- | --- |
| APK 安装（仅 armeabi-v7a） | Success |
| 服务启动 / HTTP 8080 | 正常，`/api/info` capabilities 全部按预期 |
| Camera2 采集 640×480@30 | 正常 |
| MediaCodec H.264 硬编（OMX.amlogic.video.encoder.avc） | 正常，编码帧持续增长 |
| GLES 时间戳合成（Mali-G31） | 正常初始化 |
| RTSP 发布 / MediaMTX v1.22.1 armv7 | `rtsp://…:8554/cam` 在线，H.264 640×480 |
| HLS / WebRTC 通道 | 8888 分段可解码、8889 端口监听（MediaMTX） |
| 按需唤醒（RTSP 读者触发 runOnDemand → toybox nc hook） | 正常，采集随读者到达启动 |
| 观看标记生命周期（hook_on/hook_off ↔ /proc/uptime 租约） | 拉流时 watching=true，断开后归零并进入待机 |
| 网页控制页 | 正常，云台/灯光区块隐藏 |
| 哭声检测（TFLite armeabi-v7a） | 库随包，模型文件需另行放置后启用 |
| 云台 / LED / IR-CUT / NPU | 按设计停用，网页不显示 |

验证命令与日志留存于部署会话；复现步骤见 [deploy/m11/README.md](../deploy/m11/README.md)。

## 已知限制与后续

- 开机自启依赖 Magisk/service.d；M11 当前固件无 Magisk，需手动启动守护脚本。
- API Token 文件默认放在 app 不可读的 root 目录；M11 建议不启用或调整权限。
- NPU 若要启用，需要为 Amlogic NPU HAL 转换模型（NNAPI/ONNX 路线），与现有 RKNN 契约不同，属独立工作。
