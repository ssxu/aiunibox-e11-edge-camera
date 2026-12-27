# RK3566 NPU 轻量视觉路线

## 目标与边界

目标是在不影响 30fps 采集和推流稳定性的前提下，利用 RK3566 约 1 TOPS NPU 完成低频率、轻量化、本地运行的视觉判断。

项目不做人脸身份或年龄识别，不把 NPU 框烧进视频，也不把视频上传到云端。动作事件可以按明确容量上限在设备端保存短片，详见 [EVENT_TIMELINE.md](EVENT_TIMELINE.md)。

## 推荐数据流

```text
Camera2
  ├─ Surface -> MediaCodec -> RTSP/WebRTC
  └─ ImageReader -> 降采样/限频 -> NPU Worker -> 事件状态
```

分析链路必须和编码链路解耦：

- 编码继续使用 Surface 零拷贝，不因视觉算法改回 CPU 全帧转换。
- ImageReader 使用独立低分辨率输出，队列深度保持 1，只处理最新帧。
- 初始分析频率建议 2～5fps；无人时可进一步降频。
- NPU Worker 不允许阻塞 Camera2 回调线程。

## 阶段 1：有人/无人

输入建议从 320×320 或更低分辨率开始，选择许可证清晰、可转换到 RKNN 的轻量检测模型。

输出：

- `personPresent`
- `confidence`
- `lastSeenAt`
- 可选的人体框；默认不持久化

验收重点：

- 摄像头推流帧率基本不受影响
- 连续运行稳定
- 逆光、夜视、局部遮挡下可接受
- 有明确的误报/漏报统计，而不是只展示单次演示

### 当前实现（实验性）

- 模型：Rockchip RKNN Model Zoo 优化版 YOLOv8n，640×640 输入，RK3566 INT8。
- 运行：APK 可选加载 RKNN Runtime 2.3.0，通过 JNI 调用设备 NPU；移动侦测开启时每 2 秒复用一张 JPEG 快照。
- 后处理：按 3 个尺度的 box/class/score-sum 共 9 路输出解码 DFL，只对用户在控制页启用的
  COCO 类别做筛选并做 NMS。模型本身输出完整 80 类，启用类别只是解码时的过滤，
  **不需要重新转换 RKNN 模型**。
- 防抖：person 最近 3 帧至少 2 帧命中后进入“有人”，连续 10 秒未命中后退出；
  其他类别只记录最近命中时间和当帧数量。
- 类别配置：`GET /api/vision` 查询、`GET /api/vision?classes=0,2,15,16` 保存，
  持久化在 `DeviceStateStore.visionClasses`，默认只启用 person。
- 防抖：最近 3 帧至少 2 帧命中后进入“有人”，连续 10 秒未命中后退出。
- 降级：缺少 SDK 头文件、运行库或模型时，普通摄像头版本仍可构建和运行。

真机 RK3566 / Android 11 上已验证模型初始化和持续推理，稳定单帧约 90～125ms，
GPU 时间戳合成和 H.264 推流同时运行约 30fps。通用 person 模型对“侧卧且被褥大面积
遮挡”的场景存在明显漏检，因此 UI 只陈述“检出人体 / 未检出人体”，不能把后者解释为
确定无人。当前 NPU 结果只作为动作事件的上下文，不作为动作检测的硬开关：即使暂未检出
人体，动作检测也会继续运行，避免因遮挡漏检造成监测空窗。COCO person 类别只能说明
画面中检出通用人体，不能据此判断目标身份。

当前逻辑不依据重点区域内外位置推断身份。重点区域只供 `MotionDetector` 计算帧差，
NPU 始终使用全画面人数和人体框。NPU 人体数量只作上下文展示，不参与通知抑制；
不能作为医疗或人身安全系统的唯一依据。

动作事件会进入事件解释时间线。动作触发时复用 H.264 主链路保存事件前约 10 秒、
后约 20 秒的端侧 MP4；NPU 框不写入视频。短片数量、容量、手动删除和 iOS Range
播放规则见 [EVENT_TIMELINE.md](EVENT_TIMELINE.md)。

