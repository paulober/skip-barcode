package skip.barcode

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Full-screen CameraX + ML Kit barcode scanner activity.
 * Returns the scanned value via RESULT_OK intent extra "barcode".
 *
 * Key reliability improvements for 1D barcodes (e.g. Code 128 on ID badges):
 * - High-resolution ImageAnalysis (1280×720 preferred) instead of CameraX's 640×480 default.
 * - Optional ML Kit format filtering via [EXTRA_FORMATS].
 * - Sliding-window majority consensus (3 matching reads within the last 5 frames / 1.5 s)
 *   to eliminate single-frame false positives without resetting on a single blurry miss.
 * - Periodic center autofocus, tap-to-focus, gentle default zoom (1.5x when supported)
 *   and pinch-to-zoom so modern wide-angle lenses focus cleanly at 20–30 cm.
 * - Localized German/English controls (built programmatically to avoid resource merging).
 */
class MLKitScanActivity : AppCompatActivity() {

    private lateinit var cameraExecutor: ExecutorService
    private lateinit var previewView: PreviewView
    private lateinit var torchButton: Button
    private lateinit var closeButton: Button
    private lateinit var hintText: TextView

    private var camera: Camera? = null
    private var analyzer: BarcodeAnalyzer? = null
    private var isProcessing = false
    private var torchEnabled = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val periodicFocusRunnable = object : Runnable {
        override fun run() {
            if (!isProcessing) {
                triggerCenterFocus()
                mainHandler.postDelayed(this, AUTO_FOCUS_INTERVAL_MS)
            }
        }
    }

    private val isGerman: Boolean
        get() = Locale.getDefault().language.equals("de", ignoreCase = true)

    companion object {
        private const val TAG = "MLKitScanActivity"
        private const val CAMERA_PERMISSION_REQUEST = 100
        private const val AUTO_FOCUS_INTERVAL_MS = 2200L
        const val EXTRA_BARCODE = "barcode"
        const val EXTRA_FORMATS = "formats"
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val dp = resources.displayMetrics.density

            val rootLayout = ConstraintLayout(this).apply {
                setBackgroundColor(Color.BLACK)
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }

            previewView = PreviewView(this).apply {
                id = View.generateViewId()
                layoutParams = ConstraintLayout.LayoutParams(
                    ConstraintLayout.LayoutParams.MATCH_PARENT,
                    ConstraintLayout.LayoutParams.MATCH_PARENT
                )
                // PERFORMANCE (SurfaceView) renders blank/white on many emulators and some
                // devices; COMPATIBLE (TextureView) shows the preview reliably everywhere.
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            }
            rootLayout.addView(previewView)

            // Subtle centered viewfinder frame so users naturally align the barcode
            // right where center-weighted autofocus meters.
            val guideFrame = View(this).apply {
                id = View.generateViewId()
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 16f * dp
                    setStroke((2f * dp).toInt(), Color.argb(210, 255, 255, 255))
                    setColor(Color.TRANSPARENT)
                }
                layoutParams = ConstraintLayout.LayoutParams(
                    (280 * dp).toInt(),
                    (130 * dp).toInt()
                ).apply {
                    topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                    bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
                    startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                    endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                }
            }
            rootLayout.addView(guideFrame)

