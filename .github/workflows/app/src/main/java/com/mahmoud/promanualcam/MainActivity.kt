package com.mahmoud.promanualcam

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.*
import android.media.Image
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    private lateinit var cameraManager: CameraManager
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null

    private lateinit var backgroundThread: HandlerThread
    private lateinit var backgroundHandler: Handler

    private lateinit var textureView: TextureView
    private lateinit var gridOverlay: GridOverlayView
    private lateinit var statusText: TextView
    private lateinit var shutterBtn: View
    private lateinit var rawToggleBtn: TextView
    private lateinit var gridToggleBtn: TextView

    // Manual Control UI
    private lateinit var tabShutter: TextView
    private lateinit var tabIso: TextView
    private lateinit var tabFocus: TextView
    private lateinit var tabWb: TextView
    private lateinit var activeSlider: SeekBar
    private lateinit var activeValueText: TextView
    private lateinit var autoBtn: TextView
    private lateinit var wbRow: LinearLayout

    // Camera2 ImageReaders for simultaneous RAW (.dng) + JPEG capture
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var cameraId: String = "0"
    private lateinit var characteristics: CameraCharacteristics
    private var previewSize: Size = Size(1920, 1080)

    // Hardware Ranges (queried live from your Redmi Note 14 LEVEL_3 sensor)
    private var isoRange: Range<Int> = Range(100, 6400)
    private var exposureRange: Range<Long> = Range(250_000L, 4_000_000_000L)
    private var minFocusDistance: Float = 10.0f
    private var rawSupported: Boolean = false

    // Current Manual State
    private var activeTab = "SHUTTER" // SHUTTER | ISO | FOCUS | WB
    private var isAutoExposure = true
    private var isAutoFocus = true
    private var manualShutterNs: Long = 16_666_666L // 1/60s
    private var manualIso: Int = 200
    private var manualFocusDist: Float = 0.0f // 0.0 = Infinity
    private var wbMode: Int = CaptureRequest.CONTROL_AWB_MODE_AUTO
    private var captureRawEnabled = true
    private var showGrid = true

    // Pending RAW pairing state
    @Volatile private var latestRawImage: Image? = null
    @Volatile private var latestCaptureResult: TotalCaptureResult? = null
    @Volatile private var pendingTimestamp: String = ""

    private val shutterStops = listOf(
        Pair("1/4000s", 250_000L),
        Pair("1/2000s", 500_000L),
        Pair("1/1000s", 1_000_000L),
        Pair("1/500s", 2_000_000L),
        Pair("1/250s", 4_000_000L),
        Pair("1/125s", 8_000_000L),
        Pair("1/60s", 16_666_666L),
        Pair("1/30s", 33_333_333L),
        Pair("1/15s", 66_666_666L),
        Pair("1/8s", 125_000_000L),
        Pair("1/4s", 250_000_000L),
        Pair("1/2s", 500_000_000L),
        Pair("1s", 1_000_000_000L),
        Pair("2s", 2_000_000_000L),
        Pair("4s", 4_000_000_000L)
    )

    private val isoStops = listOf(100, 160, 200, 320, 400, 640, 800, 1250, 1600, 3200, 6400)

    private val wbPresets = listOf(
        Pair("AWB", CaptureRequest.CONTROL_AWB_MODE_AUTO),
        Pair("DAY", CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT),
        Pair("CLD", CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT),
        Pair("SHD", CaptureRequest.CONTROL_AWB_MODE_SHADE),
        Pair("INC", CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT),
        Pair("FLU", CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT),
        Pair("TWI", CaptureRequest.CONTROL_AWB_MODE_TWILIGHT)
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (textureView.isAvailable) openCamera()
        } else {
            Toast.makeText(this, "Camera permission is required.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        setContentView(buildProCameraUI())
        selectControlTab("SHUTTER")
    }

    override fun onResume() {
        super.onResume()
        startBackgroundThread()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            if (textureView.isAvailable) {
                openCamera()
            } else {
                textureView.surfaceTextureListener = surfaceTextureListener
            }
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onPause() {
        closeCamera()
        stopBackgroundThread()
        super.onPause()
    }

    private fun startBackgroundThread() {
        backgroundThread = HandlerThread("CameraBackground").also { it.start() }
        backgroundHandler = Handler(backgroundThread.looper)
    }

    private fun stopBackgroundThread() {
        backgroundThread.quitSafely()
        try {
            backgroundThread.join()
        } catch (_: InterruptedException) {
        }
    }

    private val surfaceTextureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            openCamera()
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            configureTransform(width, height)
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
    }

    private fun openCamera() {
        try {
            // Find primary rear camera (ID 0 on Redmi Note 14)
            cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: cameraManager.cameraIdList[0]

            characteristics = cameraManager.getCameraCharacteristics(cameraId)
            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!

            // Query hardware sensor limits
            characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let {
                isoRange = it
            }
            characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let {
                exposureRange = it
            }
            minFocusDistance = characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 10.0f

            val capabilities = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
            rawSupported = capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)

            // Pick highest 4:3 JPEG resolution for full sensor framing
            val jpegSizes = map.getOutputSizes(ImageFormat.JPEG)
            val bestJpeg = jpegSizes
                .filter { it.width * 3 == it.height * 4 }
                .maxByOrNull { it.width * it.height }
                ?: jpegSizes.maxByOrNull { it.width * it.height }!!

            jpegReader = ImageReader.newInstance(bestJpeg.width, bestJpeg.height, ImageFormat.JPEG, 2).apply {
                setOnImageAvailableListener({ reader ->
                    val image = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                    backgroundHandler.post { saveJpegImage(image) }
                }, backgroundHandler)
            }

            // Configure RAW_SENSOR reader if supported (true on your LEVEL_3 phone)
            if (rawSupported) {
                val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR)
                val bestRaw = rawSizes?.maxByOrNull { it.width * it.height }
                if (bestRaw != null) {
                    rawReader = ImageReader.newInstance(bestRaw.width, bestRaw.height, ImageFormat.RAW_SENSOR, 2).apply {
                        setOnImageAvailableListener({ reader ->
                            val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                            latestRawImage?.close()
                            latestRawImage = img
                            tryWriteDngIfReady()
                        }, backgroundHandler)
                    }
                }
            }

            // Pick clean 4:3 preview size matching viewfinder aspect
            val previewChoices = map.getOutputSizes(SurfaceTexture::class.java)
            previewSize = previewChoices
                .filter { it.width <= 1920 && it.width * 3 == it.height * 4 }
                .maxByOrNull { it.width * it.height }
                ?: previewChoices.first { it.width <= 1920 }

            configureTransform(textureView.width, textureView.height)

            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
            ) {
                cameraManager.openCamera(cameraId, stateCallback, backgroundHandler)
            }
        } catch (e: Exception) {
            runOnUiThread {
                statusText.text = "Camera Error: ${e.message}"
            }
        }
    }

    private val stateCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            cameraDevice = camera
            createCameraPreviewSession()
        }

        override fun onDisconnected(camera: CameraDevice) {
            camera.close()
            cameraDevice = null
        }

        override fun onError(camera: CameraDevice, error: Int) {
            camera.close()
            cameraDevice = null
        }
    }

    private fun createCameraPreviewSession() {
        val device = cameraDevice ?: return
        val texture = textureView.surfaceTexture ?: return
        texture.setDefaultBufferSize(previewSize.width, previewSize.height)
        val previewSurface = Surface(texture)

        val targets = mutableListOf<Surface>(previewSurface, jpegReader!!.surface)
        rawReader?.surface?.let { targets.add(it) }

        previewRequestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(previewSurface)
        }

        device.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (cameraDevice == null) return
                captureSession = session
                applyManualSettingsToRequest(previewRequestBuilder!!)
                updatePreview()
                runOnUiThread { updateHudReadout() }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                runOnUiThread { statusText.text = "Session config failed" }
            }
        }, backgroundHandler)
    }

    private fun applyManualSettingsToRequest(builder: CaptureRequest.Builder) {
        // 1. Exposure (Auto vs Manual Shutter + ISO)
        if (isAutoExposure) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            val clampedIso = manualIso.coerceIn(isoRange.lower, isoRange.upper)
            val clampedExp = manualShutterNs.coerceIn(exposureRange.lower, exposureRange.upper)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, clampedIso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampedExp)
        }

        // 2. Focus (Auto vs Manual Focal Distance)
        if (isAutoFocus) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            val clampedFocus = manualFocusDist.coerceIn(0.0f, minFocusDistance)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, clampedFocus)
        }

        // 3. White Balance
        builder.set(CaptureRequest.CONTROL_AWB_MODE, wbMode)
    }

    private fun updatePreview() {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        try {
            applyManualSettingsToRequest(builder)
            session.setRepeatingRequest(builder.build(), null, backgroundHandler)
        } catch (_: Exception) {
        }
    }

    private fun takePhoto() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return

        pendingTimestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        latestRawImage?.close()
        latestRawImage = null
        latestCaptureResult = null

        val captureBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(jpegReader!!.surface)
            if (captureRawEnabled && rawSupported && rawReader != null) {
                addTarget(rawReader!!.surface)
            }
            set(CaptureRequest.JPEG_QUALITY, 98.toByte())
            set(CaptureRequest.JPEG_ORIENTATION, getJpegOrientation())
        }

        applyManualSettingsToRequest(captureBuilder)

        runOnUiThread {
            shutterBtn.alpha = 0.4f
            statusText.text = if (captureRawEnabled && rawSupported) "Capturing DNG + JPEG..." else "Capturing JPEG..."
        }

        session.capture(captureBuilder.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult
            ) {
                latestCaptureResult = result
                tryWriteDngIfReady()
                runOnUiThread {
                    shutterBtn.alpha = 1.0f
                    updateHudReadout()
                }
            }
        }, backgroundHandler)
    }

    private fun saveJpegImage(image: Image) {
        try {
            val buffer = image.planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)

            val filename = "PRO_${pendingTimestamp}.jpg"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/ProManualCam")
            }

            contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)?.let { uri ->
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                }
            }
        } finally {
            image.close()
        }
    }

    @Synchronized
    private fun tryWriteDngIfReady() {
        val rawImg = latestRawImage ?: return
        val result = latestCaptureResult ?: return

        try {
            val dngCreator = DngCreator(characteristics, result)
            dngCreator.setOrientation(getExifOrientation())

            val filename = "PRO_${pendingTimestamp}.dng"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/ProManualCam")
            }

            contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)?.let { uri ->
                contentResolver.openOutputStream(uri)?.use { out ->
                    dngCreator.writeImage(out, rawImg)
                }
            }
            dngCreator.close()
            runOnUiThread {
                Toast.makeText(this, "Saved DNG + JPEG to DCIM/ProManualCam", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            runOnUiThread {
                Toast.makeText(this, "DNG Error: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        } finally {
            rawImg.close()
            latestRawImage = null
            latestCaptureResult = null
        }
    }

    private fun getJpegOrientation(): Int {
        val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        return sensorOrientation
    }

    private fun getExifOrientation(): Int {
        return when (getJpegOrientation()) {
            90 -> androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90
            180 -> androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180
            270 -> androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270
            else -> androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL
        }
    }

    private fun configureTransform(viewWidth: Int, viewHeight: Int) {
        if (viewWidth == 0 || viewHeight == 0) return
        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        val bufferRect = RectF(0f, 0f, previewSize.height.toFloat(), previewSize.width.toFloat())
        val centerX = viewRect.centerX()
        val centerY = viewRect.centerY()

        bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
        matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
        val scale = max(
            viewHeight.toFloat() / previewSize.width,
            viewWidth.toFloat() / previewSize.height
        )
        matrix.postScale(scale, scale, centerX, centerY)
        textureView.setTransform(matrix)
    }

    private fun closeCamera() {
        captureSession?.close()
        captureSession = null
        cameraDevice?.close()
        cameraDevice = null
        jpegReader?.close()
        jpegReader = null
        rawReader?.close()
        rawReader = null
    }

    /**
     * =========================================================================
     * PRO CAMERA DARK UI (Built programmatically so zero XML layouts are needed)
     * =========================================================================
     */
    private fun buildProCameraUI(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D0C0B"))
        }

        // 1. TOP HUD BAR
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(36, 48, 36, 24)
            setBackgroundColor(Color.parseColor("#141312"))
        }

        statusText = TextView(this).apply {
            text = "LEVEL_3 · AUTO"
            setTextColor(Color.parseColor("#E09F5A"))
            textSize = 12f
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        rawToggleBtn = makePillButton("RAW+JPG", true) {
            captureRawEnabled = !captureRawEnabled
            updatePillStyle(rawToggleBtn, captureRawEnabled)
            rawToggleBtn.text = if (captureRawEnabled) "RAW+JPG" else "JPG ONLY"
        }

        gridToggleBtn = makePillButton("GRID", true) {
            showGrid = !showGrid
            gridOverlay.visibility = if (showGrid) View.VISIBLE else View.GONE
            updatePillStyle(gridToggleBtn, showGrid)
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.leftMargin = 16
        }

        val gridParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = 16 }
        gridToggleBtn.layoutParams = gridParams

        topBar.addView(statusText)
        topBar.addView(rawToggleBtn)
        topBar.addView(gridToggleBtn)
        root.addView(topBar)

        // 2. VIEWFINDER (4:3 Sensor Frame)
        val viewfinderFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setBackgroundColor(Color.BLACK)
        }

        textureView = TextureView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        gridOverlay = GridOverlayView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        viewfinderFrame.addView(textureView)
        viewfinderFrame.addView(gridOverlay)
        root.addView(viewfinderFrame)

        // 3. BOTTOM MANUAL DIAL DECK
        val controlDeck = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 24, 36, 48)
            setBackgroundColor(Color.parseColor("#141312"))
        }

        // Value + Auto Toggle Row
        val sliderHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 12)
        }

        activeValueText = TextView(this).apply {
            text = "AUTO"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        autoBtn = makePillButton("AUTO", true) {
            toggleAutoForActiveTab()
        }

        sliderHeader.addView(activeValueText)
        sliderHeader.addView(autoBtn)
        controlDeck.addView(sliderHeader)

        // Interactive Slider
        activeSlider = SeekBar(this).apply {
            max = shutterStops.size - 1
            progress = 6
            setPadding(0, 16, 0, 24)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    handleSliderChange(progress)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        controlDeck.addView(activeSlider)

        // White Balance Preset Strip (shown when WB tab is active)
        wbRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(0, 8, 0, 24)
        }
        wbPresets.forEach { (label, mode) ->
            val btn = TextView(this).apply {
                text = label
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.WHITE)
                setPadding(18, 12, 18, 12)
                setOnClickListener {
                    wbMode = mode
                    activeValueText.text = "WB: $label"
                    updatePreview()
                    updateHudReadout()
                }
            }
            wbRow.addView(btn)
        }
        controlDeck.addView(wbRow)

        // 4 Manual Parameter Tabs (S | ISO | MF | WB)
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 28)
        }

        tabShutter = makeTabButton("S") { selectControlTab("SHUTTER") }
        tabIso = makeTabButton("ISO") { selectControlTab("ISO") }
        tabFocus = makeTabButton("MF") { selectControlTab("FOCUS") }
        tabWb = makeTabButton("WB") { selectControlTab("WB") }

        tabRow.addView(tabShutter)
        tabRow.addView(tabIso)
        tabRow.addView(tabFocus)
        tabRow.addView(tabWb)
        controlDeck.addView(tabRow)

        // Shutter Release Button
        val shutterContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val outerRing = View(this).apply {
            val size = 188
            layoutParams = FrameLayout.LayoutParams(size, size, Gravity.CENTER)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setStroke(6, Color.WHITE)
                setColor(Color.TRANSPARENT)
            }
        }

        shutterBtn = View(this).apply {
            val size = 152
            layoutParams = FrameLayout.LayoutParams(size, size, Gravity.CENTER)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#F5F3EF"))
            }
            setOnClickListener { takePhoto() }
        }

        shutterContainer.addView(outerRing)
        shutterContainer.addView(shutterBtn)
        controlDeck.addView(shutterContainer)

        root.addView(controlDeck)
        return root
    }

    private fun selectControlTab(tab: String) {
        activeTab = tab
        listOf(
            Pair("SHUTTER", tabShutter),
            Pair("ISO", tabIso),
            Pair("FOCUS", tabFocus),
            Pair("WB", tabWb)
        ).forEach { (key, view) ->
            val selected = key == tab
            view.setTextColor(if (selected) Color.parseColor("#E09F5A") else Color.parseColor("#9E9990"))
        }

        when (tab) {
            "SHUTTER" -> {
                wbRow.visibility = View.GONE
                activeSlider.visibility = View.VISIBLE
                autoBtn.visibility = View.VISIBLE
                activeSlider.max = shutterStops.size - 1
                val idx = shutterStops.indexOfFirst { it.second == manualShutterNs }.let { if (it >= 0) it else 6 }
                activeSlider.progress = idx
                updatePillStyle(autoBtn, isAutoExposure)
                activeValueText.text = if (isAutoExposure) "SHUTTER: AUTO" else "SHUTTER: ${shutterStops[idx].first}"
            }
            "ISO" -> {
                wbRow.visibility = View.GONE
                activeSlider.visibility = View.VISIBLE
                autoBtn.visibility = View.VISIBLE
                activeSlider.max = isoStops.size - 1
                val idx = isoStops.indexOf(manualIso).let { if (it >= 0) it else 2 }
                activeSlider.progress = idx
                updatePillStyle(autoBtn, isAutoExposure)
                activeValueText.text = if (isAutoExposure) "ISO: AUTO" else "ISO: ${isoStops[idx]}"
            }
            "FOCUS" -> {
                wbRow.visibility = View.GONE
                activeSlider.visibility = View.VISIBLE
                autoBtn.visibility = View.VISIBLE
                activeSlider.max = 100
                activeSlider.progress = ((manualFocusDist / max(0.1f, minFocusDistance)) * 100).toInt().coerceIn(0, 100)
                updatePillStyle(autoBtn, isAutoFocus)
                activeValueText.text = if (isAutoFocus) "FOCUS: AUTO (AF)" else "FOCUS: MANUAL (${activeSlider.progress}%)"
            }
            "WB" -> {
                activeSlider.visibility = View.GONE
                autoBtn.visibility = View.GONE
                wbRow.visibility = View.VISIBLE
                val currentLabel = wbPresets.firstOrNull { it.second == wbMode }?.first ?: "AWB"
                activeValueText.text = "WHITE BALANCE: $currentLabel"
            }
        }
    }

    private fun handleSliderChange(progress: Int) {
        when (activeTab) {
            "SHUTTER" -> {
                isAutoExposure = false
                manualShutterNs = shutterStops[progress].second
                activeValueText.text = "SHUTTER: ${shutterStops[progress].first}"
                updatePillStyle(autoBtn, false)
            }
            "ISO" -> {
                isAutoExposure = false
                manualIso = isoStops[progress]
                activeValueText.text = "ISO: $manualIso"
                updatePillStyle(autoBtn, false)
            }
            "FOCUS" -> {
                isAutoFocus = false
                manualFocusDist = (progress / 100f) * minFocusDistance
                val label = if (progress == 0) "INFINITY" else "$progress%"
                activeValueText.text = "FOCUS: $label"
                updatePillStyle(autoBtn, false)
            }
        }
        updatePreview()
        updateHudReadout()
    }

    private fun toggleAutoForActiveTab() {
        when (activeTab) {
            "SHUTTER", "ISO" -> {
                isAutoExposure = !isAutoExposure
                updatePillStyle(autoBtn, isAutoExposure)
                selectControlTab(activeTab)
            }
            "FOCUS" -> {
                isAutoFocus = !isAutoFocus
                updatePillStyle(autoBtn, isAutoFocus)
                selectControlTab("FOCUS")
            }
        }
        updatePreview()
        updateHudReadout()
    }

    private fun updateHudReadout() {
        val expStr = if (isAutoExposure) {
            "AE-AUTO"
        } else {
            val sLabel = shutterStops.firstOrNull { it.second == manualShutterNs }?.first ?: "M"
            "$sLabel · ISO $manualIso"
        }
        val focusStr = if (isAutoFocus) "AF" else "MF"
        statusText.text = "$expStr · $focusStr"
    }

    private fun makePillButton(label: String, active: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setPadding(24, 10, 24, 10)
            updatePillStyle(this, active)
            setOnClickListener { onClick() }
        }
    }

    private fun updatePillStyle(view: TextView, active: Boolean) {
        view.setTextColor(if (active) Color.BLACK else Color.parseColor("#CFCBC4"))
        view.background = GradientDrawable().apply {
            cornerRadius = 999f
            setColor(if (active) Color.parseColor("#E09F5A") else Color.parseColor("#262422"))
        }
    }

    private fun makeTabButton(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 13f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(0, 14, 0, 14)
            setOnClickListener { onClick() }
        }
    }

    private class GridOverlayView(context: Context) : View(context) {
        private val paint = Paint().apply {
            color = Color.argb(85, 255, 255, 255)
            strokeWidth = 2f
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            canvas.drawLine(w / 3f, 0f, w / 3f, h, paint)
            canvas.drawLine(2f * w / 3f, 0f, 2f * w / 3f, h, paint)
            canvas.drawLine(0f, h / 3f, w, h / 3f, paint)
            canvas.drawLine(0f, 2f * h / 3f, w, 2f * h / 3f, paint)
        }
    }
}