### 自行转换与部署

仓库仅提供 `scripts/convert_yolov8_rknn.py`，不分发 SDK、运行库、模型、校准图或家庭画面。

1. 在 Rockchip 支持的 Linux x86_64 环境安装 RKNN Toolkit 2，并从官方 Model Zoo 取得优化版 YOLOv8n ONNX。
2. 准备已授权、已清理隐私的校准图片列表，运行：

   ```bash
   python scripts/convert_yolov8_rknn.py \
     --onnx /path/to/yolov8n.onnx \
     --dataset /path/to/dataset.txt \
     --output /path/to/yolov8n_rk3566.rknn
   ```

3. 自行取得与设备兼容的 `rknn_api.h` 和 Android arm64 `librknnrt.so`，分别放到
   `android-app/app/src/main/cpp/` 与 `android-app/app/src/main/jniLibs/arm64-v8a/` 后编译 APK。
   两者都在 [rknn-toolkit2](https://github.com/airockchip/rknn-toolkit2) 对应版本的
   `rknpu2/runtime/Android/librknn_api/` 下（`include/rknn_api.h`、`arm64-v8a/librknnrt.so`）。
   缺一不可：CMake 只在两者都存在时编译 NPU JNI 桥，否则运行时会报
   `library "librknnrt.so" not found` 并停用 NPU。
4. 把模型放入应用私有目录，文件名必须为 `yolov8n_rk3566.rknn`。模型、运行库、
   SDK 头文件和校准数据均已被 `.gitignore` 排除。

如果希望让 Codex 检查本机环境并逐步指导上述流程，请使用
[SELF_BUILD_WITH_CODEX.md](SELF_BUILD_WITH_CODEX.md) 中的提示词。Codex 只能协助执行和
核对，第三方许可证与设备使用授权仍需由使用者确认。

## 阶段 2：简单手势（后续候选）

建议采用两阶段轻量方案：

1. 手掌或手部区域检测
2. 对裁剪区域做少量静态手势分类

先支持 3～5 个差异明显的静态手势，避免一开始处理复杂动态轨迹。手势只触发本地动作，并增加持续时间、置信度和冷却时间，防止误触。

## 与 Frigate 的分工

本项目的端侧视觉结果**不会**注入 Frigate 的事件体系：Frigate 的 MQTT 和 HTTP API 只提供
状态发布与功能开关（`detect/set`、`motion/set`、`recordings/set` 等），没有接收外部检测
结果或创建事件的接口。因此：

- 帧差动作检测、人/物判断全部在设备端完成，事件时间线和端侧短片也由设备端维护。
- Frigate 只做连续录像/回放和实时预览，配置为关闭对象检测（`detect: false`）。
- 需要通知或自动化时，通过 Home Assistant 集成读取设备端状态，由 HA 自动化触发，
  而不是让 Frigate 做二次判断。
- Frigate 作为常驻读者会让摄像头持续采集，不会进入 30 秒待机。

## 工具链与许可证

- RKNN Toolkit / Runtime 应由使用者从 Rockchip 官方渠道取得。
- 模型转换脚本可以开源，但不要把来源和许可证不清晰的模型权重提交到仓库。
- 每个模型都应记录来源、许可证、输入尺寸、量化方式和精度评估。
- 数据集涉及家庭场景时，应先做隐私清理并取得被拍摄者授权。

## 建议里程碑

1. 建立不接模型的抽帧和性能测量骨架。
2. CPU 上跑通一个许可证清晰的基线模型。
3. 转换 RKNN 并验证输出一致性。
4. 接入 NPU Runtime，记录时延、CPU、内存和可用的设备健康信号；当 Thermal HAL 不可用时明确标记，不伪造温度结论。
5. 与推流并行运行 24 小时稳定性测试。
6. 再接事件通知或手势控制。
