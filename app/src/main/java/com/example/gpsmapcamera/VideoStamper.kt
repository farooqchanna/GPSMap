package com.example.gpsmapcamera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.view.Surface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs

object VideoStamper {

    private const val TIMEOUT_US = 10_000L
    private const val EGL_RECORDABLE_ANDROID = 0x3142

    data class VideoInfo(
        val width: Int,
        val height: Int,
        val rotation: Int,
        val durationMs: Long
    )

    fun readVideoInfo(context: Context, uri: Uri): VideoInfo {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val dur = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            VideoInfo(w, h, rot, dur)
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * Transcodes [inputUri] while burning the GPS stamp overlay from [stampConfig] onto every frame,
     * preserving the audio track, and saves the resulting MP4 into Movies/GPSMapCamera.
     */
    suspend fun stampAndSaveVideo(
        context: Context,
        inputUri: Uri,
        stampConfig: StampConfig,
        onProgress: (Int) -> Unit
    ): Uri = withContext(Dispatchers.Default) {
        val tempOutFile = File(context.cacheDir, "stamped_video_${System.currentTimeMillis()}.mp4")
        try {
            transcodeWithStamp(context, inputUri, tempOutFile, stampConfig, onProgress)
            currentCoroutineContext().ensureActive()
            onProgress(100)
            saveMp4ToGallery(context, tempOutFile)
        } finally {
            tempOutFile.delete()
        }
    }

    private suspend fun transcodeWithStamp(
        context: Context,
        inputUri: Uri,
        outFile: File,
        stampConfig: StampConfig,
        onProgress: (Int) -> Unit
    ) {
        val videoInfo = readVideoInfo(context, inputUri)

        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var encoderInputSurface: Surface? = null
        var decoderSurface: Surface? = null
        var surfaceTexture: SurfaceTexture? = null
        var frameThread: HandlerThread? = null
        var overlayBitmap: Bitmap? = null

        try {
            videoExtractor.setDataSource(context, inputUri, null)
            val videoTrackIdx = findTrackIndex(videoExtractor, "video/")
                ?: throw IllegalStateException("No video track found in selected file.")
            videoExtractor.selectTrack(videoTrackIdx)
            val videoInputFormat = videoExtractor.getTrackFormat(videoTrackIdx)
            val videoMime = videoInputFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalStateException("Missing video MIME type.")

            audioExtractor.setDataSource(context, inputUri, null)
            val audioTrackIdx = findTrackIndex(audioExtractor, "audio/")
            val audioInputFormat = if (audioTrackIdx != null) {
                audioExtractor.selectTrack(audioTrackIdx)
                audioExtractor.getTrackFormat(audioTrackIdx)
            } else null

            val rawW = if (videoInfo.width > 0) videoInfo.width
            else if (videoInputFormat.containsKey(MediaFormat.KEY_WIDTH)) videoInputFormat.getInteger(MediaFormat.KEY_WIDTH)
            else 1280

            val rawH = if (videoInfo.height > 0) videoInfo.height
            else if (videoInputFormat.containsKey(MediaFormat.KEY_HEIGHT)) videoInputFormat.getInteger(MediaFormat.KEY_HEIGHT)
            else 720

            val rotation = if (videoInfo.rotation != 0) videoInfo.rotation
            else if (videoInputFormat.containsKey(MediaFormat.KEY_ROTATION)) videoInputFormat.getInteger(MediaFormat.KEY_ROTATION)
            else 0

            val swap = rotation == 90 || rotation == 270
            val displayW = if (swap) rawH else rawW
            val displayH = if (swap) rawW else rawH

            val maxDim = 1920f
            val scale = if (maxOf(displayW, displayH) > maxDim) maxDim / maxOf(displayW, displayH) else 1f
            val outW = ((displayW * scale).toInt() and 1.inv()).coerceAtLeast(16)
            val outH = ((displayH * scale).toInt() and 1.inv()).coerceAtLeast(16)

            val frameRate = if (videoInputFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                videoInputFormat.getInteger(MediaFormat.KEY_FRAME_RATE).coerceIn(15, 60)
            } else 30

            val bitrate = (outW.toLong() * outH.toLong() * 4.5f).toInt().coerceIn(2_000_000, 12_000_000)

            val durationUs = when {
                videoInfo.durationMs > 0 -> videoInfo.durationMs * 1000L
                videoInputFormat.containsKey(MediaFormat.KEY_DURATION) -> videoInputFormat.getLong(MediaFormat.KEY_DURATION)
                else -> 0L
            }

            // Prepare encoder
            val outFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(outFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoderInputSurface = encoder.createInputSurface()
            encoder.start()

            // Setup EGL context for encoder input Surface
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw IllegalStateException("Unable to get EGL display.")
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                throw IllegalStateException("Unable to initialize EGL.")
            }
            val attribList = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, configs.size, numConfigs, 0) || numConfigs[0] <= 0) {
                throw IllegalStateException("Unable to find suitable EGLConfig.")
            }
            val eglConfig = configs[0]!!
            eglContext = EGL14.eglCreateContext(
                eglDisplay,
                eglConfig,
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
                0
            )
            eglSurface = EGL14.eglCreateWindowSurface(
                eglDisplay,
                eglConfig,
                encoderInputSurface,
                intArrayOf(EGL14.EGL_NONE),
                0
            )
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                throw IllegalStateException("eglMakeCurrent failed.")
            }

