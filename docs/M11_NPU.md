# M11 NPU（芯原 VIP）与 TFLite / NNAPI 支持检测

本文记录在 AIUniBOX-M11 真机上对 TFLite + NNAPI delegate 方案的可用性检测，用于决定端侧推理
是否走 NPU。结论以真机实测为准。

## 结论

- M11 的 NNAPI 实现是芯原（VeriSilicon）`ovx-driver`
  （`/vendor/bin/hw/android.hardware.neuralnetworks@1.1-service-ovx-driver`，底层 `/dev/galcore`）。
  推理期间可在 logcat 看到 `ovx-driver: executeBase`，说明模型确实分发到了 NPU。
- **算子/精度支持**：
  - fp32 模型：NNAPI 可执行，无不支持算子告警，但很慢。
  - dynamic_range 量化（权重 int8、激活 fp32）：NNAPI 可执行，无告警，速度明显优于 fp32 NNAPI。
  - full integer（全 int8，输入/输出 int8）：NNAPI 在首次推理（warmup）时触发
    `Fatal signal 4 (SIGILL)`，进程崩溃，不可用。
- **性能**：NNAPI 与 CPU 的耗时、以及进程 CPU 时间（`/proc/self/stat` 的 utime+stime，含所有
  工作线程）实测如下：

  | 模型 | NNAPI 耗时 | NNAPI 进程CPU | CPU 耗时 | CPU 进程CPU |
  | --- | --- | --- | --- | --- |
  | fp32 (13.4 MB) | 7714.9 ms | **18.0 ms** | 1585.3 ms | 2342.0 ms |
  | dynamic_range_quant (3.6 MB) | 1710.9 ms | 2290.0 ms | 1552.5 ms | 2342.0 ms |
  | full_integer_quant (3.6 MB) | SIGILL 崩溃 | - | 未测（int8 内核同样 SIGILL） | - |

- **关键判断**：
  - fp32 模型在 NNAPI 下**确实完全由 NPU 执行**（进程 CPU 仅 18 ms），但 NPU 跑 fp32 极慢，
    比 CPU 慢约 4.9 倍（7714.9 ms vs 1585.3 ms）。
  - dynamic_range 量化模型在 NNAPI 下**大部分算子回退到 CPU**（进程 CPU 2290 ms，与纯 CPU 的
    2342 ms 基本一致），只有少量算子在 NPU 执行；耗时与纯 CPU 相差不大（1710.9 ms vs 1552.5 ms）。
  - 因此不存在「既比 CPU 快、又把计算搬离 CPU」的 NPU 配置：能真正用 NPU 的 fp32 太慢，
    能提速的量化模型并没有真正用上 NPU。

- **CPU（XNNPACK）模式实测占用**：dynamic_range 模型单次推理 wall 约 1.7–1.9 s，进程 CPU 时间约
  2.3 s，平均占用约 1.3 个核（`top` 采样 %CPU 在 102%–182% 波动），4 核系统上约占三分之一的
  算力。设备本身后台负载较高（system_server 等），耗时有波动。
- **建议**：
  - 实时检测场景（哭泣/姿态）使用 TFLite **CPU delegate（XNNPACK）**，不要开启 NNAPI；
    模型可用 dynamic_range 量化版，体积 13.4 MB→3.6 MB，CPU 耗时略降（1552.5 ms vs 1585.3 ms），
    内存带宽更低，对 32 位低端设备更友好。
  - 若某个场景可以接受秒级延迟、且希望把 CPU 让给其它任务（如 0.1 Hz 低频抓拍），
    可以选用 fp32 + NNAPI（CPU 占用近乎为零），但需接受约 7.7 s/帧。
  - `DeviceCapabilities.hasNpu` 保持 `false`，主项目默认走 CPU 推理路径。

## 环境

- 设备：AIUniBOX-M11，晶晨 S905L3AP-B，Android 9 / API 28，armeabi-v7a，4×Cortex-A53。
- 运行时：`tensorflow-lite:2.14.0`（Java `Interpreter`，`setUseNNAPI(true)`）。
- 模型：YOLOv8n-Pose（ONNX → onnx2tf 转换），输入 `[1,640,640,3]`，输出 `[1,56,8400]`。

## 模型转换

```bash
# fp32 / float16 / dynamic_range_quant
onnx2tf -i yolov8n-pose.onnx -o pose_int8 -b 8

# full integer（全 int8），校准数据必须是 .npy（NHWC，0..1），并显式给出 mean/std
python - <<'PY'
import numpy as np
np.save('calib_images.npy', np.random.rand(8, 640, 640, 3).astype('float32'))
PY
onnx2tf -i yolov8n-pose.onnx -o pose_int8 -oiqt \
  -cioqp images calib_images.npy 0.0,0.0,0.0 1.0,1.0,1.0 -b 8
```

注意：`-oiqt` 的 `-cioqp` 需要 `input_op_name / npy 路径 / mean / std` 四项齐全，
且 numpy 文件路径指向 `.npy`（指向 `.npz` 会报 `NpzFile object has no attribute shape`）。

## 探针与崩溃证据

自检应用遍历 assets 下的 `*.tflite`，分别用 NNAPI 与 CPU 各跑 5 次取平均耗时。
全 int8 模型 NNAPI 阶段日志：

```
I NNPROBE : pose_int8.tflite/nnapi output[0]=[1, 56, 8400] type=INT8
F libc    : Fatal signal 4 (SIGILL), code 1 (ILL_ILLOPC), fault addr 0x92147a78
            in tid (...) (Thread-2), pid (...) (org.m11.nnprobe)
F DEBUG   : #00 pc ... /data/app/org.m11.nnprobe-.../base.apk
```

