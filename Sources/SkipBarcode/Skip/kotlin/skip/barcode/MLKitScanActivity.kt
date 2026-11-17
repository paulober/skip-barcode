package skip.barcode

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Full-screen CameraX + ML Kit barcode scanner activity.
 * Returns the scanned value via RESULT_OK intent extra "barcode".
 *
 * The UI is built programmatically to avoid resource-merging issues when the
 * library is consumed by a host app.
 */
class MLKitScanActivity : AppCompatActivity() {

    private lateinit var cameraExecutor: ExecutorService
    private lateinit var previewView: PreviewView
    private lateinit var torchButton: Button
    private lateinit var closeButton: Button

    private var camera: Camera? = null
    private var isProcessing = false

    companion object {
        private const val TAG = "MLKitScanActivity"
        private const val CAMERA_PERMISSION_REQUEST = 100
        const val EXTRA_BARCODE = "barcode"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val rootLayout = ConstraintLayout(this).apply {
                setBackgroundColor(android.graphics.Color.BLACK)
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
                text = "Torch"
                setTextColor(android.graphics.Color.WHITE)
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 32 }
            }
            bottomControls.addView(torchButton)

            closeButton = Button(this).apply {
                text = "Close"
                setTextColor(android.graphics.Color.WHITE)
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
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
            Toast.makeText(this, "Failed to initialize scanner: ${e.message}", Toast.LENGTH_LONG).show()
            finish()
        }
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
                Toast.makeText(this, "Camera permission required", Toast.LENGTH_SHORT).show()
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
                    Toast.makeText(this, "Failed to start camera: ${e.message}", Toast.LENGTH_SHORT).show()
                    finish()
                }
            }, ContextCompat.getMainExecutor(this))
        } catch (e: Exception) {
            Log.e(TAG, "Error in startCamera()", e)
            Toast.makeText(this, "Camera setup failed: ${e.message}", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun bindCameraUseCases(cameraProvider: ProcessCameraProvider) {
        val preview = Preview.Builder().build().also {
            it.setSurfaceProvider(previewView.surfaceProvider)
        }
        val imageAnalysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also {
                it.setAnalyzer(cameraExecutor, BarcodeAnalyzer { barcode -> handleBarcodeDetected(barcode) })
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
            camera = cameraProvider.bindToLifecycle(this, cameraSelector, preview, imageAnalysis)
        } catch (e: Exception) {
            // Surface the failure instead of leaving a blank preview.
            Log.e(TAG, "Use case binding failed", e)
            Toast.makeText(this, "Camera bind failed: ${e.message}", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun handleBarcodeDetected(barcode: String) {
        if (isProcessing) return
        isProcessing = true
        runOnUiThread {
            val resultIntent = Intent().apply { putExtra(EXTRA_BARCODE, barcode) }
            setResult(Activity.RESULT_OK, resultIntent)
            finish()
        }
    }

    private fun toggleTorch() {
        camera?.let {
            val on = it.cameraInfo.torchState.value == TorchState.ON
            it.cameraControl.enableTorch(!on)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
    }

    private class BarcodeAnalyzer(
        private val onBarcodeDetected: (String) -> Unit
    ) : ImageAnalysis.Analyzer {
        private val scanner = BarcodeScanning.getClient()

        @androidx.camera.core.ExperimentalGetImage
        override fun analyze(imageProxy: ImageProxy) {
            val mediaImage = imageProxy.image
            if (mediaImage != null) {
                val image = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
                scanner.process(image)
                    .addOnSuccessListener { barcodes ->
                        for (barcode in barcodes) {
                            barcode.rawValue?.let { value ->
                                onBarcodeDetected(value)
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
    }
}
