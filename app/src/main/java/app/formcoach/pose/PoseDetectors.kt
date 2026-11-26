package app.formcoach.pose

import android.content.Context
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarkerResult

object PoseDetectors {
    const val MODEL = "pose_landmarker_full.task"

    /** CPU надёжнее на всех устройствах; GPU можно включить, если телефон тянет. */
    var useGpu = false

    fun create(
        ctx: Context,
        mode: RunningMode,
        onResult: ((PoseLandmarkerResult, MPImage) -> Unit)? = null,
        onError: ((RuntimeException) -> Unit)? = null,
    ): PoseLandmarker {
        fun build(delegate: Delegate): PoseLandmarker {
            val base = BaseOptions.builder()
                .setModelAssetPath(MODEL)
                .setDelegate(delegate)
                .build()
            val b = PoseLandmarker.PoseLandmarkerOptions.builder()
                .setBaseOptions(base)
                .setRunningMode(mode)
                .setNumPoses(1)
                .setMinPoseDetectionConfidence(0.5f)
                .setMinPosePresenceConfidence(0.5f)
                .setMinTrackingConfidence(0.5f)
            if (mode == RunningMode.LIVE_STREAM) {
                b.setResultListener { result, image -> onResult?.invoke(result, image) }
                b.setErrorListener { e -> onError?.invoke(e) }
            }
            return PoseLandmarker.createFromOptions(ctx, b.build())
        }
        return if (useGpu) {
            try { build(Delegate.GPU) } catch (e: Exception) { build(Delegate.CPU) }
        } else build(Delegate.CPU)
    }

    /** Первый найденный человек → простые точки для ядра анализа. */
    fun firstPose(result: PoseLandmarkerResult): List<RawLandmark>? =
        result.landmarks().firstOrNull()?.map {
            RawLandmark(it.x(), it.y(), it.visibility().orElse(0f))
        }
}
