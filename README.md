# AIUniBOX-E11 Edge Camera

源码收口、历史真机验证与未解决事项见 [项目当前状态](docs/PROJECT_STATUS.md)。

> 2.0.0 更新：移除宝宝守护相关的哭声、睡姿、面部可见性、陪护判断、镜头罩模式和场景校准；保留帧差动作检测与 NPU 人体上下文，事件时间线、端侧短片和 Bark 通知改为通用移动侦测告警。新增屏幕节能：白天/夜晚分别设置熄屏等待、夜间固定时段和白天人感亮屏。

> 1.9.2 更新：保持目标 30fps 硬编码视频，YUV/JPEG 改为快照、MJPEG 和分析需求触发；健康查询不触发 JPEG。全关灯也覆盖存储活动节点并取消自动触发器。按需采集方案与短时真机 CPU 对比见 [节能运行说明](docs/POWER_SAVING.md)。

> 1.9.0 更新：仅保留 HTTP，已移除网页语音对讲，旧版 HTTPS/对讲说明不再适用。新增手动暂停采集和启动后返回主页，见 [节能运行说明](docs/POWER_SAVING.md)。

把一台闲置的 AIUniBOX-E11 RK3566 Android 带屏设备改造成局域网边缘摄像头：复用内置摄像头、水平云台和指示灯，在浏览器中通过 WebRTC 低延迟观看，也可通过同源 HLS 兼容远程网页代理，并通过 RTSP 接入其他家庭网络设备。

> 本项目仅用于个人设备研究、Android/音视频与边缘计算学习。它不是任何设备厂商、运营商或芯片公司的官方项目，也未获得这些主体的背书。请只在你拥有或已获明确授权的设备和场所中使用，并遵守当地隐私、监控和无线网络相关法律。

## 仅提供研究源码

本仓库不提供或分发任何可直接安装、刷入或运行的成品，包括但不限于：

- 预编译 APK / AAB
- Magisk 成品模块或一键安装包
- MediaMTX、FFmpeg、厂商工具等第三方可执行文件
- 原厂 APK、固件、驱动、私有库或模型权重

有研究需要的使用者应自行了解 Android/Gradle 项目的构建方式，审阅代码和依赖，配置合法取得的 Android SDK、JDK 与设备侧组件，并自行编译生成适用于其设备的版本。仓库中的部署配置和命令只用于说明研究过程，不构成开箱即用的安装支持。

不熟悉 Android/RKNN 工具链的使用者，可以按照[使用 Codex 自行完成本地构建](docs/SELF_BUILD_WITH_CODEX.md)在自己的电脑和设备上逐步检查、转换、编译和验收；指南明确要求 Codex 不把第三方二进制、模型、家庭数据或设备信息带入 Git。

GitHub Actions 仅验证源码是否可以编译，不上传 APK 或其他构建产物。

## 当前能力

