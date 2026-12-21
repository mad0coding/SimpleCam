package com.simplecam

import android.Manifest
import android.content.Intent
import android.content.ContentValues
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalZeroShutterLag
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
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.simplecam.databinding.ActivityMainBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

@OptIn(ExperimentalCamera2Interop::class, ExperimentalZeroShutterLag::class)
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraExecutor: ExecutorService
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var previewUseCase: Preview? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null

    private var useFrontCamera = false
    private var videoMode = false
    private var selectedZoom = 1f
    private var applyZoomWhenStateAvailable = false
    private var boundToUltraWideCamera = false
    private var photoCaptureInProgress = false
    private var pendingPhotoCount = 0
    private var photoShutterFlashToken = 0
    private var resumeRecordingAfterLensSwitch = false
    private var presetKeyLongPressTriggered = false
    private var cameraSleeping = false
    private var consumeWakeTouchSequence = false
    private var wakeConsumedKeyCode: Int? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var displayManager: DisplayManager
    private var lastDisplayRotation = Surface.ROTATION_0
    private val rotationPreferences by lazy {
        getSharedPreferences(CameraPreferences.NAME, MODE_PRIVATE)
    }
    private var autoRotateEnabled = true
    private var lockedRotation = Surface.ROTATION_0
    private var swapVolumeKeys = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (autoRotateEnabled && ::binding.isInitialized && displayId == binding.root.display?.displayId) {
                binding.root.post {
                    hideStatusBar()
                    updateModeLayout()
                    updateUseCaseTargetRotation()
                }
            }
        }
    }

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

    private val presetKeyLongPress = Runnable {
        presetKeyLongPressTriggered = true
        cycleCapturePreset(reverse = true)
    }

    private val inactivitySleep = Runnable {
        // Do not interrupt a write, lens-switch continuation, or active recording.
        if (recording != null || photoCaptureInProgress || resumeRecordingAfterLensSwitch) {
            resetInactivityTimer()
        } else {
            sleepCamera()
        }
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
        useFrontCamera = savedInstanceState?.getBoolean(STATE_USE_FRONT_CAMERA) ?: false
        videoMode = savedInstanceState?.getBoolean(STATE_VIDEO_MODE) ?: false
        selectedZoom = savedInstanceState?.getFloat(STATE_SELECTED_ZOOM) ?: 1f
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        refreshRotationPreference()
        refreshVolumeKeyPreference()
        refreshKeepScreenOnPreference()
        hideStatusBar()

        displayManager = getSystemService(DisplayManager::class.java)
        lastDisplayRotation = displayRotation()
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
        captureToggleGroup.check(if (videoMode) R.id.videoModeButton else R.id.photoModeButton)
        zoomToggleGroup.check(
            when (selectedZoom) {
                0.5f -> R.id.zoomHalfButton
                2f -> R.id.zoomTwoButton
                else -> R.id.zoomOneButton
            },
        )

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

    /** Keeps the controls on the physical USB-C edge in all four display rotations. */
    private fun updateModeLayout() {
        val rotation = displayRotation()
        val isLandscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
        // Verified on the connected A55: USB-C is bottom at 0°, right at 90°,
        // top at 180°, and left at 270°.  These are physical-edge mappings.
        val controlAtStart = rotation == Surface.ROTATION_270
        val constraints = ConstraintSet()
        constraints.clone(binding.root)
        listOf(
            R.id.previewView,
            R.id.controlPanel,
            R.id.controlPanelExtension,
            R.id.statusText,
            R.id.zoomToggleGroup,
            R.id.captureToggleGroup,
            R.id.shutterButton,
            R.id.settingsButton,
            R.id.cameraSwitchButton,
        ).forEach { clearConstraints(constraints, it) }

        constraints.setDimensionRatio(
            R.id.previewView,
            when {
                isLandscape && videoMode -> "16:9"
                isLandscape -> "4:3"
                videoMode -> "9:16"
                else -> "3:4"
            },
        )

        constraints.constrainWidth(R.id.previewView, 0)
        constraints.constrainHeight(R.id.previewView, 0)
        // The usable controls retain their fixed physical depth. A separate
        // background extension fills any 4:3 letterbox gap without changing the
        // preview's measured size.
        constraints.constrainWidth(R.id.controlPanel, if (isLandscape) dp(208) else 0)
        constraints.constrainHeight(R.id.controlPanel, if (isLandscape) 0 else dp(208))
        constraints.constrainWidth(R.id.controlPanelExtension, 0)
        constraints.constrainHeight(R.id.controlPanelExtension, 0)
        constraints.constrainWidth(R.id.zoomToggleGroup, ConstraintSet.WRAP_CONTENT)
        constraints.constrainWidth(R.id.captureToggleGroup, ConstraintSet.WRAP_CONTENT)
        constraints.constrainWidth(R.id.shutterButton, if (isLandscape) dp(176) else dp(160))
        constraints.constrainHeight(R.id.shutterButton, dp(56))

        if (isLandscape) {
            if (videoMode) {
                // Video may extend below the control strip. The semi-transparent
                // controls stay fixed while the viewfinder gets the full display.
                constraints.connect(R.id.previewView, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
                constraints.connect(R.id.previewView, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
                constraints.connect(R.id.previewView, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
                constraints.connect(R.id.previewView, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
            } else if (controlAtStart) {
                constraints.connect(R.id.previewView, ConstraintSet.START, R.id.controlPanel, ConstraintSet.END)
                constraints.connect(R.id.previewView, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
                constraints.setHorizontalBias(R.id.previewView, 1f)
            } else {
                constraints.connect(R.id.previewView, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
                constraints.connect(R.id.previewView, ConstraintSet.END, R.id.controlPanel, ConstraintSet.START)
                constraints.setHorizontalBias(R.id.previewView, 0f)
            }
            if (controlAtStart) {
                constraints.connect(R.id.controlPanel, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            } else {
                constraints.connect(R.id.controlPanel, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            }
            constraints.connect(R.id.controlPanel, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
            constraints.connect(R.id.controlPanel, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
            if (!videoMode) {
                constraints.connect(R.id.previewView, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
                constraints.connect(R.id.previewView, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
                constraints.connect(R.id.controlPanelExtension, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
                constraints.connect(R.id.controlPanelExtension, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
                if (controlAtStart) {
                    constraints.connect(R.id.controlPanelExtension, ConstraintSet.START, R.id.controlPanel, ConstraintSet.END)
                    constraints.connect(R.id.controlPanelExtension, ConstraintSet.END, R.id.previewView, ConstraintSet.START)
                } else {
                    constraints.connect(R.id.controlPanelExtension, ConstraintSet.START, R.id.previewView, ConstraintSet.END)
                    constraints.connect(R.id.controlPanelExtension, ConstraintSet.END, R.id.controlPanel, ConstraintSet.START)
                }
            }

            constraints.connect(R.id.settingsButton, ConstraintSet.START, R.id.controlPanel, ConstraintSet.START, dp(22))
            constraints.connect(R.id.settingsButton, ConstraintSet.TOP, R.id.controlPanel, ConstraintSet.TOP, dp(16))
            constraints.connect(R.id.cameraSwitchButton, ConstraintSet.END, R.id.controlPanel, ConstraintSet.END, dp(22))
            constraints.connect(R.id.cameraSwitchButton, ConstraintSet.TOP, R.id.controlPanel, ConstraintSet.TOP, dp(16))
            constraints.connect(R.id.zoomToggleGroup, ConstraintSet.START, R.id.controlPanel, ConstraintSet.START, dp(10))
            constraints.connect(R.id.zoomToggleGroup, ConstraintSet.END, R.id.controlPanel, ConstraintSet.END, dp(10))
            constraints.connect(R.id.zoomToggleGroup, ConstraintSet.TOP, R.id.settingsButton, ConstraintSet.BOTTOM, dp(20))
            constraints.setHorizontalBias(R.id.zoomToggleGroup, 0.5f)
            constraints.connect(R.id.captureToggleGroup, ConstraintSet.START, R.id.controlPanel, ConstraintSet.START, dp(10))
            constraints.connect(R.id.captureToggleGroup, ConstraintSet.END, R.id.controlPanel, ConstraintSet.END, dp(10))
            constraints.connect(R.id.captureToggleGroup, ConstraintSet.TOP, R.id.zoomToggleGroup, ConstraintSet.BOTTOM, dp(16))
            constraints.setHorizontalBias(R.id.captureToggleGroup, 0.5f)
            constraints.connect(R.id.shutterButton, ConstraintSet.START, R.id.controlPanel, ConstraintSet.START)
            constraints.connect(R.id.shutterButton, ConstraintSet.END, R.id.controlPanel, ConstraintSet.END)
            constraints.connect(R.id.shutterButton, ConstraintSet.BOTTOM, R.id.controlPanel, ConstraintSet.BOTTOM, dp(20))
            if (controlAtStart) {
                constraints.connect(R.id.statusText, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END, dp(16))
            } else {
                constraints.connect(R.id.statusText, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START, dp(16))
            }
            constraints.connect(R.id.statusText, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP, dp(16))
        } else {
            val reversePortrait = rotation == Surface.ROTATION_180
            constraints.connect(R.id.controlPanel, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            constraints.connect(R.id.controlPanel, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            constraints.connect(
                R.id.controlPanel,
                if (reversePortrait) ConstraintSet.TOP else ConstraintSet.BOTTOM,
                ConstraintSet.PARENT_ID,
                if (reversePortrait) ConstraintSet.TOP else ConstraintSet.BOTTOM,
            )
            constraints.connect(R.id.previewView, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            constraints.connect(R.id.previewView, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            if (videoMode) {
                constraints.connect(R.id.previewView, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
                constraints.connect(R.id.previewView, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
                constraints.setVerticalBias(R.id.previewView, if (reversePortrait) 1f else 0f)
            } else if (reversePortrait) {
                constraints.connect(R.id.previewView, ConstraintSet.TOP, R.id.controlPanel, ConstraintSet.BOTTOM)
                constraints.connect(R.id.previewView, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
                constraints.setVerticalBias(R.id.previewView, 1f)
            } else {
                constraints.connect(R.id.previewView, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
                constraints.connect(R.id.previewView, ConstraintSet.BOTTOM, R.id.controlPanel, ConstraintSet.TOP)
                constraints.setVerticalBias(R.id.previewView, 0f)
            }
            if (!videoMode) {
                constraints.connect(R.id.controlPanelExtension, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
                constraints.connect(R.id.controlPanelExtension, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
                if (reversePortrait) {
                    constraints.connect(R.id.controlPanelExtension, ConstraintSet.TOP, R.id.controlPanel, ConstraintSet.BOTTOM)
                    constraints.connect(R.id.controlPanelExtension, ConstraintSet.BOTTOM, R.id.previewView, ConstraintSet.TOP)
                } else {
                    constraints.connect(R.id.controlPanelExtension, ConstraintSet.TOP, R.id.previewView, ConstraintSet.BOTTOM)
                    constraints.connect(R.id.controlPanelExtension, ConstraintSet.BOTTOM, R.id.controlPanel, ConstraintSet.TOP)
                }
            }

            constraints.connect(R.id.shutterButton, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            constraints.connect(R.id.shutterButton, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            constraints.connect(R.id.settingsButton, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START, dp(24))
            constraints.connect(R.id.cameraSwitchButton, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END, dp(24))
            constraints.connect(R.id.zoomToggleGroup, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            constraints.connect(R.id.zoomToggleGroup, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            constraints.connect(R.id.captureToggleGroup, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            constraints.connect(R.id.captureToggleGroup, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            if (reversePortrait) {
                constraints.connect(R.id.shutterButton, ConstraintSet.TOP, R.id.controlPanel, ConstraintSet.TOP, dp(12))
                constraints.connect(R.id.settingsButton, ConstraintSet.TOP, R.id.controlPanel, ConstraintSet.TOP, dp(14))
                constraints.connect(R.id.cameraSwitchButton, ConstraintSet.TOP, R.id.controlPanel, ConstraintSet.TOP, dp(14))
                constraints.connect(R.id.captureToggleGroup, ConstraintSet.TOP, R.id.shutterButton, ConstraintSet.BOTTOM, dp(10))
                constraints.connect(R.id.zoomToggleGroup, ConstraintSet.TOP, R.id.captureToggleGroup, ConstraintSet.BOTTOM, dp(10))
                constraints.connect(R.id.statusText, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START, dp(16))
                constraints.connect(R.id.statusText, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM, dp(16))
            } else {
                constraints.connect(R.id.shutterButton, ConstraintSet.BOTTOM, R.id.controlPanel, ConstraintSet.BOTTOM, dp(12))
                constraints.connect(R.id.settingsButton, ConstraintSet.BOTTOM, R.id.controlPanel, ConstraintSet.BOTTOM, dp(14))
                constraints.connect(R.id.cameraSwitchButton, ConstraintSet.BOTTOM, R.id.controlPanel, ConstraintSet.BOTTOM, dp(14))
                constraints.connect(R.id.captureToggleGroup, ConstraintSet.BOTTOM, R.id.shutterButton, ConstraintSet.TOP, dp(10))
                constraints.connect(R.id.zoomToggleGroup, ConstraintSet.BOTTOM, R.id.captureToggleGroup, ConstraintSet.TOP, dp(10))
                constraints.connect(R.id.statusText, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START, dp(16))
                constraints.connect(R.id.statusText, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP, dp(16))
            }
            constraints.setHorizontalBias(R.id.zoomToggleGroup, 0.5f)
            constraints.setHorizontalBias(R.id.captureToggleGroup, 0.5f)
            constraints.setHorizontalBias(R.id.shutterButton, 0.5f)
        }
        constraints.applyTo(binding.root)

        binding.controlPanel.setBackgroundResource(
            if (videoMode) android.R.color.transparent else R.color.camera_panel,
        )
        binding.controlPanelExtension.setBackgroundResource(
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

    private fun clearConstraints(constraints: ConstraintSet, viewId: Int) {
        constraints.clear(viewId, ConstraintSet.START)
        constraints.clear(viewId, ConstraintSet.END)
        constraints.clear(viewId, ConstraintSet.TOP)
        constraints.clear(viewId, ConstraintSet.BOTTOM)
    }

    /** Leaves navigation available while keeping the viewfinder's 4:3 size symmetric. */
    private fun hideStatusBar() {
        WindowInsetsControllerCompat(window, binding.root).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.statusBars())
        }
    }

    /** Applies the setting saved by SettingsActivity without changing the current framing. */
    private fun refreshRotationPreference() {
        autoRotateEnabled = rotationPreferences.getBoolean(CameraPreferences.AUTO_ROTATE, true)
        if (!autoRotateEnabled) {
            lockedRotation = rotationPreferences.getInt(
                CameraPreferences.LOCKED_ROTATION,
                binding.root.display?.rotation ?: Surface.ROTATION_0,
            )
        }
        if (recording == null) {
            requestedOrientation = if (autoRotateEnabled) {
                ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            } else {
                // SCREEN_ORIENTATION_LOCKED would lock whichever physical direction happens
                // to be current during a cold start. Use the saved direction explicitly.
                orientationForRotation(lockedRotation)
            }
        }
    }

    /** Re-read the setting after returning from the settings screen. */
    private fun refreshVolumeKeyPreference() {
        swapVolumeKeys = rotationPreferences.getBoolean(CameraPreferences.SWAP_VOLUME_KEYS, false)
    }

    /** Applies the shared screen-on setting whenever this activity becomes visible. */
    private fun refreshKeepScreenOnPreference() {
        if (rotationPreferences.getBoolean(CameraPreferences.KEEP_SCREEN_ON, true)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun orientationForRotation(rotation: Int): Int = when (rotation) {
        Surface.ROTATION_90 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        Surface.ROTATION_180 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
        Surface.ROTATION_270 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
        else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun displayRotation(): Int = if (autoRotateEnabled) {
        binding.root.display?.rotation ?: Surface.ROTATION_0
    } else {
        lockedRotation
    }

    private fun updateUseCaseTargetRotation() {
        val rotation = displayRotation()
        if (rotation == lastDisplayRotation) return
        lastDisplayRotation = rotation
        previewUseCase?.targetRotation = rotation
        imageCapture?.targetRotation = rotation
        videoCapture?.targetRotation = rotation
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // This also runs once after a cold start when a saved locked direction differs
        // from the phone's current physical pose. Layout still uses lockedRotation.
        binding.root.post {
            hideStatusBar()
            updateModeLayout()
            updateUseCaseTargetRotation()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshRotationPreference()
        refreshVolumeKeyPreference()
        refreshKeepScreenOnPreference()
        hideStatusBar()
        displayManager.registerDisplayListener(displayListener, mainHandler)
        binding.root.post {
            updateModeLayout()
            updateUseCaseTargetRotation()
        }
        resetInactivityTimer()
    }

    override fun onPause() {
        displayManager.unregisterDisplayListener(displayListener)
        mainHandler.removeCallbacks(inactivitySleep)
        super.onPause()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (consumeWakeTouchSequence) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                consumeWakeTouchSequence = false
            }
            return true
        }
        if (cameraSleeping) {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                consumeWakeTouchSequence = true
                wakeCamera()
            }
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) resetInactivityTimer()
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (wakeConsumedKeyCode == event.keyCode) {
            if (event.action == KeyEvent.ACTION_UP) wakeConsumedKeyCode = null
            return true
        }
        if (cameraSleeping) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                wakeConsumedKeyCode = event.keyCode
                wakeCamera()
            }
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) resetInactivityTimer()
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            shutterVolumeKey() -> {
                // Ignore long-press repeats: each physical press is one shutter action.
                if (event.repeatCount == 0) performShutterAction()
                return true
            }

            presetVolumeKey() -> {
                if (event.repeatCount == 0) {
                    presetKeyLongPressTriggered = false
                    if (event.isLongPress) {
                        // Also support injected accessibility / ADB long-press events.
                        presetKeyLongPress.run()
                    } else {
                        mainHandler.postDelayed(presetKeyLongPress, LONG_PRESS_TIMEOUT_MS)
                    }
                }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == presetVolumeKey()) {
            mainHandler.removeCallbacks(presetKeyLongPress)
            if (!presetKeyLongPressTriggered) cycleCapturePreset(reverse = false)
            presetKeyLongPressTriggered = false
            return true
        }
        if (keyCode == shutterVolumeKey()) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun shutterVolumeKey(): Int = if (swapVolumeKeys) {
        KeyEvent.KEYCODE_VOLUME_DOWN
    } else {
        KeyEvent.KEYCODE_VOLUME_UP
    }

    private fun presetVolumeKey(): Int = if (swapVolumeKeys) {
        KeyEvent.KEYCODE_VOLUME_UP
    } else {
        KeyEvent.KEYCODE_VOLUME_DOWN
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
        if (cameraSleeping) return
        binding.statusText.setText(R.string.status_starting_camera)
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraProvider = future.get()
            if (!cameraSleeping) bindCameraUseCases()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCameraUseCases() {
        if (cameraSleeping) return
        val provider = cameraProvider ?: return
        if (recording != null) return
        val targetRotation = binding.previewView.display?.rotation ?: Surface.ROTATION_0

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
            .setTargetRotation(targetRotation)
            .build()
            .also {
            it.surfaceProvider = binding.previewView.surfaceProvider
        }

        try {
            provider.unbindAll()
            previewUseCase = preview
            lastDisplayRotation = targetRotation
            applyZoomWhenStateAvailable = true
            camera = if (videoMode) {
                imageCapture = null
                val recorder = Recorder.Builder()
                    .setQualitySelector(QualitySelector.from(Quality.FHD))
                    .build()
                val capture = VideoCapture.withOutput(recorder)
                    .also { it.targetRotation = targetRotation }
                videoCapture = capture
                provider.bindToLifecycle(this, selector, preview, capture)
            } else {
                videoCapture = null
                val capture = ImageCapture.Builder()
                    // Uses the device's recent-frame ring buffer when supported; CameraX
                    // falls back to minimize-latency on cameras without ZSL support.
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG)
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(
                                AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY,
                            )
                            .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                            .build(),
                    )
                    .setTargetRotation(targetRotation)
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

    private fun resetInactivityTimer() {
        mainHandler.removeCallbacks(inactivitySleep)
        val timeoutMs = rotationPreferences.getLong(
            CameraPreferences.CAMERA_IDLE_TIMEOUT_MS,
            DEFAULT_CAMERA_IDLE_TIMEOUT_MS,
        )
        if (!cameraSleeping && timeoutMs > 0L) {
            mainHandler.postDelayed(inactivitySleep, timeoutMs)
        }
    }

    private fun sleepCamera() {
        if (cameraSleeping || recording != null || photoCaptureInProgress || resumeRecordingAfterLensSwitch) return
        cameraSleeping = true
        mainHandler.removeCallbacks(presetKeyLongPress)
        presetKeyLongPressTriggered = false
        cameraProvider?.unbindAll()
        camera = null
        previewUseCase = null
        imageCapture = null
        videoCapture = null
        binding.sleepOverlay.visibility = View.VISIBLE
        binding.sleepMessage.visibility = View.VISIBLE
        binding.statusText.setText(R.string.status_camera_sleeping)
    }

    private fun wakeCamera() {
        if (!cameraSleeping) return
        cameraSleeping = false
        binding.sleepOverlay.visibility = View.GONE
        binding.sleepMessage.visibility = View.GONE
        startCamera()
        resetInactivityTimer()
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
        val capture = imageCapture ?: return
        if (pendingPhotoCount >= MAX_PENDING_PHOTOS) {
            // Keep the full queue visibly red until a completed save creates room.
            showPhotoQueueFull()
            return
        }

        val requestedAtMs = SystemClock.elapsedRealtime()
        pendingPhotoCount += 1
        photoCaptureInProgress = true
        // Lens/mode changes would rebind the camera and invalidate queued requests,
        // but the shutter stays enabled for the next queued photo.
        setControlsEnabled(false)
        showPhotoAccepted()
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

        Log.i(TAG, "Photo timing: $name requested")
        capture.takePicture(output, cameraExecutor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                Log.i(
                    TAG,
                    "Photo timing: $name saved in ${SystemClock.elapsedRealtime() - requestedAtMs} ms",
                )
                runOnUiThread {
                    completePhotoRequest()
                    binding.statusText.setText(R.string.status_photo_saved)
                }
            }

            override fun onError(error: ImageCaptureException) {
                Log.e(
                    TAG,
                    "Photo timing: $name failed after ${SystemClock.elapsedRealtime() - requestedAtMs} ms",
                    error,
                )
                runOnUiThread {
                    completePhotoRequest()
                    binding.statusText.setText(R.string.status_error)
                    Toast.makeText(this@MainActivity, error.message, Toast.LENGTH_LONG).show()
                }
            }
        })
    }

    private fun showPhotoAccepted() {
        photoShutterFlashToken += 1
        val token = photoShutterFlashToken
        if (pendingPhotoCount >= MAX_PENDING_PHOTOS) {
            showPhotoQueueFull()
            return
        }
        setShutterActive(true)
        binding.shutterButton.text = "拍照中"
        binding.root.postDelayed({
            if (token == photoShutterFlashToken && pendingPhotoCount < MAX_PENDING_PHOTOS && !videoMode) {
                setShutterActive(false)
                updateShutterText()
            }
        }, PHOTO_SHUTTER_FLASH_MS)
    }

    private fun showPhotoQueueFull() {
        photoShutterFlashToken += 1
        setShutterActive(true)
        binding.shutterButton.text = "保存中"
    }

    private fun completePhotoRequest() {
        if (pendingPhotoCount > 0) pendingPhotoCount -= 1
        photoCaptureInProgress = pendingPhotoCount > 0
        if (pendingPhotoCount == 0) setControlsEnabled(true)
        // A single saved file creates a queue slot, so the shutter becomes available
        // immediately rather than waiting for every pending image to finish saving.
        if (pendingPhotoCount < MAX_PENDING_PHOTOS && !videoMode) {
            photoShutterFlashToken += 1
            setShutterActive(false)
            updateShutterText()
        }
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
        // A recording keeps one fixed video orientation.  Unlock it once finalized.
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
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
                        refreshRotationPreference()
                        binding.statusText.setText(R.string.status_video_saved)
                        setShutterActive(false)
                        updateShutterText()
                        setControlsEnabled(true)
                        resetInactivityTimer()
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
        mainHandler.removeCallbacks(presetKeyLongPress)
        mainHandler.removeCallbacks(inactivitySleep)
        recording?.close()
        cameraExecutor.shutdown()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_USE_FRONT_CAMERA, useFrontCamera)
        outState.putBoolean(STATE_VIDEO_MODE, videoMode)
        outState.putFloat(STATE_SELECTED_ZOOM, selectedZoom)
        super.onSaveInstanceState(outState)
    }

    private companion object {
        const val TAG = "SimpleCam"
        const val LONG_PRESS_TIMEOUT_MS = 500L
        const val LENS_SWITCH_RESUME_DELAY_MS = 350L
        const val MAX_PENDING_PHOTOS = 5
        const val PHOTO_SHUTTER_FLASH_MS = 120L
        const val DEFAULT_CAMERA_IDLE_TIMEOUT_MS = 2 * 60 * 1_000L
        const val NANOS_PER_SECOND = 1_000_000_000L
        const val STATE_USE_FRONT_CAMERA = "use_front_camera"
        const val STATE_VIDEO_MODE = "video_mode"
        const val STATE_SELECTED_ZOOM = "selected_zoom"
    }
}
