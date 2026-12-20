package org.e11camera.edge

import java.io.File

/**
 * 设备硬件能力探测。
 *
 * E11（RK3566）的硬件控制依赖 /vendor/bin/hw/ipcamera_test 与 /sys/class/leds；
 * M11（Amlogic S905L3）两者都不存在，也没有 RKNN 运行库。
 * 能力缺失时云台、灯光与 NPU 相关接口安全停用，网页隐藏对应控件，
 * 不影响采集、编码、推流与音频守护。
 */
object DeviceCapabilities {

    /** 是否具备 E11 厂商硬件控制程序（电机、IR-CUT、补光、场景模式）。 */
    val hasVendorTool: Boolean = File("/vendor/bin/hw/ipcamera_test").exists()

    /** 是否存在 sysfs LED 节点（RGB、红外、心跳、存储活动灯）；写入需要 root shell。 */
    val hasSysfsLeds: Boolean =
        File("/sys/class/leds").isDirectory && ShellUtil.hasRoot()

    /** 是否具备云台电机控制条件（厂商工具 + root shell）。 */
    val hasMotor: Boolean = hasVendorTool && ShellUtil.hasRoot()

    /**
     * RKNN NPU 只在 E11（arm64 + librknnrt.so）可用；
     * M11 为 armeabi-v7a 且无该库，NPU 视觉实验整体停用。
     */
    val hasNpu: Boolean = false
}