- Camera2 采集，当前以 640×480、目标 30fps 运行
- MediaCodec Surface 硬编码，避免 CPU 侧 YUV 拷贝
- App 内直接发布 H.264/RTP 到 MediaMTX，不经过 FFmpeg
- GPU 零拷贝前置合成东八区日期时间，时间戳进入 H.264 画面，可用于全屏、画中画和录像
- 设备本机前置预览保持镜像；编码时只翻转摄像头纹理，网页、RTSP 和事件短片恢复自然视角，时间戳保持正向
- RTSP、内网 WebRTC 与远程同源 HLS 播放
- 网页语音对讲已移除
- 内置局域网控制页，含独立的整页刷新按钮；云台按钮紧邻画面，向下浏览时直播自动缩为右上角悬浮窗
- 服务启动后返回系统主页；视频按观看、快照和移动侦测需求唤醒，无需求 30 秒后释放采集与编码
- 水平云台点动与长按连续调整
- 红外灯、补光灯、IR-CUT 和 RGB 状态灯控制
- 全部可控指示灯默认关闭，观看者变化不自动亮灯
- 屏幕节能：白天/夜晚分别设置无操作熄屏等待与夜间固定时段；视频/音频播放时保持常亮；白天 NPU 检出人时自动点亮；熄屏不影响采集、推流和网页控制
- Bearer Token 保护设备 HTTP API
- Home Assistant / HACS 自定义集成
- 云台软件零点、常用位置与隐私模式
- 移动侦测：顶部快捷开关、可选重点区域帧差动作检测、Bark 多设备通知
- 灵敏度调节：低/中/高三级变化像素占比阈值
- RK3566 NPU 端侧视觉检测：80 类 COCO 可在控制页勾选，默认只启用人；只提供类别、数量和框，不做身份或年龄判断
- 可解释事件时间线：记录动作事件、画面人数和通知原因，列表在页面内部滑动
- 连续事件会话：固定 60 秒内的动作合并为一条，只通知一次
- 端侧事件短片：复用 H.264 硬编码保存动作事件前约 10 秒、后约 20 秒，可播放、逐条删除或一键清理历史
- 可选 SMB 远程存储：配置后事件短片上传到 SMB 共享（上传成功删本地副本），播放时流式读取；未配置或不可达时自动回退本地
- 短片保留天数：可配置保留 N 天（0 为不限天数），超过天数的短片（本地或 SMB）自动删除，时间线记录保留
- 软件隐私模式：同时停止画面采集和移动侦测
- 手动暂停采集：暂停释放摄像头、编码器、时间戳和 RTSP 发布
- 按需采集：无观看、快照或移动侦测需求时 30 秒后自动待机，远程请求可唤醒
- 页面只展示实时状态（帧率、画面状态、NPU 检出、可用空间），不做 24 小时健康统计落盘
- Magisk/service.d 开机启动与健康守护示例

本项目目前是面向 AIUniBOX-E11 样机的实验性实现，不是通用摄像头应用。云台和灯光功能依赖设备已经存在的本地硬件控制接口。

## 架构

```text
内置摄像头
   │
   ├─ Camera2 ──> SurfaceView 本地回显
   │
   └─ SurfaceTexture ──> GLES 东八区时间戳 ──> MediaCodec H.264
                                                 ├─> App 内 RTSP Publisher
                                                 └─> 事件短片循环缓存 / MP4
                              │
                              v
                           MediaMTX
                         ┌────┴──────────────┐
                         │                   │
                       RTSP        WebRTC / HLS

浏览器控制页 ──> NanoHTTPD API ──> 云台 / LED / IR-CUT
       └──────> /media/cam 同源代理 ──> MediaMTX HLS

```

## 已验证硬件

测试设备通过系统属性报告为 `AIUniBOX-E11`，属于 RK3566 平台的 Android 带屏终端。项目名称使用该型号是为了准确描述兼容对象，不代表与设备制造商、销售方或运营商存在合作、授权或背书关系。

| 项目 | 已验证信息 |
| --- | --- |
| SoC | Rockchip RK3566（设备平台字符串为 `rk356x`） |
| CPU | 四核 Arm Cortex-A55 |
| GPU | Mali-G52 |
| NPU | 官方规格约 1 TOPS |
| 多媒体 | 官方规格支持 1080p60 H.264/H.265 编码、8M ISP |
| 系统 | Android 11 / API 30 / arm64-v8a |
| 摄像头 | Android Camera2 可访问的内置前置摄像头；项目当前使用 640×480 |
| 云台 | TMI8150B 水平步进驱动；实测约 2986 步/圈、速度范围 30～854 步/秒 |
| 灯光 | `/sys/class/leds` 下的 RGB、红外、补光和工作指示灯节点 |
| 权限 | 摄像头权限；云台和部分灯光控制需要 root/Magisk |

