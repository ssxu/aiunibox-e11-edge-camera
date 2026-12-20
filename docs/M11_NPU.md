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
- **性能**：在可执行的前提下，NNAPI（NPU）仍显著慢于 CPU（XNNPACK）：

  | 模型 | NNAPI (ovx-driver) | CPU (XNNPACK) |
  | --- | --- | --- |
  | fp32 (13.4 MB) | 7703.3 ms | 1585.3 ms |
  | dynamic_range_quant (3.6 MB) | 1782.6 ms | 1549.8 ms |
  | full_integer_quant (3.6 MB) | SIGILL 崩溃 | 未测（int8 CPU 内核在本机同样会 SIGILL） |

- **建议**：M11 端侧推理使用 TFLite **CPU delegate（XNNPACK）**，不要开启 NNAPI。
  模型可采用 dynamic_range 量化把体积从 13.4 MB 降到 3.6 MB，CPU 耗时基本不变
  （1549.8 ms vs 1585.3 ms）。`DeviceCapabilities.hasNpu` 应保持 `false`，
  主项目继续走 CPU 推理路径。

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

## 对主项目的影响

- 不接入 NNAPI delegate，也不引入 RKNN/native 桥接；TFLite Interpreter 使用默认 CPU 路径即可。
- 若后续要减小模型体积，可用 dynamic_range 量化版（CPU 速度相当）。
- 全 int8 量化在该 NNAPI 实现上不可用，避免在 M11 上启用。