            hintText = TextView(this).apply {
                id = View.generateViewId()
                text = if (isGerman) "Strichcode in den Rahmen halten" else "Align barcode inside frame"
                setTextColor(Color.WHITE)
                textSize = 14f
                gravity = Gravity.CENTER
                setPadding((14 * dp).toInt(), (8 * dp).toInt(), (14 * dp).toInt(), (8 * dp).toInt())
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 20f * dp
                    setColor(Color.argb(145, 0, 0, 0))
                }
                layoutParams = ConstraintLayout.LayoutParams(
                    ConstraintLayout.LayoutParams.WRAP_CONTENT,
                    ConstraintLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topToBottom = guideFrame.id
                    startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                    endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                    topMargin = (20 * dp).toInt()
                }
            }
            rootLayout.addView(hintText)

            val bottomControls = LinearLayout(this).apply {
                id = View.generateViewId()
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(48, 48, 48, 48)
                layoutParams = ConstraintLayout.LayoutParams(
                    ConstraintLayout.LayoutParams.MATCH_PARENT,
                    ConstraintLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
                }
            }

            torchButton = Button(this).apply {
                text = torchLabel(false)
                isAllCaps = false
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.TRANSPARENT)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 32 }
            }
            bottomControls.addView(torchButton)

            closeButton = Button(this).apply {
                text = if (isGerman) "Schließen" else "Close"
                isAllCaps = false
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.TRANSPARENT)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            bottomControls.addView(closeButton)

            rootLayout.addView(bottomControls)
            // Edge to edge (enforced from targetSdk 35): keep the buttons clear of the
            // navigation bar, which sits at the side in landscape with button navigation.
            ViewCompat.setOnApplyWindowInsetsListener(bottomControls) { view, insets ->
                val bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
                view.setPadding(48 + bars.left, 48, 48 + bars.right, 48 + bars.bottom)
                insets
            }
            setContentView(rootLayout)

            // Pinch-to-zoom + Tap-to-focus on preview
            val scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val cam = camera ?: return false
                    val zoom = cam.cameraInfo.zoomState.value ?: return false
                    val target = (zoom.zoomRatio * detector.scaleFactor)
                        .coerceIn(zoom.minZoomRatio, zoom.maxZoomRatio.coerceAtMost(4.0f))
                    cam.cameraControl.setZoomRatio(target)
                    return true
                }
            })
            previewView.setOnTouchListener { _, event ->
                scaleDetector.onTouchEvent(event)
                if (!scaleDetector.isInProgress && event.action == MotionEvent.ACTION_UP) {
                    focusAt(event.x, event.y)
                }
                true
            }

            cameraExecutor = Executors.newSingleThreadExecutor()
            torchButton.setOnClickListener { toggleTorch() }
            closeButton.setOnClickListener {
                setResult(Activity.RESULT_CANCELED)
                finish()
            }

            // After a rotation the permission dialog may still be open; its answer
            // arrives in onRequestPermissionsResult of this new instance.
            if (hasCameraPermission()) startCamera()
            else if (savedInstanceState == null) requestCameraPermission()
        } catch (e: Exception) {
            Log.e(TAG, "Error in onCreate", e)
            val msg = if (isGerman) "Scanner konnte nicht gestartet werden" else "Failed to initialize scanner"
            Toast.makeText(this, "$msg: ${e.message}", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun torchLabel(on: Boolean): String = if (isGerman) {
        if (on) "Licht aus" else "Licht"
    } else {
        if (on) "Torch off" else "Torch"
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun requestCameraPermission() {
        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), CAMERA_PERMISSION_REQUEST)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == CAMERA_PERMISSION_REQUEST) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startCamera()
            } else {
                val msg = if (isGerman) "Kamerazugriff erforderlich" else "Camera permission required"
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    private fun startCamera() {
        try {
            val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
            cameraProviderFuture.addListener({
                try {
                    bindCameraUseCases(cameraProviderFuture.get())
                } catch (e: Exception) {
                    Log.e(TAG, "Camera initialization failed", e)
                    val msg = if (isGerman) "Kamera konnte nicht gestartet werden" else "Failed to start camera"
                    Toast.makeText(this, "$msg: ${e.message}", Toast.LENGTH_SHORT).show()
                    finish()
                }
            }, ContextCompat.getMainExecutor(this))
        } catch (e: Exception) {
            Log.e(TAG, "Error in startCamera()", e)
            val msg = if (isGerman) "Kamera-Setup fehlgeschlagen" else "Camera setup failed"
            Toast.makeText(this, "$msg: ${e.message}", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun bindCameraUseCases(cameraProvider: ProcessCameraProvider) {
        val formatsMask = intent.getIntExtra(EXTRA_FORMATS, Barcode.FORMAT_ALL_FORMATS)

        val preview = Preview.Builder().build().also {
            it.setSurfaceProvider(previewView.surfaceProvider)
        }

        // Prefer 1280×720 (or closest higher, then lower) for ImageAnalysis so thin
        // Code 128 bars remain crisp at comfortable 20–30 cm focus distance.
        val resolutionSelector = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(1280, 720),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()

        val barcodeAnalyzer = BarcodeAnalyzer(formatsMask) { barcode ->
            handleBarcodeDetected(barcode)
        }
        analyzer?.close()
        analyzer = barcodeAnalyzer

        val imageAnalysis = ImageAnalysis.Builder()
            .setResolutionSelector(resolutionSelector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also {
                it.setAnalyzer(cameraExecutor, barcodeAnalyzer)
            }

        // Prefer the back camera, but fall back to whatever the device/emulator exposes
        // so binding doesn't silently fail (which left a blank/white preview).
        val cameraSelector = when {
            cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) -> CameraSelector.DEFAULT_BACK_CAMERA
            cameraProvider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) -> CameraSelector.DEFAULT_FRONT_CAMERA
            else -> CameraSelector.DEFAULT_BACK_CAMERA
        }
        try {
            cameraProvider.unbindAll()
            val boundCamera = cameraProvider.bindToLifecycle(this, cameraSelector, preview, imageAnalysis)
            camera = boundCamera

            // Apply a gentle 1.5x zoom when supported so wide-angle lenses can stay at
            // their sharp 20–30 cm minimum focus distance while filling the frame.
            boundCamera.cameraInfo.zoomState.value?.let { zoom ->
                if (zoom.maxZoomRatio >= 2.0f && zoom.minZoomRatio <= 1.5f) {
                    boundCamera.cameraControl.setZoomRatio(1.5f)
                }
            }

            // Start periodic center autofocus once the preview is laid out.
            mainHandler.removeCallbacks(periodicFocusRunnable)
            mainHandler.postDelayed(periodicFocusRunnable, 600L)
        } catch (e: Exception) {
            Log.e(TAG, "Use case binding failed", e)
            val msg = if (isGerman) "Kamera-Bindung fehlgeschlagen" else "Camera bind failed"
            Toast.makeText(this, "$msg: ${e.message}", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun triggerCenterFocus() {
        val w = previewView.width
        val h = previewView.height
        if (w <= 0 || h <= 0) return
        focusAt(w / 2f, h / 2f)
    }

    private fun focusAt(x: Float, y: Float) {
        val cam = camera ?: return
        try {
            val point = previewView.meteringPointFactory.createPoint(x, y)
            val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                .setAutoCancelDuration(3, TimeUnit.SECONDS)
                .build()
            cam.cameraControl.startFocusAndMetering(action)
        } catch (e: Exception) {
            Log.d(TAG, "Focus metering skipped: ${e.message}")
        }
    }

    private fun handleBarcodeDetected(barcode: String) {
        if (isProcessing) return
        isProcessing = true
        mainHandler.removeCallbacks(periodicFocusRunnable)
        runOnUiThread {
            val resultIntent = Intent().apply { putExtra(EXTRA_BARCODE, barcode) }
            setResult(Activity.RESULT_OK, resultIntent)
            finish()
        }
    }

    private fun toggleTorch() {
        camera?.let {
            val on = it.cameraInfo.torchState.value == TorchState.ON
            torchEnabled = !on
            it.cameraControl.enableTorch(torchEnabled)
            torchButton.text = torchLabel(torchEnabled)
            // Re-trigger center AF/AE right after toggling torch so exposure settles fast.
            mainHandler.postDelayed({ triggerCenterFocus() }, 250L)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(periodicFocusRunnable)
        analyzer?.close()
        analyzer = null
        if (::cameraExecutor.isInitialized) {
            cameraExecutor.shutdown()
        }
    }

    /**
     * Analyzes CameraX frames with ML Kit and requires sliding-window majority consensus
     * (3 identical reads within the last 5 non-empty detections / 1.5 s) before emitting
     * a barcode. This eliminates single-frame misreads while staying resilient to occasional
     * motion-blurred frames.
     */
    private class BarcodeAnalyzer(
        formatsMask: Int,
        private val onBarcodeConfirmed: (String) -> Unit
    ) : ImageAnalysis.Analyzer {

        private val scanner: BarcodeScanner = if (formatsMask != Barcode.FORMAT_ALL_FORMATS) {
            val options = BarcodeScannerOptions.Builder()
                .setBarcodeFormats(formatsMask)
                .build()
            BarcodeScanning.getClient(options)
        } else {
            BarcodeScanning.getClient()
        }

        private val recentDetections = ArrayDeque<Pair<Long, String>>()
        private var confirmed = false

        companion object {
            private const val WINDOW_SIZE = 5
            private const val REQUIRED_MATCHES = 3
            private const val WINDOW_MAX_AGE_MS = 1500L
        }

        @androidx.camera.core.ExperimentalGetImage
        override fun analyze(imageProxy: ImageProxy) {
            if (confirmed) {
                imageProxy.close()
                return
            }
            val mediaImage = imageProxy.image
            if (mediaImage != null) {
                val image = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
                scanner.process(image)
                    .addOnSuccessListener { barcodes ->
                        if (confirmed) return@addOnSuccessListener
                        val now = SystemClock.elapsedRealtime()
                        for (barcode in barcodes) {
                            val value = barcode.rawValue?.takeIf { it.isNotBlank() } ?: continue
                            if (recordAndCheckConsensus(now, value)) {
                                confirmed = true
                                onBarcodeConfirmed(value)
                                return@addOnSuccessListener
                            }
                        }
                    }
                    .addOnFailureListener { Log.e(TAG, "Barcode scanning failed", it) }
                    .addOnCompleteListener { imageProxy.close() }
            } else {
                imageProxy.close()
            }
        }

        @Synchronized
        private fun recordAndCheckConsensus(nowMs: Long, value: String): Boolean {
            while (recentDetections.isNotEmpty() && nowMs - recentDetections.first().first > WINDOW_MAX_AGE_MS) {
                recentDetections.removeFirst()
            }
            recentDetections.addLast(nowMs to value)
            while (recentDetections.size > WINDOW_SIZE) {
                recentDetections.removeFirst()
            }
            var matches = 0
            for (entry in recentDetections) {
                if (entry.second == value) matches++
            }
            return matches >= REQUIRED_MATCHES
        }

        fun close() {
            try {
                scanner.close()
            } catch (_: Exception) {
            }
        }
    }
}
