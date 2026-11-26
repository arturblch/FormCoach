package app.formcoach.video

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import app.formcoach.pose.LiveState
import app.formcoach.pose.PoseDetectors
import app.formcoach.pose.RdlSession
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.vision.core.RunningMode

/** Покадровый анализ видео из галереи. Результат проигрывается синхронно с VideoView. */
class VideoProcessor(private val ctx: Context) {

    class Analysis(val frames: List<Pair<Long, LiveState>>, val session: RdlSession) {
        /** Состояние на момент воспроизведения posMs (последний кадр не позже). */
        fun at(posMs: Long): LiveState? {
            if (frames.isEmpty()) return null
            var lo = 0
            var hi = frames.size - 1
            while (lo < hi) {
                val mid = (lo + hi + 1) / 2
                if (frames[mid].first <= posMs) lo = mid else hi = mid - 1
            }
            return frames[lo].second
        }
    }

    fun analyze(
        uri: Uri,
        fps: Int = 15,
        isCancelled: () -> Boolean,
        onProgress: (Float) -> Unit,
    ): Analysis {
        val retriever = MediaMetadataRetriever()
        retriever.setDataSource(ctx, uri)
        val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull() ?: 0L
        val detector = PoseDetectors.create(ctx, RunningMode.VIDEO)
        val session = RdlSession()
        val frames = ArrayList<Pair<Long, LiveState>>()
        val step = 1000L / fps
        try {
            var t = 0L
            while (t <= duration && !isCancelled()) {
                val frame = retriever.getFrameAtTime(t * 1000, MediaMetadataRetriever.OPTION_CLOSEST)
                if (frame != null) {
                    val bmp = if (frame.config == Bitmap.Config.ARGB_8888) frame
                    else frame.copy(Bitmap.Config.ARGB_8888, false)
                    val result = detector.detectForVideo(BitmapImageBuilder(bmp).build(), t)
                    val state = session.process(PoseDetectors.firstPose(result), bmp.width, bmp.height, t)
                    frames += t to state
                }
                onProgress(if (duration > 0) t.toFloat() / duration else 1f)
                t += step
            }
        } finally {
            detector.close()
            retriever.release()
        }
        return Analysis(frames, session)
    }
}
