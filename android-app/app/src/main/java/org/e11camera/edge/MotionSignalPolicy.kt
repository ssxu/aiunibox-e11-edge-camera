package org.e11camera.edge

import kotlin.math.max

data class MotionSignalDecision(
    val regularActive: Boolean,
    val strongActive: Boolean,
    val regularThreshold: Double,
    val strongThreshold: Double
)

/** 把 1 秒短帧差和约 5 秒累计帧差合并成常规、强动作两条触发证据。 */
object MotionSignalPolicy {
    fun evaluate(shortRatio: Double, lagRatio: Double, baseThreshold: Double): MotionSignalDecision {
        val threshold = baseThreshold.coerceIn(0.001, 1.0)
        val lagThreshold = (threshold * 1.20).coerceAtMost(1.0)
        val strongThreshold = max(threshold * 3.0, threshold + 0.08).coerceAtMost(0.35)
        return MotionSignalDecision(
            regularActive = shortRatio >= threshold || lagRatio >= lagThreshold,
            strongActive = shortRatio >= strongThreshold || lagRatio >= strongThreshold,
            regularThreshold = threshold,
            strongThreshold = strongThreshold
        )
    }
}