## 其它路径：Paddle Lite + Amlogic NPU DDK

Paddle Lite 官方提供「晶晨 NPU 部署示例」，经 NNAdapter 把 Paddle 算子转成 Amlogic NPU 组网 API，
底层是晶晨 NPU DDK（`libamlnpu_ddk.so` / `libnnsdk_lite.so` / `libnnrt.so` 等，依赖芯原 galcore
驱动，建议版本 6.4.4.3）。官方支持芯片为 C308X、A311D、S905D3(Android)，性能示例（S905D3
Android，1.2 TOPS INT8，全 int8 模型）：mobilenet_v1 CPU 280.5 ms vs NPU 13.4 ms，resnet50
CPU 787.5 ms vs NPU 42.9 ms，约 20 倍提升。

与本文 TFLite/NNAPI 路径相比，该路径绕开 Android NNAPI HAL、直接对芯原 NPU 组网，理论上能同时
获得低 CPU 占用与高吞吐。但用于 M11（`ro.soc.model = S905L3AP-B`）需先验证：

- 该型号不在官方支持列表，DDK 预编译库按芯片分目录（a311d / s905d3），无 s905l3 版本；
  本机 galcore 已加载（`/dev/galcore`、`/sys/module/galcore` 存在），但版本无法直接读取，需实测。
- YOLOv8-Pose 的算子（SiLU、Resize、Concat、动态形状等）是否在 NNAdapter/Amlogic NPU 支持范围
  未知，官方示例仅覆盖 MobileNet/ResNet/SSD-MobileNet。
- 需要交叉编译 Paddle Lite（Android armv7 + NNAdapter + amlogic_npu），并把模型转为 Paddle 格式。
- 厂商 DDK 库属第三方二进制，按项目约定不分发，仅限设备端研究使用。

### 真机兼容性探测（Paddle Lite generic demo / 芯原 TIM-VX）

官方 `PaddleLite-generic-demo.tar.gz` 自带 `verisilicon_timvx` 设备库（`libtim-vx.so`、
`libverisilicon_timvx.so`、`libnnadapter.so` 及芯原 SDK 6.4.4.3 的 `libGAL/libOpenVX/
libNNGPUBinary/libNNVXCBinary` 等），不需要 Amlogic DDK 的 `amlogic_npu` 库。用
`image_classification_demo`（mobilenet_v1_int8_224_per_layer，`NNADAPTER_DEVICE_NAMES=
verisilicon_timvx`，Android armeabi-v7a）在 M11 真机运行的结果：

- 库加载、模型解析、算子转换（`ConvertConv2D`）均成功，说明 TIM-VX 栈能识别模型并尝试组网。
- 执行阶段在 `tim/vx/tensor.cc Init:331` 报 `Create tensor fail!` 并段错误退出。
- 用设备 `/vendor/lib` 的芯原库替换 SDK 库后，改为 `dlopen` 符号缺失：
  `cannot locate symbol "gcSetHWCaps" referenced by libOpenVX.so`。设备 `libGAL.so` 与 SDK
  `libGAL.so` 均无该符号。

结论：**M11 的 galcore 驱动与 Paddle Lite 附带的 SDK 6.4.4.3 不兼容**（缺少 `gcSetHWCaps`
等符号），当前无法运行芯原 TIM-VX 的 NPU 路径。

进一步核对：

- 本机 `/vendor/lib/modules/galcore.ko` 版本为 **6.4.8.7.7**（比 SDK 的 6.4.4.3 更新），但两者
  是不同分支：SDK 6.4.4.3 的 `libOpenVX.so` 依赖 6.4.4.3 内核符号 `gcSetHWCaps`，6.4.8.7.7
  不提供。所以不是「驱动太旧」，而是内核与用户态 SDK 版本分支不匹配。
- 官方 `verisilicon_timvx/viv_sdk_6_4_4_3` 提供 Android armv7 的
  `s905d3/4.9.113/galcore.ko` 与 `a311d/4.9.113/galcore.ko`（内核 4.9.113、vermagic `4.9.y`
  与本机一致），但**没有 S905L3AP-B 对应模块**，且模块针对 S905D3/A311D 芯片。
- 尝试热替换：`rmmod galcore` 返回 `Try again`（EBUSY），模块 refcnt=2、被 GPU/显示占用，
  运行时无法卸载；未修改 `/vendor`，设备保持原状。

要启用该 NPU 路径，需设备厂商提供与 S905L3AP-B 匹配的 6.4.4.3（或 6.4.8.x）内核驱动及配套
用户态 SDK，当前条件下不可用。

### 姿态检测模型（Paddle Lite）

官方 generic demo 自带 `keypoint_detection_demo`（PP-TinyPose），含 Android armeabi-v7a
预编译二进制、`tinypose_128_96` / `tinypose_256_192` 配置，模型
`tinypose_fp32_128_96` / `tinypose_int8_128_96_per_channel` 可从官方地址下载。PP-TinyPose 是
PaddleDetection 面向移动端的多人关键点检测模型（COCO AP 50.3），可作为本项目姿态检测的替代
方案（与 YOLOv8-Pose 相比更贴合 Paddle 生态）。注意它同样受上述 NPU 驱动版本限制；在 CPU
后端可运行，但不省 CPU。

## 对主项目的影响

- 不接入 NNAPI delegate，也不引入 RKNN/native 桥接；TFLite Interpreter 使用默认 CPU 路径即可。
- 若后续要减小模型体积，可用 dynamic_range 量化版（CPU 速度相当）。
- 全 int8 量化在该 NNAPI 实现上不可用，避免在 M11 上启用。