RK3566 的 CPU、GPU、NPU 和多媒体能力以[瑞芯微官方 RK3566 规格页](https://www.rock-chips.com/a/en/products/RK35_Series/2021/0113/1274.html)为准。表中设备接口、步数和速度是对当前样机的观察值，其他固件或硬件批次可能不同。

### 硬件控制边界

- 项目会调用设备本地已有的 `/vendor/bin/hw/ipcamera_test`，但**不包含、不复制也不分发**该厂商程序。
- 项目只记录为实现兼容性所必需的调用方式；厂商程序、固件、商标和相关权利仍归各自权利人所有。
- 硬件复位参数 `-R` 在测试设备上可能让电机持续励磁，因此网页和 API 已禁用硬件复位。
- 日常电机动作使用 `-n` 同步模式，否则很短的点动也可能让工具进程停留约 5 秒，造成后续控制被误判为 busy。
- 电机动作进入最多 4 项的单线程有界队列：快速连点不会直接丢失，异常高频请求也不会无限累积。
- 如果你的设备没有相同接口，请实现自己的硬件适配层，不要复制来源不明的厂商 APK、库或固件到仓库。

## 自行构建 Android 应用

以下信息仅说明当前源码的构建基线。使用者需要自行具备 Android 开发和设备调试能力：

- JDK 17
- Android SDK 34
- Android 设备 API 30 或更高

```bash
cd android-app
./gradlew assembleDebug
adb install --no-incremental -r app/build/outputs/apk/debug/app-debug.apk
adb shell pm grant org.e11camera.edge android.permission.CAMERA
```

当前版本仅使用 HTTP 8080，不提供网页语音对讲或设备端 HTTPS。

首次执行硬件控制时，需要在 Magisk 中授予应用 root 权限。若设备中已有其他进程独占摄像头，应先通过设备自身设置安全地停止该进程；本仓库不提供针对特定商业应用的修改或破解文件。

NPU 和 MediaMTX 都是可选的本地组件，仓库不提供对应模型或二进制。完整的源码自建边界、Codex 提示词和提交前审计见 [docs/SELF_BUILD_WITH_CODEX.md](docs/SELF_BUILD_WITH_CODEX.md)。

## 部署 MediaMTX

本仓库不分发 MediaMTX 可执行文件。请从 [MediaMTX 官方发布页](https://github.com/bluenviron/mediamtx/releases)自行取得与你设备架构匹配的版本，并遵守其 MIT License。

将可执行文件、`deploy/magisk/mediamtx.yml`、观看者 hook、共用脚本、按需发布脚本和 `service.sh` 按 [deploy/magisk/README.md](deploy/magisk/README.md) 部署到设备。默认端口：

| 功能 | 地址 |
| --- | --- |
| 控制页 | `http://<device-ip>:8080` |
| RTSP | `rtsp://<device-ip>:8554/cam` |
| WebRTC | `http://<device-ip>:8889/cam/` |
| HLS（设备内网调试） | `http://<device-ip>:8888/cam/` |
| HLS（控制页同源） | `<控制页地址>/media/cam/` |

控制页在 `HTTP + 局域网地址 + 8080` 直连且 `8889` 探测可达时优先使用 WebRTC；通过极空间一类远程网页
代理访问时，无论外层是 HTTP 还是 HTTPS，都会自动切换到同源 HLS。远程入口不需要
单独转发 8888、8889 或 8189。部署与排障见
[远程网页与同源 HLS](docs/REMOTE_ACCESS.md)。

网页仅提供视频、云台、移动侦测和事件管理；不需要 HTTPS。

### 登录与密码

控制页默认用户名密码 `admin/admin`。登录后换取 Bearer Token 控制设备；Token 由设备
密钥签发，改密会轮换密钥使旧 Token 失效。

- 登录：`POST /api/login` `{username, password}` → 返回 `token` 与 `videoToken`。
- 改密：控制页「修改密码」或 `POST /api/password`（需 Token）。改密后视频流地址与
  管理页面密码同步更新，所有已登录设备需重新登录。
- 视频保护：MediaMTX 通过 `authMethod: http` 回调应用 `/api/media-auth`，与控制页共用同一套
  用户名密码。浏览器 HLS 经同源 `/media/cam/` 代理，登录时下发 HttpOnly cookie，代理自动注入
  MediaMTX 鉴权头；RTSP 推流与播放使用 `username:videoToken`。
- 内部端点 `/api/stream-demand`、`/api/runtime-health`、`/api/media-auth` 仅本机可访问，供
  root 守护脚本与 MediaMTX 回调使用，免 Token。

不要把 8080、8554、8888、8889 直接映射到公网，详见 [SECURITY.md](SECURITY.md)。

## Home Assistant 接入

本仓库包含 `custom_components/aiunibox_e11`，可通过 HACS 自定义仓库安装：

1. 在 HACS 中添加 `https://github.com/yewenkai/aiunibox-e11-edge-camera`，类型选择“集成”。
2. 下载 `AIUniBOX-E11 Edge Camera` 并重启 Home Assistant。
3. 在“设置 → 设备与服务 → 添加集成”中搜索 `AIUniBOX-E11`。
4. 输入设备 IP、HTTP/RTSP 端口和控制页用户名密码（默认 admin/admin）。

集成会创建摄像头、云台按钮、补光灯、RGB 状态灯、夜视场景、IR-CUT、隐私模式、
视频采集、移动侦测、移动侦测灵敏度、视频流状态、正在观看状态、检测到人体、
移动侦测触发、NPU 模型、检出人体数量、NPU 推理耗时、短片数量、短片占用、
可用存储、最近事件、视觉检测类别、短片保留天数和清理历史短片按钮等实体。

HACS 版本从 v0.1.2 起使用 GitHub Release 中的 `aiunibox_e11.zip` 精简发布包。
该 ZIP 根目录只包含 `custom_components/aiunibox_e11` 内运行集成所需的文件，
不会把 Android 工程、Magisk 脚本或设备端文档下载到 Home Assistant。完整仓库仍
作为设备端主仓库保留；若未来申请进入 HACS 默认仓库，可再把已经隔离好的
`custom_components/aiunibox_e11` 迁移为独立仓库。

本地可运行 `scripts/build_hacs_release.sh /tmp/aiunibox_e11.zip` 检查发布边界。
推送与集成版本一致的 `v*` 标签后，GitHub Actions 会自动生成精简 ZIP 并创建
Release；标签版本与 `manifest.json` 不一致时会拒绝发布。

云台位置是软件累计值。首次部署时请把镜头转到希望作为中心的位置，再按一次
“当前位置设为零点”；如果曾绕过本应用直接执行厂商电机命令，需要重新设置软件零点。

## NPU 与轻量视觉

RK3566 官方标称约 1 TOPS NPU，适合低频率、轻量化的边缘视觉任务。当前已实现第一阶段实验链路：

1. 移动侦测开启时，每 2 秒复用一张 JPEG 快照运行一次 RKNN，不阻塞 Camera2 和编码线程。
2. 使用 Rockchip 优化版 YOLOv8n 的 9 路输出，模型本身输出完整 80 类 COCO；解码时只保留控制页勾选的类别并做 NMS。person 类最近 3 帧至少 2 帧命中才进入“有人”，连续 10 秒未命中才退出；其他类别只记录最近命中时间和当帧数量。
3. 保留当前帧的全部人体框和人数供状态展示；人体框不烧进直播，也不持久化。
4. RKNN SDK、运行库和模型由研究者自行从合法来源取得，缺失时应用自动降级，不影响摄像头、推流和动作检测。

NPU 人体数量只作为动作事件的上下文写入时间线，不做身份、年龄或陪护判断，也不参与通知抑制。通用 COCO person 模型在侧卧、遮挡、逆光等场景下可能漏检，因此页面只陈述“检出人体 / 未检出人体”，不能把后者解释为确定无人。

动作检测同时比较相邻约 1 秒的短帧差和约 5 秒累计帧差：强动作可经“3 次中 2 次”快速通道触发，普通动作仍需“15 次中 8 次”的持续证据。全局亮度先做均值归一化，云台、IR-CUT 或补光灯变化会清空参考帧；用户框选区域只影响动作链路。

动作事件会写入可解释时间线，并在设备应用私有目录保存带画面时间戳的短片。记录上限为 200 条；短片上限为 60 段或 256 MiB，并可按「保留天数」自动删除超期短片（0 表示不限天数）。达到上限时淘汰最旧短片，用户也可逐条删除或一键清理全部历史短片。清理视频不会删除事件解释。当前短片不含声音。处理顺序见 [docs/MOTION_DETECTION.md](docs/MOTION_DETECTION.md)，时间线与短片边界见 [docs/EVENT_TIMELINE.md](docs/EVENT_TIMELINE.md)，NPU 转换见 [docs/NPU_ROADMAP.md](docs/NPU_ROADMAP.md)。

设备 BLE 可作为 Home Assistant 远程适配器的候选，但三菱控制要求主动 GATT 读写和 Notify，不是简单广播扫描。本仓库不捆绑第三方代理；独立应用的验证边界和回退方案见[可选 BLE Proxy 指南](docs/BLE_PROXY.md)。

## 屏幕节能

设备自带屏幕，控制页「屏幕节能」提供以下能力：

- 白天和夜晚分别设置无操作熄屏等待时间（分钟，0 表示该时段永不自动熄屏）。
- 可启用夜间固定熄屏时段（默认 22:00-06:00，跨午夜），该时段内按夜晚等待时间熄屏。
- 白天人感亮屏：开关默认开启。NPU 检出人时立即点亮屏幕，人持续出现期间保持常亮，离开后按当前时段等待时间熄灭。夜间不触发；需要开启移动侦测，NPU 才会运行。
- 视频或音频正在播放时保持常亮，播放停止后按等待时间熄灭。
- 熄屏判断基于系统记录的最后真实按键/触摸事件，不使用会被桌面天气等应用不断刷新的 `mLastUserActivityTime`；桌面应用常驻的 `SCREEN_BRIGHT_WAKE_LOCK` 会被忽略，其他应用（如视频播放器）的屏幕唤醒锁仍然生效。

熄屏需要设备 root：应用通过 `su -c input keyevent` 发送电源键，并通过 `settings put system screen_off_timeout` 同步系统超时。未授权 root 时开关会失败并在页面反映真实屏幕状态。熄屏只影响设备自身显示，摄像头采集、RTSP/WebRTC 推流和 HTTP 控制不受影响。

## 仓库结构

```text
.
├── android-app/           Android Camera2 / MediaCodec / 控制页源码
├── custom_components/     Home Assistant 自定义集成
├── brand/                 HACS 展示图标
├── deploy/magisk/         MediaMTX 最小配置与开机守护示例
├── docs/                  移植、NPU、事件短片与源码自建说明
├── scripts/               构建辅助脚本
├── LICENSE                本项目 MIT License
├── SECURITY.md            安全与隐私边界
└── THIRD_PARTY_NOTICES.md 第三方依赖与未分发组件说明
```

## 开源与版权说明

公开目录经过以下处理：

- 不包含原厂 APK、反编译产物、固件、私有库或设备抓取文件
- 不包含 MediaMTX、FFmpeg 等第三方可执行文件
- 不包含 HTTPS 私钥、自签名证书、家庭画面、设备序列号、MAC 或局域网固定地址
- 不包含 Bark Key、事件数据库、端侧短片或真实校准图片
- Android 包名和应用名称均使用项目自己的中性标识
- 第三方依赖由 Gradle 或用户从官方渠道取得，并在 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) 中说明

产品名、公司名和商标仅在描述兼容性或来源时使用，权利归其各自所有者。

## License

项目自有源码采用 [MIT License](LICENSE)。第三方组件仍适用各自许可证。
