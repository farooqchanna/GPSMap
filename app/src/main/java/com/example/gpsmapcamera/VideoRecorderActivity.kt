package com.example.gpsmapcamera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File
import java.util.Date
import java.util.Locale
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class VideoRecorderActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_VIDEO_PATH = "extra_video_path"
        const val EXTRA_CAPTURE_TIME_MS = "extra_capture_time_ms"

        const val EXTRA_STAMP_STYLE = "extra_stamp_style"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_ADDRESS = "extra_address"
        const val EXTRA_COORDS = "extra_coords"
        const val EXTRA_DATE_TEXT = "extra_date_text"
        const val EXTRA_MAP_ATTRIBUTION = "extra_map_attribution"
        const val EXTRA_FONT_SIZE = "extra_font_size"
        const val EXTRA_FONT_COLOR = "extra_font_color"
        const val EXTRA_MAP_SIZE_DP = "extra_map_size_dp"
        const val EXTRA_SHOW_ADDRESS = "extra_show_address"
        const val EXTRA_SHOW_COORDS = "extra_show_coords"
        const val EXTRA_SHOW_DATETIME = "extra_show_datetime"
        const val EXTRA_USE_CURRENT_TIME = "extra_use_current_time"

        /** In-memory cache for the small map snapshot so we never exceed Binder transaction limits. */
        @Volatile
        var sharedMapSnapshot: Bitmap? = null
    }

    private lateinit var textureView: TextureView
    private lateinit var shutterButton: ImageButton
    private lateinit var flashButton: ImageButton
    private lateinit var flipButton: ImageButton
    private lateinit var timerText: TextView
    private lateinit var recordDot: View
    private lateinit var hintText: TextView
    private lateinit var stampView1: View
    private lateinit var stampView2: View
    private lateinit var stampView3: View

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val cameraLock = Semaphore(1)

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var mediaRecorder: MediaRecorder? = null

    private var cameraId: String? = null
    private var lensFacing = CameraCharacteristics.LENS_FACING_BACK
    private var sensorOrientation = 90
    private var hasFlash = false
    private var flashOn = false
    private var previewSize: Size? = null
    private var videoSize: Size? = null

    private var isRecording = false
    private var recordingStartMs = 0L
    private var outputFile: File? = null
    private var useCurrentTime = true

    private val timerRunnable = object : Runnable {
        override fun run() {
            if (isRecording) {
                val elapsedSec = ((System.currentTimeMillis() - recordingStartMs) / 1000L).coerceAtLeast(0L)
                val mins = elapsedSec / 60L
                val secs = elapsedSec % 60L
                timerText.text = String.format(Locale.US, "%02d:%02d", mins, secs)
                recordDot.visibility = if ((elapsedSec % 2L) == 0L) View.VISIBLE else View.INVISIBLE
                if (useCurrentTime) {
                    updateLiveStampTime()
                }
                mainHandler.postDelayed(this, 500L)
            }
        }
    }

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            openCamera(width, height)
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            configureTransform(width, height)
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_video_recorder)

        textureView = findViewById(R.id.recorderTextureView)
        shutterButton = findViewById(R.id.recorderShutterButton)
        flashButton = findViewById(R.id.recorderFlashButton)
        flipButton = findViewById(R.id.recorderFlipButton)
        timerText = findViewById(R.id.recorderTimerText)
        recordDot = findViewById(R.id.recorderDot)
        hintText = findViewById(R.id.recorderHintText)
        stampView1 = findViewById(R.id.recorderStamp1)
        stampView2 = findViewById(R.id.recorderStamp2)
        stampView3 = findViewById(R.id.recorderStamp3)

        useCurrentTime = intent.getBooleanExtra(EXTRA_USE_CURRENT_TIME, true)
        bindStampOverlay()

        findViewById<View>(R.id.recorderCloseButton).setOnClickListener {
            if (isRecording) stopRecording(discard = true)
            setResult(RESULT_CANCELED)
            finish()
        }

        shutterButton.setOnClickListener {
            if (isRecording) {
                stopRecording(discard = false)
            } else {
                startRecording()
            }
        }

        flashButton.setOnClickListener {
            if (!hasFlash) {
                Toast.makeText(this, "Flash not available on this camera.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            flashOn = !flashOn
            flashButton.setImageResource(if (flashOn) R.drawable.ic_action_flash_on else R.drawable.ic_action_flash_off)
            applyFlashToSession()
        }

        flipButton.setOnClickListener {
            if (isRecording) return@setOnClickListener
            lensFacing = if (lensFacing == CameraCharacteristics.LENS_FACING_BACK) {
                CameraCharacteristics.LENS_FACING_FRONT
            } else {
                CameraCharacteristics.LENS_FACING_BACK
            }
            flashOn = false
            flashButton.setImageResource(R.drawable.ic_action_flash_off)
            closeCamera()
            if (textureView.isAvailable) {
                openCamera(textureView.width, textureView.height)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        startBackgroundThread()
        textureView.surfaceTextureListener = surfaceListener
        if (textureView.isAvailable) {
            openCamera(textureView.width, textureView.height)
        }
    }

    override fun onPause() {
        if (isRecording) {
            stopRecording(discard = true)
        }
        closeCamera()
        stopBackgroundThread()
        super.onPause()
    }

    private fun bindStampOverlay() {
        val style = intent.getIntExtra(EXTRA_STAMP_STYLE, StampConfig.STAMP_STYLE_DUAL_BOX)
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val address = intent.getStringExtra(EXTRA_ADDRESS).orEmpty()
        val coords = intent.getStringExtra(EXTRA_COORDS).orEmpty()
        val dateText = if (useCurrentTime) StampRenderer.formatDate(Date()) else intent.getStringExtra(EXTRA_DATE_TEXT).orEmpty()
        val attribution = intent.getStringExtra(EXTRA_MAP_ATTRIBUTION).orEmpty()
        val fontSize = intent.getFloatExtra(EXTRA_FONT_SIZE, 14f)
        val fontColor = intent.getIntExtra(EXTRA_FONT_COLOR, Color.WHITE)
        val mapSizeDp = intent.getFloatExtra(EXTRA_MAP_SIZE_DP, 94f)
        val showAddr = intent.getBooleanExtra(EXTRA_SHOW_ADDRESS, true)
        val showCoords = intent.getBooleanExtra(EXTRA_SHOW_COORDS, true)
        val showDate = intent.getBooleanExtra(EXTRA_SHOW_DATETIME, true)
        val mapBmp = sharedMapSnapshot ?: StampRenderer.generateFallbackMapBitmap()

        stampView1.visibility = if (style == StampConfig.STAMP_STYLE_DUAL_BOX) View.VISIBLE else View.GONE
        stampView2.visibility = if (style == StampConfig.STAMP_STYLE_BOTTOM_BAND) View.VISIBLE else View.GONE
        stampView3.visibility = if (style == StampConfig.STAMP_STYLE_CLASSIC_CARD) View.VISIBLE else View.GONE

        val bodySize = fontSize * 0.64f
        stampView1.findViewById<TextView>(R.id.stampTitle)?.apply {
            text = title
            setTextColor(fontColor)
            textSize = fontSize
        }
        stampView1.findViewById<TextView>(R.id.stampAddress)?.apply {
            text = address
            setTextColor(fontColor)
            textSize = bodySize
            visibility = if (showAddr && address.isNotBlank()) View.VISIBLE else View.GONE
        }
        stampView1.findViewById<TextView>(R.id.stampCoordinates)?.apply {
            text = coords
            setTextColor(fontColor)
            textSize = bodySize
            visibility = if (showCoords && coords.isNotBlank()) View.VISIBLE else View.GONE
        }
        stampView1.findViewById<TextView>(R.id.stampDateTime)?.apply {
            text = dateText
            setTextColor(fontColor)
            textSize = bodySize
            visibility = if (showDate && dateText.isNotBlank()) View.VISIBLE else View.GONE
        }
        stampView1.findViewById<TextView>(R.id.stampNote)?.apply {
            text = "Note : Captured by GPS Map Camera"
            setTextColor(fontColor)
            textSize = bodySize
        }
        stampView1.findViewById<ImageView>(R.id.stampMapImage)?.setImageBitmap(mapBmp)
        stampView1.findViewById<TextView>(R.id.stampMapCredit)?.text = attribution
        stampView1.findViewById<View>(R.id.stampMapCard)?.let { card ->
            val px = (mapSizeDp * resources.displayMetrics.density).toInt()
            card.layoutParams = card.layoutParams.apply {
                width = px
                height = px
            }
        }

        stampView2.findViewById<TextView>(R.id.stampTitle2)?.text = title
        stampView2.findViewById<TextView>(R.id.stampAddress2)?.apply {
            text = address
            visibility = if (showAddr && address.isNotBlank()) View.VISIBLE else View.GONE
        }
        stampView2.findViewById<TextView>(R.id.stampLatLng2)?.apply {
            text = coords
            visibility = if (showCoords && coords.isNotBlank()) View.VISIBLE else View.GONE
        }
        stampView2.findViewById<TextView>(R.id.stampTime2)?.apply {
            text = dateText
            visibility = if (showDate && dateText.isNotBlank()) View.VISIBLE else View.GONE
        }
        stampView2.findViewById<ImageView>(R.id.stampMap2)?.setImageBitmap(mapBmp)
        stampView2.findViewById<TextView>(R.id.stampMapCredit2)?.text = attribution

        stampView3.findViewById<TextView>(R.id.stampTitle3)?.apply {
            text = title
            setTextColor(fontColor)
        }
        stampView3.findViewById<TextView>(R.id.stampAddress3)?.apply {
            text = address
            setTextColor(fontColor)
            visibility = if (showAddr && address.isNotBlank()) View.VISIBLE else View.GONE
        }
        stampView3.findViewById<TextView>(R.id.stampCoordinates3)?.apply {
            text = coords
            setTextColor(fontColor)
            visibility = if (showCoords && coords.isNotBlank()) View.VISIBLE else View.GONE
        }
        stampView3.findViewById<TextView>(R.id.stampDateTime3)?.apply {
            text = dateText
            setTextColor(fontColor)
            visibility = if (showDate && dateText.isNotBlank()) View.VISIBLE else View.GONE
        }
        stampView3.findViewById<ImageView>(R.id.stampMapImage3)?.setImageBitmap(mapBmp)
        stampView3.findViewById<TextView>(R.id.stampMapCredit3)?.text = attribution
    }

    private fun updateLiveStampTime() {
        val nowStr = StampRenderer.formatDate(Date())
        stampView1.findViewById<TextView>(R.id.stampDateTime)?.text = nowStr
        stampView2.findViewById<TextView>(R.id.stampTime2)?.text = nowStr
        stampView3.findViewById<TextView>(R.id.stampDateTime3)?.text = nowStr
    }

    private fun startBackgroundThread() {
        backgroundThread = HandlerThread("Camera2VideoThread").also { it.start() }
        backgroundHandler = Handler(backgroundThread!!.looper)
    }

    private fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        runCatching { backgroundThread?.join(500) }
        backgroundThread = null
        backgroundHandler = null
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(viewWidth: Int, viewHeight: Int) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Camera permission is required.", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            if (!cameraLock.tryAcquire(2500, TimeUnit.MILLISECONDS)) {
                Toast.makeText(this, "Camera is busy, please try again.", Toast.LENGTH_SHORT).show()
                return
            }
            val selectedId = selectCameraId(manager, lensFacing) ?: run {
                cameraLock.release()
                Toast.makeText(this, "No camera available on this device.", Toast.LENGTH_LONG).show()
                finish()
                return
            }
            cameraId = selectedId
            val chars = manager.getCameraCharacteristics(selectedId)
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            flashButton.alpha = if (hasFlash) 1f else 0.35f

            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map == null) {
                cameraLock.release()
                Toast.makeText(this, "Camera stream configuration unavailable.", Toast.LENGTH_LONG).show()
                finish()
                return
            }

            val recorderSizes = map.getOutputSizes(MediaRecorder::class.java)
            videoSize = chooseVideoSize(recorderSizes)
            val previewSizes = map.getOutputSizes(SurfaceTexture::class.java)
            previewSize = chooseOptimalSize(previewSizes, videoSize!!)

            configureTransform(viewWidth, viewHeight)

            manager.openCamera(selectedId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    cameraLock.release()
                    startPreview()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    cameraLock.release()
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    cameraLock.release()
                    camera.close()
                    cameraDevice = null
                    runOnUiThread {
                        Toast.makeText(this@VideoRecorderActivity, "Camera error ($error).", Toast.LENGTH_LONG).show()
                        finish()
                    }
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            runCatching { cameraLock.release() }
            Toast.makeText(this, "Unable to open camera: ${e.message}", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun selectCameraId(manager: CameraManager, preferredFacing: Int): String? {
        for (id in manager.cameraIdList) {
            val facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
            if (facing == preferredFacing) return id
        }
        return manager.cameraIdList.firstOrNull()
    }

    private fun chooseVideoSize(choices: Array<Size>): Size {
        val capped = choices.filter { it.width <= 1920 && it.height <= 1080 }
        val pool = capped.ifEmpty { choices.toList() }
        val hd16x9 = pool.filter { it.width * 9 == it.height * 16 }.maxByOrNull { it.width * it.height }
        return hd16x9 ?: pool.maxByOrNull { it.width * it.height } ?: choices[0]
    }

    private fun chooseOptimalSize(choices: Array<Size>, targetAspect: Size): Size {
        val targetRatio = targetAspect.width.toDouble() / targetAspect.height.toDouble()
        val capped = choices.filter { it.width <= 1920 && it.height <= 1080 }
        val pool = capped.ifEmpty { choices.toList() }
        return pool.minByOrNull {
            val ratio = it.width.toDouble() / it.height.toDouble()
            abs(ratio - targetRatio) * 1000.0 - (it.width * it.height) / 1000000.0
        } ?: choices[0]
    }

    private fun configureTransform(viewWidth: Int, viewHeight: Int) {
        val pSize = previewSize ?: return
        if (viewWidth == 0 || viewHeight == 0) return
        val rotation = getDisplayRotation()
        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        val bufferRect = RectF(0f, 0f, pSize.height.toFloat(), pSize.width.toFloat())
        val centerX = viewRect.centerX()
        val centerY = viewRect.centerY()
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = maxOf(
                viewHeight.toFloat() / pSize.height.toFloat(),
                viewWidth.toFloat() / pSize.width.toFloat()
            )
            matrix.postScale(scale, scale, centerX, centerY)
            matrix.postRotate((90 * (rotation - 2)).toFloat(), centerX, centerY)
        } else {
            val uprightW = pSize.height.toFloat()
            val uprightH = pSize.width.toFloat()
            val scale = maxOf(viewWidth / uprightW, viewHeight / uprightH)
            val sx = (uprightW * scale) / viewWidth
            val sy = (uprightH * scale) / viewHeight
            matrix.setScale(sx, sy, centerX, centerY)
            if (rotation == Surface.ROTATION_180) {
                matrix.postRotate(180f, centerX, centerY)
            }
        }
        textureView.setTransform(matrix)
    }

    private fun getDisplayRotation(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }
    }

    @Suppress("DEPRECATION")
    private fun startPreview() {
        val device = cameraDevice ?: return
        val pSize = previewSize ?: return
        val st = textureView.surfaceTexture ?: return
        try {
            closePreviewSession()
            st.setDefaultBufferSize(pSize.width, pSize.height)
            val previewSurface = Surface(st)
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                if (flashOn && hasFlash) {
                    set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                }
            }
            previewBuilder = builder
            device.createCaptureSession(listOf(previewSurface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (cameraDevice == null) return
                    captureSession = session
                    runCatching {
                        session.setRepeatingRequest(builder.build(), null, backgroundHandler)
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    runOnUiThread {
                        Toast.makeText(this@VideoRecorderActivity, "Failed to start camera preview.", Toast.LENGTH_SHORT).show()
                    }
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            Toast.makeText(this, "Preview error: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyFlashToSession() {
        val builder = previewBuilder ?: return
        val session = captureSession ?: return
        builder.set(
            CaptureRequest.FLASH_MODE,
            if (flashOn && hasFlash) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
        )
        runCatching {
            session.setRepeatingRequest(builder.build(), null, backgroundHandler)
        }
    }

    @Suppress("DEPRECATION")
    private fun startRecording() {
        val device = cameraDevice ?: return
        val pSize = previewSize ?: return
        val vSize = videoSize ?: return
        val st = textureView.surfaceTexture ?: return

        try {
            closePreviewSession()
            val recorder = setupMediaRecorder(vSize)
            mediaRecorder = recorder

            st.setDefaultBufferSize(pSize.width, pSize.height)
            val previewSurface = Surface(st)
            val recorderSurface = recorder.surface

            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(previewSurface)
                addTarget(recorderSurface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                if (flashOn && hasFlash) {
                    set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                }
            }
            previewBuilder = builder

            device.createCaptureSession(
                listOf(previewSurface, recorderSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        runCatching {
                            session.setRepeatingRequest(builder.build(), null, backgroundHandler)
                        }
                        runOnUiThread {
                            try {
                                recorder.start()
                                isRecording = true
                                recordingStartMs = System.currentTimeMillis()
                                flipButton.isEnabled = false
                                flipButton.alpha = 0.4f
                                shutterButton.setBackgroundResource(R.drawable.bg_record_stop)
                                shutterButton.setImageDrawable(null)
                                hintText.text = "Recording… Tap to stop & stamp"
                                recordDot.visibility = View.VISIBLE
                                mainHandler.post(timerRunnable)
                            } catch (e: Exception) {
                                Toast.makeText(
                                    this@VideoRecorderActivity,
                                    "Could not start recording: ${e.message}",
                                    Toast.LENGTH_LONG
                                ).show()
                                resetRecorderState()
                                startPreview()
                            }
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        runOnUiThread {
                            Toast.makeText(
                                this@VideoRecorderActivity,
                                "Camera recording session failed.",
                                Toast.LENGTH_SHORT
                            ).show()
                            resetRecorderState()
                            startPreview()
                        }
                    }
                },
                backgroundHandler
            )
        } catch (e: Exception) {
            Toast.makeText(this, "Recorder setup failed: ${e.message}", Toast.LENGTH_LONG).show()
            resetRecorderState()
            startPreview()
        }
    }

    private fun setupMediaRecorder(vSize: Size): MediaRecorder {
        val file = File(cacheDir, "raw_rec_${System.currentTimeMillis()}.mp4")
        outputFile = file

        val hasAudio = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        return recorder.apply {
            if (hasAudio) setAudioSource(MediaRecorder.AudioSource.MIC)
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setOutputFile(file.absolutePath)
            val bitrate = (vSize.width.toLong() * vSize.height.toLong() * 4.5f).toInt().coerceIn(2_000_000, 10_000_000)
            setVideoEncodingBitRate(bitrate)
            setVideoFrameRate(30)
            setVideoSize(vSize.width, vSize.height)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (hasAudio) {
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioEncodingBitRate(128_000)
                setAudioSamplingRate(44100)
            }
            val deviceDeg = when (getDisplayRotation()) {
                Surface.ROTATION_0 -> 0
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
            val hint = if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
                (sensorOrientation + deviceDeg) % 360
            } else {
                (sensorOrientation - deviceDeg + 360) % 360
            }
            setOrientationHint(hint)
            prepare()
        }
    }

    private fun stopRecording(discard: Boolean) {
        mainHandler.removeCallbacks(timerRunnable)
        val elapsedMs = System.currentTimeMillis() - recordingStartMs
        isRecording = false

        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.abortCaptures() }
        closePreviewSession()

        var stopOk = false
        try {
            mediaRecorder?.stop()
            stopOk = true
        } catch (_: Exception) {
            stopOk = false
        }
        runCatching { mediaRecorder?.reset() }
        runCatching { mediaRecorder?.release() }
        mediaRecorder = null

        resetRecorderUi()

        val recordedFile = outputFile
        if (discard || !stopOk || elapsedMs < 600L || recordedFile == null || !recordedFile.exists() || recordedFile.length() == 0L) {
            recordedFile?.delete()
            outputFile = null
            if (!discard) {
                Toast.makeText(this, "Recording too short. Hold/record for at least 1 second.", Toast.LENGTH_SHORT).show()
                startPreview()
            }
            return
        }

        val resultIntent = Intent().apply {
            putExtra(EXTRA_VIDEO_PATH, recordedFile.absolutePath)
            putExtra(EXTRA_CAPTURE_TIME_MS, recordingStartMs)
        }
        setResult(RESULT_OK, resultIntent)
        finish()
    }

    private fun resetRecorderState() {
        isRecording = false
        mainHandler.removeCallbacks(timerRunnable)
        runCatching { mediaRecorder?.reset() }
        runCatching { mediaRecorder?.release() }
        mediaRecorder = null
        outputFile?.delete()
        outputFile = null
        resetRecorderUi()
    }

    private fun resetRecorderUi() {
        flipButton.isEnabled = true
        flipButton.alpha = 1f
        shutterButton.setBackgroundResource(R.drawable.bg_shutter_video)
        shutterButton.setImageResource(R.drawable.ic_action_videocam)
        hintText.text = "Tap to record video with GPS stamp"
        recordDot.visibility = View.GONE
        timerText.text = "GPS VIDEO"
    }

    private fun closePreviewSession() {
        runCatching { captureSession?.close() }
        captureSession = null
    }

    private fun closeCamera() {
        try {
            cameraLock.acquire()
            closePreviewSession()
            cameraDevice?.close()
            cameraDevice = null
            runCatching { mediaRecorder?.release() }
            mediaRecorder = null
        } catch (_: InterruptedException) {
        } finally {
            cameraLock.release()
        }
    }
}
