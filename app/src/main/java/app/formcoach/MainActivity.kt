package app.formcoach

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import app.formcoach.databinding.ActivityMainBinding
import app.formcoach.pose.PoseDetectors
import app.formcoach.pose.RdlSession
import app.formcoach.ui.OverlayView
import app.formcoach.video.VideoProcessor
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private enum class Mode { CAMERA, VIDEO }

    private lateinit var b: ActivityMainBinding
    private var mode = Mode.CAMERA

    // Камера
    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var cameraProvider: ProcessCameraProvider? = null
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var liveDetector: PoseLandmarker? = null   // доступ только из cameraExecutor
    private val liveSession = RdlSession()
    private var tone: ToneGenerator? = null

    // Видео
    private var videoJob: Job? = null
    private var videoAnalysis: VideoProcessor.Analysis? = null
    private val ticker = object : Runnable {
        override fun run() {
            val a = videoAnalysis ?: return
            if (mode != Mode.VIDEO) return
            b.overlay.update(a.at(b.videoView.currentPosition.toLong()))
            b.overlay.postDelayed(this, 33)
        }
    }

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else Toast.makeText(this, R.string.need_camera, Toast.LENGTH_LONG).show()
    }

    private val pickVideo = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) startVideoAnalysis(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        tone = runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 80) }.getOrNull()

        b.btnSwitch.setOnClickListener {
            if (mode == Mode.VIDEO) {
                switchToCamera()
            } else {
                lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK)
                    CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
                liveSession.reset()
                bindCamera()
            }
        }
        b.btnVideo.setOnClickListener {
            pickVideo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
        }
        b.btnReset.setOnClickListener {
            if (mode == Mode.CAMERA) {
                liveSession.reset(); b.overlay.update(null)
            } else {
                b.videoView.seekTo(0)
            }
        }
        b.btnReport.setOnClickListener { showReport() }

        if (hasCamera()) startCamera() else askCamera.launch(Manifest.permission.CAMERA)
    }

    override fun onResume() {
        super.onResume()
        if (mode == Mode.CAMERA) openLiveDetector()
        else if (videoAnalysis != null) {
            b.videoView.start()
            b.overlay.removeCallbacks(ticker)
            b.overlay.post(ticker)
        }
    }

    override fun onPause() {
        super.onPause()
        closeLiveDetector()
        if (mode == Mode.VIDEO) b.videoView.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        videoJob?.cancel()
        closeLiveDetector()
        cameraExecutor.shutdown()
        tone?.release()
    }

    // ---------- Камера ----------

    private fun hasCamera() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraProvider = future.get()
            bindCamera()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera() {
        val provider = cameraProvider ?: return
        provider.unbindAll()
        if (mode != Mode.CAMERA) return

        val previewSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .build()
        // Для анализа хватает ~720p: быстрее и меньше нагрузка.
        val analysisSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
            )
            .build()

        val preview = Preview.Builder().setResolutionSelector(previewSelector).build()
        preview.setSurfaceProvider(b.previewView.surfaceProvider)

        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(analysisSelector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build()
        analysis.setAnalyzer(cameraExecutor) { analyzeFrame(it) }

        val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
        try {
            provider.bindToLifecycle(this, selector, preview, analysis)
        } catch (e: Exception) {
            Log.e(TAG, "bind failed", e)
            Toast.makeText(this, "Камера недоступна: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun openLiveDetector() {
        cameraExecutor.execute {
            if (liveDetector != null) return@execute
            liveDetector = try {
                PoseDetectors.create(
                    this, RunningMode.LIVE_STREAM,
                    onResult = { result, image ->
                        val state = liveSession.process(
                            PoseDetectors.firstPose(result), image.width, image.height, result.timestampMs()
                        )
                        if (state.justCompleted != null) {
                            tone?.startTone(
                                if (state.justCompleted.allOk) ToneGenerator.TONE_PROP_BEEP
                                else ToneGenerator.TONE_PROP_NACK, 150
                            )
                        }
                        runOnUiThread { if (mode == Mode.CAMERA) b.overlay.update(state) }
                    },
                    onError = { e -> Log.e(TAG, "pose error", e) },
                )
            } catch (e: Exception) {
                Log.e(TAG, "detector init failed", e)
                runOnUiThread {
                    Toast.makeText(this, "Не удалось загрузить модель: ${e.message}", Toast.LENGTH_LONG).show()
                }
                null
            }
        }
    }

    private fun closeLiveDetector() {
        if (cameraExecutor.isShutdown) return
        cameraExecutor.execute {
            liveDetector?.close()
            liveDetector = null
        }
    }

    private fun analyzeFrame(proxy: ImageProxy) {
        val detector = liveDetector
        if (detector == null) {
            proxy.close(); return
        }
        val (src, rotation) = try {
            proxy.toBitmap() to proxy.imageInfo.rotationDegrees
        } finally {
            proxy.close()
        }
        val m = Matrix().apply {
            postRotate(rotation.toFloat())
            // Фронтальная камера в превью зеркальная — зеркалим и кадр для анализа.
            if (lensFacing == CameraSelector.LENS_FACING_FRONT) postScale(-1f, 1f)
        }
        val frame = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        try {
            detector.detectAsync(BitmapImageBuilder(frame).build(), SystemClock.uptimeMillis())
        } catch (e: Exception) {
            Log.w(TAG, "detectAsync", e)
        }
    }

    // ---------- Видео ----------

    private fun startVideoAnalysis(uri: Uri) {
        videoJob?.cancel()
        mode = Mode.VIDEO
        cameraProvider?.unbindAll()
        closeLiveDetector()
        b.previewView.visibility = View.GONE
        b.videoView.visibility = View.GONE
        b.videoView.stopPlayback()
        b.overlay.fit = OverlayView.Fit.FIT
        b.overlay.update(null)
        b.btnSwitch.setText(R.string.btn_live)
        b.status.visibility = View.VISIBLE
        b.status.text = "Анализ видео… 0%"
        videoAnalysis = null

        videoJob = lifecycleScope.launch {
            val analysis = try {
                withContext(Dispatchers.Default) {
                    VideoProcessor(applicationContext).analyze(
                        uri,
                        isCancelled = { !isActive },
                        onProgress = { p ->
                            runOnUiThread { b.status.text = "Анализ видео… ${(p * 100).roundToInt()}%" }
                        },
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "video analysis failed", e)
                b.status.text = "Не удалось обработать видео: ${e.message}"
                return@launch
            }
            if (mode != Mode.VIDEO) return@launch
            videoAnalysis = analysis
            b.status.visibility = View.GONE
            Toast.makeText(this@MainActivity, "Найдено повторов: ${analysis.session.reps.size}", Toast.LENGTH_SHORT).show()
            b.videoView.visibility = View.VISIBLE
            b.videoView.setVideoURI(uri)
            b.videoView.setOnPreparedListener { mp ->
                mp.isLooping = true
                b.videoView.start()
                b.overlay.removeCallbacks(ticker)
                b.overlay.post(ticker)
            }
        }
    }

    private fun switchToCamera() {
        videoJob?.cancel()
        videoAnalysis = null
        b.overlay.removeCallbacks(ticker)
        b.videoView.stopPlayback()
        b.videoView.visibility = View.GONE
        b.status.visibility = View.GONE
        b.previewView.visibility = View.VISIBLE
        b.overlay.fit = OverlayView.Fit.FILL
        b.overlay.update(null)
        b.btnSwitch.setText(R.string.btn_switch)
        mode = Mode.CAMERA
        liveSession.reset()
        openLiveDetector()
        if (hasCamera()) bindCamera() else askCamera.launch(Manifest.permission.CAMERA)
    }

    private fun showReport() {
        val text = when (mode) {
            Mode.CAMERA -> liveSession.report()
            Mode.VIDEO -> videoAnalysis?.session?.report() ?: "Видео ещё обрабатывается."
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Румынская тяга — итог")
            .setMessage(text)
            .setPositiveButton("OK", null)
            .show()
    }

    companion object {
        private const val TAG = "FormCoach"
    }
}