            // Render transparent GPS stamp overlay bitmap at exact upright output dimensions
            overlayBitmap = StampRenderer.createTransparentStampOverlay(context, outW, outH, stampConfig)
            val glRenderer = StampGlRenderer(overlayBitmap, rotation)

            frameThread = HandlerThread("VideoStampFrameThread").apply { start() }
            val frameHandler = Handler(frameThread.looper)
            val frameSync = Object()
            var frameAvailable = false

            surfaceTexture = SurfaceTexture(glRenderer.videoTextureId)
            surfaceTexture.setOnFrameAvailableListener({
                synchronized(frameSync) {
                    frameAvailable = true
                    frameSync.notifyAll()
                }
            }, frameHandler)
            decoderSurface = Surface(surfaceTexture)

            // Prepare decoder
            decoder = MediaCodec.createDecoderByType(videoMime)
            decoder.configure(videoInputFormat, decoderSurface, null, 0)
            decoder.start()

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(0)

            var muxVideoTrack = -1
            var muxAudioTrack = -1
            var audioDone = audioInputFormat == null

            val maxAudioSize = if (audioInputFormat?.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE) == true) {
                audioInputFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(256 * 1024)
            } else {
                256 * 1024
            }
            val audioBuf = ByteBuffer.allocateDirect(maxAudioSize)
            val audioInfo = MediaCodec.BufferInfo()

            fun drainAudioUpTo(maxPtsUs: Long) {
                while (muxAudioTrack >= 0 && !audioDone) {
                    val sampleTime = audioExtractor.sampleTime
                    if (sampleTime < 0) {
                        audioDone = true
                        break
                    }
                    if (sampleTime > maxPtsUs) break
                    audioBuf.clear()
                    val sampleSize = audioExtractor.readSampleData(audioBuf, 0)
                    if (sampleSize < 0) {
                        audioDone = true
                        break
                    }
                    audioInfo.offset = 0
                    audioInfo.size = sampleSize
                    audioInfo.presentationTimeUs = sampleTime
                    val flags = audioExtractor.sampleFlags
                    audioInfo.flags = if ((flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else 0
                    audioBuf.position(0)
                    audioBuf.limit(sampleSize)
                    muxer?.writeSampleData(muxAudioTrack, audioBuf, audioInfo)
                    if (!audioExtractor.advance()) {
                        audioDone = true
                    }
                }
            }

            val decoderInfo = MediaCodec.BufferInfo()
            val encoderInfo = MediaCodec.BufferInfo()
            var extractorDone = false
            var decoderDone = false
            var encoderDone = false
            var lastReportedPct = -1
            var renderedFrames = 0

            while (!encoderDone) {
                currentCoroutineContext().ensureActive()

                // 1. Feed decoder input
                if (!extractorDone) {
                    val inIdx = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)!!
                        val sampleSize = videoExtractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            extractorDone = true
                        } else {
                            val pts = videoExtractor.sampleTime
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                            videoExtractor.advance()
                        }
                    }
                }

                // 2. Drain decoder output -> GL -> encoder input
                if (!decoderDone) {
                    val decStatus = decoder.dequeueOutputBuffer(decoderInfo, TIMEOUT_US)
                    if (decStatus >= 0) {
                        val doRender = decoderInfo.size != 0
                        val eos = (decoderInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        decoder.releaseOutputBuffer(decStatus, doRender)

                        if (doRender) {
                            synchronized(frameSync) {
                                val deadline = System.currentTimeMillis() + 2500L
                                while (!frameAvailable) {
                                    val waitMs = deadline - System.currentTimeMillis()
                                    if (waitMs <= 0) break
                                    frameSync.wait(waitMs)
                                }
                                frameAvailable = false
                            }
                            surfaceTexture.updateTexImage()
                            glRenderer.drawFrame(surfaceTexture, outW, outH)
                            EGLExt.eglPresentationTimeANDROID(
                                eglDisplay,
                                eglSurface,
                                decoderInfo.presentationTimeUs * 1000L
                            )
                            EGL14.eglSwapBuffers(eglDisplay, eglSurface)

                            renderedFrames++
                            val pct = if (durationUs > 0) {
                                ((decoderInfo.presentationTimeUs * 98L) / durationUs).toInt().coerceIn(0, 98)
                            } else {
                                (renderedFrames / 3).coerceIn(0, 95)
                            }
                            if (pct != lastReportedPct) {
                                lastReportedPct = pct
                                onProgress(pct)
                            }
                        }

                        if (eos) {
                            decoderDone = true
                            encoder.signalEndOfInputStream()
                        }
                    }
                }

                // 3. Drain encoder output -> MediaMuxer
                while (true) {
                    val encStatus = encoder.dequeueOutputBuffer(encoderInfo, TIMEOUT_US)
                    if (encStatus == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        break
                    } else if (encStatus == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (muxerStarted) throw IllegalStateException("Encoder output format changed twice.")
                        val newFormat = encoder.outputFormat
                        muxVideoTrack = muxer!!.addTrack(newFormat)
                        if (audioInputFormat != null) {
                            try {
                                muxAudioTrack = muxer!!.addTrack(audioInputFormat)
                            } catch (_: Exception) {
                                muxer?.release()
                                outFile.delete()
                                muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                                muxer!!.setOrientationHint(0)
                                muxVideoTrack = muxer!!.addTrack(newFormat)
                                muxAudioTrack = -1
                                audioDone = true
                            }
                        }
                        muxer!!.start()
                        muxerStarted = true
                    } else if (encStatus >= 0) {
                        val outBuf = encoder.getOutputBuffer(encStatus)
                            ?: throw IllegalStateException("Encoder output buffer $encStatus was null.")
                        if ((encoderInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            encoderInfo.size = 0
                        }
                        if (encoderInfo.size != 0 && muxerStarted) {
                            outBuf.position(encoderInfo.offset)
                            outBuf.limit(encoderInfo.offset + encoderInfo.size)
                            muxer!!.writeSampleData(muxVideoTrack, outBuf, encoderInfo)
                            drainAudioUpTo(encoderInfo.presentationTimeUs)
                        }
                        encoder.releaseOutputBuffer(encStatus, false)
                        if ((encoderInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encoderDone = true
                            break
                        }
                    }
                }
            }

            if (muxerStarted && muxAudioTrack >= 0) {
                drainAudioUpTo(Long.MAX_VALUE)
            }
            onProgress(99)
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor.release() }
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            runCatching { surfaceTexture?.release() }
            runCatching { decoderSurface?.release() }
            runCatching { encoderInputSurface?.release() }
            if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
                runCatching {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (eglSurface !== EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                    if (eglContext !== EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                    EGL14.eglTerminate(eglDisplay)
                }
            }
            runCatching { frameThread?.quitSafely() }
            runCatching { overlayBitmap?.recycle() }
        }
    }

    private fun findTrackIndex(extractor: MediaExtractor, mimePrefix: String): Int? {
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix)) return i
        }
        return null
    }

    private fun saveMp4ToGallery(context: Context, sourceFile: File): Uri {
        val fileName = "GPS_Video_${System.currentTimeMillis()}.mp4"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/GPSMapCamera")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Could not create MediaStore video entry.")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(sourceFile).use { input ->
                        input.copyTo(out)
                    }
                } ?: throw IllegalStateException("Could not open output stream for video.")
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return uri
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        } else {
            @Suppress("DEPRECATION")
            val moviesDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                "GPSMapCamera"
            )
            if (!moviesDir.exists()) moviesDir.mkdirs()
            val destFile = File(moviesDir, fileName)
            FileInputStream(sourceFile).use { input ->
                FileOutputStream(destFile).use { out ->
                    input.copyTo(out)
                }
            }
            MediaScannerConnection.scanFile(context, arrayOf(destFile.absolutePath), arrayOf("video/mp4"), null)
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                @Suppress("DEPRECATION")
                put(MediaStore.Video.Media.DATA, destFile.absolutePath)
            }
            return context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: Uri.fromFile(destFile)
        }
    }

    /**
     * OpenGL ES 2.0 renderer that composites the decoded video frame (SurfaceTexture OES)
     * with the pre-rendered transparent GPS stamp overlay Bitmap.
     */
    private class StampGlRenderer(
        overlayBitmap: Bitmap,
        private val rotationDegrees: Int
    ) {
        val videoTextureId: Int
        private val overlayTextureId: Int

        private val videoProgram: Int
        private val overlayProgram: Int

        private val videoPosHandle: Int
        private val videoTexHandle: Int
        private val videoMvpHandle: Int
        private val videoStHandle: Int

        private val overlayPosHandle: Int
        private val overlayTexHandle: Int

        private val videoVertices: FloatBuffer
        private val overlayVertices: FloatBuffer

        private val stMatrix = FloatArray(16)
        private val mvpMatrix = FloatArray(16)

        init {
            val videoQuad = floatArrayOf(
                -1.0f, -1.0f, 0f, 0f, 0f,
                 1.0f, -1.0f, 0f, 1f, 0f,
                -1.0f,  1.0f, 0f, 0f, 1f,
                 1.0f,  1.0f, 0f, 1f, 1f
            )
            videoVertices = ByteBuffer.allocateDirect(videoQuad.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply { put(videoQuad); position(0) }

            val overlayQuad = floatArrayOf(
                -1.0f, -1.0f, 0f, 0f, 1f,
                 1.0f, -1.0f, 0f, 1f, 1f,
                -1.0f,  1.0f, 0f, 0f, 0f,
                 1.0f,  1.0f, 0f, 1f, 0f
            )
            overlayVertices = ByteBuffer.allocateDirect(overlayQuad.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply { put(overlayQuad); position(0) }

            val textures = IntArray(2)
            GLES20.glGenTextures(2, textures, 0)
            videoTextureId = textures[0]
            overlayTextureId = textures[1]

            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTextureId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTextureId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, overlayBitmap, 0)

            videoProgram = createProgram(VIDEO_VERTEX_SHADER, VIDEO_FRAGMENT_SHADER)
            videoPosHandle = GLES20.glGetAttribLocation(videoProgram, "aPosition")
            videoTexHandle = GLES20.glGetAttribLocation(videoProgram, "aTextureCoord")
            videoMvpHandle = GLES20.glGetUniformLocation(videoProgram, "uMVPMatrix")
            videoStHandle = GLES20.glGetUniformLocation(videoProgram, "uSTMatrix")

            overlayProgram = createProgram(OVERLAY_VERTEX_SHADER, OVERLAY_FRAGMENT_SHADER)
            overlayPosHandle = GLES20.glGetAttribLocation(overlayProgram, "aPosition")
            overlayTexHandle = GLES20.glGetAttribLocation(overlayProgram, "aTextureCoord")
        }

        fun drawFrame(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
            surfaceTexture.getTransformMatrix(stMatrix)

            // Only apply rotation if SurfaceTexture's transform matrix hasn't already rotated the frame
            val stAlreadyRotated = !(stMatrix[0] > 0.5f && abs(stMatrix[1]) < 0.1f && abs(stMatrix[4]) < 0.1f)
            if (stAlreadyRotated || rotationDegrees == 0) {
                Matrix.setIdentityM(mvpMatrix, 0)
            } else {
                Matrix.setRotateM(mvpMatrix, 0, -rotationDegrees.toFloat(), 0f, 0f, 1f)
            }

            GLES20.glViewport(0, 0, width, height)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            // 1. Draw opaque video frame
            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glUseProgram(videoProgram)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTextureId)

            videoVertices.position(0)
            GLES20.glVertexAttribPointer(videoPosHandle, 3, GLES20.GL_FLOAT, false, 20, videoVertices)
            GLES20.glEnableVertexAttribArray(videoPosHandle)

            videoVertices.position(3)
            GLES20.glVertexAttribPointer(videoTexHandle, 2, GLES20.GL_FLOAT, false, 20, videoVertices)
            GLES20.glEnableVertexAttribArray(videoTexHandle)

            GLES20.glUniformMatrix4fv(videoMvpHandle, 1, false, mvpMatrix, 0)
            GLES20.glUniformMatrix4fv(videoStHandle, 1, false, stMatrix, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            // 2. Blend premultiplied ARGB_8888 stamp overlay on top
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            GLES20.glUseProgram(overlayProgram)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTextureId)

            overlayVertices.position(0)
            GLES20.glVertexAttribPointer(overlayPosHandle, 3, GLES20.GL_FLOAT, false, 20, overlayVertices)
            GLES20.glEnableVertexAttribArray(overlayPosHandle)

            overlayVertices.position(3)
            GLES20.glVertexAttribPointer(overlayTexHandle, 2, GLES20.GL_FLOAT, false, 20, overlayVertices)
            GLES20.glEnableVertexAttribArray(overlayTexHandle)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }

        private fun createProgram(vsSource: String, fsSource: String): Int {
            val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSource)
            val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSource)
            val program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, vs)
            GLES20.glAttachShader(program, fs)
            GLES20.glLinkProgram(program)
            val linkStatus = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
            if (linkStatus[0] == 0) {
                val err = GLES20.glGetProgramInfoLog(program)
                GLES20.glDeleteProgram(program)
                throw IllegalStateException("Could not link GL program: $err")
            }
            return program
        }

        private fun compileShader(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val compiled = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
            if (compiled[0] == 0) {
                val err = GLES20.glGetShaderInfoLog(shader)
                GLES20.glDeleteShader(shader)
                throw IllegalStateException("Could not compile GL shader: $err")
            }
            return shader
        }

        companion object {
            private const val VIDEO_VERTEX_SHADER = """
                uniform mat4 uMVPMatrix;
                uniform mat4 uSTMatrix;
                attribute vec4 aPosition;
                attribute vec4 aTextureCoord;
                varying vec2 vTextureCoord;
                void main() {
                    gl_Position = uMVPMatrix * aPosition;
                    vTextureCoord = (uSTMatrix * aTextureCoord).xy;
                }
            """

            private const val VIDEO_FRAGMENT_SHADER = """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                varying vec2 vTextureCoord;
                uniform samplerExternalOES sTexture;
                void main() {
                    gl_FragColor = texture2D(sTexture, vTextureCoord);
                }
            """

            private const val OVERLAY_VERTEX_SHADER = """
                attribute vec4 aPosition;
                attribute vec4 aTextureCoord;
                varying vec2 vTextureCoord;
                void main() {
                    gl_Position = aPosition;
                    vTextureCoord = aTextureCoord.xy;
                }
            """

            private const val OVERLAY_FRAGMENT_SHADER = """
                precision mediump float;
                varying vec2 vTextureCoord;
                uniform sampler2D sTexture;
                void main() {
                    gl_FragColor = texture2D(sTexture, vTextureCoord);
                }
            """
        }
    }
}
