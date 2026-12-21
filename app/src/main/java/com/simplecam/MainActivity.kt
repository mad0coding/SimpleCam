package com.simplecam

import android.Manifest
import android.content.Intent
import android.content.ContentValues
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.ZoomState
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.content.ContextCompat
import com.simplecam.databinding.ActivityMainBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

@OptIn(ExperimentalCamera2Interop::class)
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraExecutor: ExecutorService
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null

    private var useFrontCamera = false
    private var videoMode = false
    private var selectedZoom = 1f
    private var applyZoomWhenStateAvailable = false
    private var boundToUltraWideCamera = false
    private var photoCaptureInProgress = false
    private var resumeRecordingAfterLensSwitch = false
    private var volumeDownLongPressTriggered = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private data class CapturePreset(
        val isVideo: Boolean,
        val zoom: Float,
    )

    private val capturePresets = listOf(
        CapturePreset(isVideo = false, zoom = 0.5f),
        CapturePreset(isVideo = false, zoom = 1f),
        CapturePreset(isVideo = false, zoom = 2f),
        CapturePreset(isVideo = true, zoom = 0.5f),
        CapturePreset(isVideo = true, zoom = 1f),
        CapturePreset(isVideo = true, zoom = 2f),
    )

    private val volumeDownLongPress = Runnable {
        volumeDownLongPressTriggered = true
        cycleCapturePreset(reverse = true)
    }

    /** A55's rear ultra-wide Camera2 device, verified from the attached phone. */
    private val ultraWideCameraId = "2"

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { permissions ->
        if (permissions[Manifest.permission.CAMERA] == true) {
            startCamera()
        } else {
            binding.statusText.setText(R.string.camera_permission_required)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        cameraExecutor = Executors.newSingleThreadExecutor()
        setUpControls()
        updateModeLayout()

        if (hasCameraPermission()) {
            startCamera()
        } else {
            permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
        }
    }

    private fun setUpControls() = with(binding) {
        photoModeButton.isChecked = true
        zoomOneButton.isChecked = true

        cameraSwitchButton.setOnClickListener {
            if (recording != null) return@setOnClickListener
            useFrontCamera = !useFrontCamera
            bindCameraUseCases()
        }
        settingsButton.setOnClickListener {
            startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
        }
        captureToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || recording != null) return@addOnButtonCheckedListener
            val previousVideoMode = videoMode
            videoMode = checkedId == R.id.videoModeButton
            updateShutterText()
            // Keep photo and video in separate CameraX sessions.  Binding all three
            // use cases together forces the still image down to a low shared size.
            if (videoMode != previousVideoMode) {
                updateModeLayout()
                bindCameraUseCases()
            }
        }
        zoomToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            selectedZoom = when (checkedId) {
                R.id.zoomHalfButton -> 0.5f
                R.id.zoomTwoButton -> 2f
                else -> 1f
            }
            // While recording, only the preset handler can change zoom because it
            // must decide whether a physical-lens rebind is required.
            if (recording != null) return@addOnButtonCheckedListener
            // 0.5× uses another physical camera.  Compare the requested lens with
            // the lens that is currently bound, so 1×/2× rebind back to the main camera.
            if (cameraUsesUltraWide() != boundToUltraWideCamera) {
                bindCameraUseCases()
            } else {
                applySelectedZoom()
            }
        }
        shutterButton.setOnClickListener {
            performShutterAction()
        }
    }

    /**
     * A 3:4 photo frame and a 9:16 video frame cannot both fit above the controls
     * on a portrait phone.  In video mode, extend the 9:16 preview underneath the
     * supporting controls so it matches the recorded frame instead of cropping it.
     */
    private fun updateModeLayout() {
        val constraints = ConstraintSet()
        constraints.clone(binding.root)
        constraints.setDimensionRatio(
            R.id.previewView,
            if (videoMode) "9:16" else "3:4",
        )
        constraints.clear(R.id.previewView, ConstraintSet.BOTTOM)
        constraints.connect(
            R.id.previewView,
            ConstraintSet.BOTTOM,
            if (videoMode) ConstraintSet.PARENT_ID else R.id.controlPanel,
            if (videoMode) ConstraintSet.BOTTOM else ConstraintSet.TOP,
        )

        constraints.clear(R.id.zoomToggleGroup, ConstraintSet.TOP)
        constraints.clear(R.id.zoomToggleGroup, ConstraintSet.BOTTOM)
        if (videoMode) {
            // Float the zoom presets just above the mode selector on the preview.
            constraints.connect(
                R.id.zoomToggleGroup,
                ConstraintSet.BOTTOM,
                R.id.controlPanel,
                ConstraintSet.TOP,
            )
            constraints.setVerticalBias(R.id.zoomToggleGroup, 1f)
        } else {
            // The 3:4 photo preview leaves a dedicated gap for the zoom presets.
            constraints.connect(
                R.id.zoomToggleGroup,
                ConstraintSet.TOP,
                R.id.previewView,
                ConstraintSet.BOTTOM,
            )
            constraints.connect(
                R.id.zoomToggleGroup,
                ConstraintSet.BOTTOM,
                R.id.controlPanel,
                ConstraintSet.TOP,
            )
            constraints.setVerticalBias(R.id.zoomToggleGroup, 0.5f)
        }
        constraints.applyTo(binding.root)

        binding.controlPanel.setBackgroundResource(
            if (videoMode) android.R.color.transparent else R.color.camera_panel,
        )
        val supportControlAlpha = if (videoMode) 0.65f else 1f
        binding.captureToggleGroup.alpha = supportControlAlpha
        binding.settingsButton.alpha = supportControlAlpha
        binding.cameraSwitchButton.alpha = supportControlAlpha
        binding.zoomToggleGroup.alpha = if (videoMode) 0.72f else 0.82f
        // The shutter remains completely opaque in either mode.
        binding.shutterButton.alpha = 1f
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                // Ignore long-press repeats: each physical press is one shutter action.
                if (event.repeatCount == 0) performShutterAction()
                return true
            }

            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (event.repeatCount == 0) {
                    volumeDownLongPressTriggered = false
                    if (event.isLongPress) {
                        // Also support injected accessibility / ADB long-press events.
                        volumeDownLongPress.run()
                    } else {
                        mainHandler.postDelayed(volumeDownLongPress, LONG_PRESS_TIMEOUT_MS)
                    }
                }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            mainHandler.removeCallbacks(volumeDownLongPress)
            if (!volumeDownLongPressTriggered) cycleCapturePreset(reverse = false)
            volumeDownLongPressTriggered = false
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun performShutterAction() {
        if (resumeRecordingAfterLensSwitch) return
        if (videoMode) toggleRecording() else takePhoto()
    }

    private fun cycleCapturePreset(reverse: Boolean) {
        if (photoCaptureInProgress || resumeRecordingAfterLensSwitch) return

        if (recording != null) {
            cycleRecordingPreset(reverse)
            return
        }

        val currentIndex = capturePresets.indexOfFirst { preset ->
            preset.isVideo == videoMode && preset.zoom == selectedZoom
        }.takeIf { it >= 0 } ?: 0
        val next = capturePresets[advanceIndex(currentIndex, capturePresets.size, reverse)]

        binding.captureToggleGroup.check(
            if (next.isVideo) R.id.videoModeButton else R.id.photoModeButton,
        )
        binding.zoomToggleGroup.check(
            when (next.zoom) {
                0.5f -> R.id.zoomHalfButton
                2f -> R.id.zoomTwoButton
                else -> R.id.zoomOneButton
            },
        )
    }

    private fun cycleRecordingPreset(reverse: Boolean) {
        val videoPresets = capturePresets.filter { it.isVideo }
        val currentIndex = videoPresets.indexOfFirst { it.zoom == selectedZoom }
            .takeIf { it >= 0 } ?: 0
        val next = videoPresets[advanceIndex(currentIndex, videoPresets.size, reverse)]
        val needsLensSwitch = (next.zoom == 0.5f) != boundToUltraWideCamera

        binding.zoomToggleGroup.check(
            when (next.zoom) {
                0.5f -> R.id.zoomHalfButton
                2f -> R.id.zoomTwoButton
                else -> R.id.zoomOneButton
            },
        )

        if (needsLensSwitch) {
            // CameraX must finish a recording before it can bind another physical lens.
            resumeRecordingAfterLensSwitch = true
            binding.statusText.text = "正在切换镜头…"
            recording?.stop()
        } else {
            applySelectedZoom()
        }
    }

    private fun advanceIndex(index: Int, size: Int, reverse: Boolean): Int =
        if (reverse) (index - 1 + size) % size else (index + 1) % size

    private fun startCamera() {
        binding.statusText.setText(R.string.status_starting_camera)
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraProvider = future.get()
            bindCameraUseCases()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCameraUseCases() {
        val provider = cameraProvider ?: return
        if (recording != null) return

        val shouldUseUltraWide = cameraUsesUltraWide()
        val selector = if (shouldUseUltraWide) {
            CameraSelector.Builder()
                .addCameraFilter { cameraInfos ->
                    cameraInfos.filter { cameraInfo ->
                        Camera2CameraInfo.from(cameraInfo).cameraId == ultraWideCameraId
                    }
                }
                .build()
        } else {
            CameraSelector.Builder()
                .requireLensFacing(
                    if (useFrontCamera) CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK,
                )
                .build()
        }
        val previewSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(
                if (videoMode) {
                    AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
                } else {
                    AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
                },
            )
            .build()
        val preview = Preview.Builder()
            .setResolutionSelector(previewSelector)
            .build()
            .also {
            it.surfaceProvider = binding.previewView.surfaceProvider
        }

        try {
            provider.unbindAll()
            applyZoomWhenStateAvailable = true
            camera = if (videoMode) {
                imageCapture = null
                val recorder = Recorder.Builder()
                    .setQualitySelector(QualitySelector.from(Quality.FHD))
                    .build()
                val capture = VideoCapture.withOutput(recorder)
                videoCapture = capture
                provider.bindToLifecycle(this, selector, preview, capture)
            } else {
                videoCapture = null
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(
                                AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY,
                            )
                            .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                            .build(),
                    )
                    .build()
                imageCapture = capture
                provider.bindToLifecycle(this, selector, preview, capture)
            }
            boundToUltraWideCamera = shouldUseUltraWide
            camera?.cameraInfo?.zoomState?.observe(this) { state ->
                updateZoomButtons(state)
                // setZoomRatio() emits a new ZoomState. Applying it for every emission
                // creates an endless CameraX session-update loop and eventually OOMs.
                if (applyZoomWhenStateAvailable) {
                    applyZoomWhenStateAvailable = false
                    applySelectedZoom()
                }
            }
            binding.statusText.setText(R.string.status_ready)
        } catch (error: Exception) {
            Log.e(TAG, "Failed to bind camera use cases", error)
            binding.statusText.setText(R.string.status_error)
            Toast.makeText(this, error.message ?: getString(R.string.status_error), Toast.LENGTH_LONG).show()
        }
    }

    private fun updateZoomButtons(state: ZoomState) = with(binding) {
        zoomHalfButton.isEnabled = !useFrontCamera && hasUltraWideCamera()
        zoomOneButton.isEnabled = state.minZoomRatio <= 1f && state.maxZoomRatio >= 1f
        zoomTwoButton.isEnabled = state.maxZoomRatio >= 2f

        val selectedIsAvailable = when (selectedZoom) {
            0.5f -> zoomHalfButton.isEnabled
            2f -> zoomTwoButton.isEnabled
            else -> zoomOneButton.isEnabled
        }
        if (!selectedIsAvailable) {
            selectedZoom = 1f
            zoomOneButton.isChecked = true
        }
    }

    private fun applySelectedZoom() {
        val zoomState = camera?.cameraInfo?.zoomState?.value ?: return
        // The ultra-wide device is already the desired 0.5× field of view.
        val requestedZoom = if (cameraUsesUltraWide()) 1f else selectedZoom
        val allowedZoom = requestedZoom.coerceIn(zoomState.minZoomRatio, zoomState.maxZoomRatio)
        camera?.cameraControl?.setZoomRatio(allowedZoom)
    }

    private fun cameraUsesUltraWide() = !useFrontCamera && selectedZoom == 0.5f

    private fun hasUltraWideCamera(): Boolean {
        val provider = cameraProvider ?: return false
        return provider.availableCameraInfos.any { cameraInfo ->
            Camera2CameraInfo.from(cameraInfo).cameraId == ultraWideCameraId
        }
    }

    private fun takePhoto() {
        if (photoCaptureInProgress) return
        val capture = imageCapture ?: return
        photoCaptureInProgress = true
        setShutterActive(true)
        binding.shutterButton.text = "拍照中"
        setControlsEnabled(false)
        val name = "SimpleCam_${timestamp()}"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/SimpleCam")
        }
        val output = ImageCapture.OutputFileOptions.Builder(
            contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            values,
        ).build()

        capture.takePicture(output, cameraExecutor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                runOnUiThread {
                    photoCaptureInProgress = false
                    setShutterActive(false)
                    updateShutterText()
                    setControlsEnabled(true)
                    binding.statusText.setText(R.string.status_photo_saved)
                }
            }

            override fun onError(error: ImageCaptureException) {
                Log.e(TAG, "Photo capture failed", error)
                runOnUiThread {
                    photoCaptureInProgress = false
                    setShutterActive(false)
                    updateShutterText()
                    setControlsEnabled(true)
                    binding.statusText.setText(R.string.status_error)
                    Toast.makeText(this@MainActivity, error.message, Toast.LENGTH_LONG).show()
                }
            }
        })
    }

    private fun toggleRecording() {
        val activeRecording = recording
        if (activeRecording != null) {
            activeRecording.stop()
            return
        }
        startRecording()
    }

    private fun startRecording() {
        val capture = videoCapture ?: return
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "SimpleCam_${timestamp()}")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/SimpleCam")
        }
        val output = MediaStoreOutputOptions.Builder(
            contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        ).setContentValues(values).build()

        val pending = capture.output.prepareRecording(this, output)
        val prepared = if (hasAudioPermission()) pending.withAudioEnabled() else pending
        recording = prepared.start(ContextCompat.getMainExecutor(this)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    resumeRecordingAfterLensSwitch = false
                    updateRecordingTime(0)
                    binding.shutterButton.text = "停止录像"
                    setShutterActive(true)
                    setControlsEnabled(false)
                }
                is VideoRecordEvent.Status -> {
                    updateRecordingTime(event.recordingStats.recordedDurationNanos)
                }
                is VideoRecordEvent.Finalize -> {
                    val shouldResume = resumeRecordingAfterLensSwitch && !event.hasError()
                    recording = null
                    if (event.hasError()) {
                        Log.e(TAG, "Video recording failed with error ${event.error}")
                        Toast.makeText(this, event.error.toString(), Toast.LENGTH_LONG).show()
                    }
                    if (shouldResume) {
                        bindCameraUseCases()
                        // Allow the rebound Samsung camera pipeline one frame before
                        // preparing the next video segment.
                        binding.root.postDelayed({
                            if (!isFinishing && !isDestroyed) startRecording()
                        }, LENS_SWITCH_RESUME_DELAY_MS)
                    } else {
                        resumeRecordingAfterLensSwitch = false
                        binding.statusText.setText(R.string.status_video_saved)
                        setShutterActive(false)
                        updateShutterText()
                        setControlsEnabled(true)
                    }
                }
            }
        }
    }

    private fun setControlsEnabled(enabled: Boolean) = with(binding) {
        cameraSwitchButton.isEnabled = enabled
        settingsButton.isEnabled = enabled
        captureToggleGroup.isEnabled = enabled
        zoomToggleGroup.isEnabled = enabled
        photoModeButton.isEnabled = enabled
        videoModeButton.isEnabled = enabled
        camera?.cameraInfo?.zoomState?.value?.let(::updateZoomButtons)
    }

    private fun updateShutterText() {
        binding.shutterButton.text = if (videoMode) "开始录像" else "拍照"
    }

    private fun updateRecordingTime(durationNanos: Long) {
        val totalSeconds = durationNanos / NANOS_PER_SECOND
        val seconds = totalSeconds % 60
        val minutes = (totalSeconds / 60) % 60
        val hours = totalSeconds / 3600
        val duration = if (hours > 0) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
        binding.statusText.text = getString(R.string.status_recording_time, duration)
    }

    private fun setShutterActive(active: Boolean) {
        binding.shutterButton.isActivated = active
    }

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun hasAudioPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun timestamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(volumeDownLongPress)
        recording?.close()
        cameraExecutor.shutdown()
    }

    private companion object {
        const val TAG = "SimpleCam"
        const val LONG_PRESS_TIMEOUT_MS = 500L
        const val LENS_SWITCH_RESUME_DELAY_MS = 350L
        const val NANOS_PER_SECOND = 1_000_000_000L
    }
}
