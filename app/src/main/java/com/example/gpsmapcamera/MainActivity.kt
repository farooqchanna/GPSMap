package com.example.gpsmapcamera

import android.Manifest
import android.annotation.SuppressLint
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.location.Address
import android.location.Geocoder
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.android.material.tabs.TabLayout
import com.google.openlocationcode.OpenLocationCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.tileprovider.tilesource.ITileSource
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.tileprovider.tilesource.XYTileSource
import org.osmdroid.util.GeoPoint
import org.osmdroid.util.MapTileIndex
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.*

class MainActivity : AppCompatActivity() {

    companion object {
        const val STAMP_STYLE_DUAL_BOX = StampConfig.STAMP_STYLE_DUAL_BOX
        const val STAMP_STYLE_BOTTOM_BAND = StampConfig.STAMP_STYLE_BOTTOM_BAND
        const val STAMP_STYLE_CLASSIC_CARD = StampConfig.STAMP_STYLE_CLASSIC_CARD

        const val MODE_PHOTO = 0
        const val MODE_VIDEO = 1

        /** Address lookup source for the search pill: existing OSM (Nominatim) or Google Places/Geocoding. */
        const val SEARCH_OSM = 0
        const val SEARCH_GOOGLE = 1

        /** A real, descriptive user agent. OSM tile servers reject generic / "com.example" ones. */
        const val USER_AGENT = "GPSMapCamera/1.0 (Android app; https://github.com/gpsmapcamera/app)"

        /** OpenStreetMap street tiles (needs the user agent above). */
        val STREET_TILES: ITileSource = XYTileSource(
            "OSM-Street", 0, 19, 256, ".png",
            arrayOf(
                "https://a.tile.openstreetmap.org/",
                "https://b.tile.openstreetmap.org/",
                "https://c.tile.openstreetmap.org/"
            ),
            "© OpenStreetMap contributors"
        )

        /** Esri World Imagery satellite tiles (no key needed, never shows "Access blocked"). */
        val SATELLITE_TILES: ITileSource = object : OnlineTileSourceBase(
            "Esri-Satellite", 0, 19, 256, ".jpg",
            arrayOf("https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/"),
            "© Esri, Maxar, Earthstar Geographics"
        ) {
            override fun getTileURLString(pMapTileIndex: Long): String =
                baseUrl + MapTileIndex.getZoom(pMapTileIndex) + "/" +
                    MapTileIndex.getY(pMapTileIndex) + "/" +
                    MapTileIndex.getX(pMapTileIndex) + mImageFilenameEnding
        }
    }

    private var currentMediaMode = MODE_PHOTO
    private var selectedStampStyle = STAMP_STYLE_DUAL_BOX
    private var satelliteMap = true
    private var searchProvider = SEARCH_OSM

    private lateinit var photoPreview: ImageView
    private lateinit var videoTextureView: TextureView
    private lateinit var videoControlsBar: View
    private lateinit var videoInfoBadge: TextView
    private lateinit var videoPlayPauseButton: ImageButton
    private lateinit var videoMuteButton: ImageButton
    private lateinit var emptyHint: View
    private lateinit var emptyHintTitle: TextView
    private lateinit var emptyHintSubtitle: TextView
    private lateinit var stampPreview1: View
    private lateinit var stampPreview2: View
    private lateinit var stampPreview3: View
    private lateinit var stampStyleTabContainer: View
    private lateinit var stampStyleTabLayout: TabLayout
    private lateinit var mediaModeTabLayout: TabLayout
    private lateinit var captureButton: ImageButton
    private lateinit var captureLabel: TextView
    private lateinit var galleryLabel: TextView
    private lateinit var saveButton: Button

    private var photoUri: Uri? = null
    private var photoBitmap: Bitmap? = null
    private var videoUri: Uri? = null
    private var recordedTempFile: File? = null
    private var mediaPlayer: MediaPlayer? = null
    private var videoSurface: Surface? = null
    private var videoNaturalW = 0
    private var videoNaturalH = 0
    private var isVideoMuted = false
    private var isVideoPausedByUser = false
    private var videoStampJob: Job? = null

    private var mapSnapshot: Bitmap? = null
    private var chosenLat = 25.366589
    private var chosenLon = 68.505276
    private var chosenDate = Calendar.getInstance()
    private var useCurrentRealTime = true
    private var currentAddress = "Pahore, Sindh, Pakistan"
    private var addressLine = "Abbas Khan, Pahore, Sindh , Pakistan"
    private var mapView: MapView? = null
    private var optionsDialog: android.app.Dialog? = null
    private var geocodeJob: Job? = null
    private var mapAttribution = ""
    /** Last error reported by a Google endpoint, so the search dialog can explain what went wrong. */
    private var googleSearchError: String? = null
    private data class PlaceHit(
        val label: String,
        val lat: Double,
        val lon: Double,
        /** Provider-supplied place name (Google). Null means "ask OSM reverse geocoding for a name". */
        val displayName: String? = null,
        /** Provider-supplied address line, used as-is when [displayName] is present. */
        val detail: String? = null
    )
    private var stampTitle = "Pahore, Sindh, Pakistan 🇵🇰"
    private var stampAddress = ""
    private var stampCoords = ""
    private var stampDate = ""
    private var stampFontSize = 14f
    private var stampFontColor = Color.WHITE
    private var stampMapSizeDp = 94f
    private var showAddressLine = true
    private var showCoordinates = true
    private var showDateTime = true

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchCamera() else toast("Camera permission is required to take a photo.")
    }
    private val takePicture = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok) photoUri?.let { loadPhoto(it); showOptions() }
    }
    private val videoRecordPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val camGranted = results[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (camGranted) {
            launchVideoRecorder()
        } else {
            toast("Camera permission is required to record a video.")
        }
    }
    private val recordVideoLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val path = result.data?.getStringExtra(VideoRecorderActivity.EXTRA_VIDEO_PATH)
            val captureMs = result.data?.getLongExtra(VideoRecorderActivity.EXTRA_CAPTURE_TIME_MS, 0L) ?: 0L
            if (!path.isNullOrBlank()) {
                val file = File(path)
                if (file.exists()) {
                    if (recordedTempFile != null && recordedTempFile != file) {
                        recordedTempFile?.delete()
                    }
                    recordedTempFile = file
                    if (captureMs > 0L && useCurrentRealTime) {
                        chosenDate.timeInMillis = captureMs
                        buildStampText()
                    }
                    loadVideo(Uri.fromFile(file))
                    showOptions()
                }
            }
        }
    }
    private val storagePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            if (currentMediaMode == MODE_VIDEO) saveStampedVideo() else saveStampedPhoto()
        } else {
            toast("Storage permission is required to save.")
        }
    }
    private val pickPhoto = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { photoUri = it; loadPhoto(it); showOptions() }
    }
    private val pickVideo = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let {
            recordedTempFile?.delete()
            recordedTempFile = null
            loadVideo(it)
            showOptions()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        // Edge-to-edge immersive display
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.parseColor("#0B0D12")

        photoPreview = findViewById(R.id.photoPreview)
        videoTextureView = findViewById(R.id.videoTextureView)
        videoControlsBar = findViewById(R.id.videoControlsBar)
        videoInfoBadge = findViewById(R.id.videoInfoBadge)
        videoPlayPauseButton = findViewById(R.id.videoPlayPauseButton)
        videoMuteButton = findViewById(R.id.videoMuteButton)
        emptyHint = findViewById(R.id.emptyHint)
        emptyHintTitle = findViewById(R.id.emptyHintTitle)
        emptyHintSubtitle = findViewById(R.id.emptyHintSubtitle)
        stampPreview1 = findViewById(R.id.stampPreview1)
        stampPreview2 = findViewById(R.id.stampPreview2)
        stampPreview3 = findViewById(R.id.stampPreview3)
        stampStyleTabContainer = findViewById(R.id.stampStyleTabContainer)
        stampStyleTabLayout = findViewById(R.id.stampStyleTabLayout)
        mediaModeTabLayout = findViewById(R.id.mediaModeTabLayout)
        captureButton = findViewById(R.id.captureButton)
        captureLabel = findViewById(R.id.captureLabel)
        galleryLabel = findViewById(R.id.galleryLabel)
        saveButton = findViewById(R.id.saveButton)

        setupVideoTextureView()
        setupVideoControls()

        stampStyleTabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                val newStyle = tab?.position ?: 0
                if (selectedStampStyle != newStyle) {
                    selectedStampStyle = newStyle
                    updateStampViews()
                }
            }
            override fun onTabUnselected(tab: TabLayout.Tab?) {}
            override fun onTabReselected(tab: TabLayout.Tab?) {}
        })

        mediaModeTabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                val newMode = tab?.position ?: MODE_PHOTO
                if (currentMediaMode != newMode) {
                    currentMediaMode = newMode
                    updateMediaModeUi()
                }
            }
            override fun onTabUnselected(tab: TabLayout.Tab?) {}
            override fun onTabReselected(tab: TabLayout.Tab?) {}
        })

        captureButton.setOnClickListener {
            if (currentMediaMode == MODE_VIDEO) {
                requestVideoRecordPermissionsAndLaunch()
            } else {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                    launchCamera()
                } else {
                    cameraPermission.launch(Manifest.permission.CAMERA)
                }
            }
        }
        findViewById<View>(R.id.galleryButton).setOnClickListener {
            if (currentMediaMode == MODE_VIDEO) {
                pickVideo.launch("video/*")
            } else {
                pickPhoto.launch("image/*")
            }
        }
        findViewById<View>(R.id.configureButton).setOnClickListener { showOptions() }
        saveButton.setOnClickListener {
            if (currentMediaMode == MODE_VIDEO) saveStampedVideo() else saveStampedPhoto()
        }

        // IMPORTANT: OpenStreetMap blocks tile requests that identify themselves with a default /
        // "com.example.*" user agent (that is what shows the "Access blocked" tile). Send a real one.
        val osmConfig = Configuration.getInstance()
        osmConfig.load(applicationContext, getSharedPreferences("osmdroid", MODE_PRIVATE))
        osmConfig.userAgentValue = USER_AGENT
        val osmPath = File(cacheDir, "osmdroid")
        osmConfig.osmdroidBasePath = osmPath
        osmConfig.osmdroidTileCache = File(osmPath, "tiles")
        osmConfig.tileDownloadThreads = 2
        osmConfig.tileFileSystemThreads = 2

        buildStampText()
        updateMediaModeUi()
        fetchMapSnapshot(chosenLat, chosenLon)
        handleIncomingIntent(intent)
    }

    // A place shared from Google Maps (Share -> GPS Map Camera) arrives here while the app is open.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun setConfigureEnabled(enabled: Boolean) {
        findViewById<View>(R.id.configureButton).isEnabled = enabled
        findViewById<View>(R.id.configureLabel).alpha = if (enabled) 1f else 0.45f
    }

    private fun updateMediaModeUi() {
        val hasMedia: Boolean
        if (currentMediaMode == MODE_VIDEO) {
            photoPreview.visibility = View.GONE
            captureButton.setBackgroundResource(R.drawable.bg_shutter_video)
            captureButton.setImageResource(R.drawable.ic_action_videocam)
            captureLabel.text = "Record"
            galleryLabel.text = "Videos"
            saveButton.text = "Save Stamped Video"

            val hasVideo = videoUri != null
            hasMedia = hasVideo
            videoTextureView.visibility = if (hasVideo) View.VISIBLE else View.GONE
            videoControlsBar.visibility = if (hasVideo) View.VISIBLE else View.GONE
            emptyHint.visibility = if (hasVideo) View.GONE else View.VISIBLE
            emptyHintTitle.text = "Record or Pick a Video"
            emptyHintSubtitle.text = "Record a video with live GPS stamp or pick from gallery\nto stamp location, map & timestamp"
            setConfigureEnabled(hasVideo)
            saveButton.isEnabled = hasVideo
            if (hasVideo && videoSurface != null && mediaPlayer == null) {
                startVideoPreviewPlayer()
            } else {
                mediaPlayer?.let { if (!isVideoPausedByUser && !it.isPlaying) it.start() }
            }
        } else {
            releaseVideoPreviewPlayer()
            videoTextureView.visibility = View.GONE
            videoControlsBar.visibility = View.GONE
            captureButton.setBackgroundResource(R.drawable.bg_shutter)
            captureButton.setImageResource(R.drawable.ic_action_camera)
            captureLabel.text = "Camera"
            galleryLabel.text = "Gallery"
            saveButton.text = "Save & Share"

            val hasPhoto = photoBitmap != null
            hasMedia = hasPhoto
            photoPreview.visibility = if (hasPhoto) View.VISIBLE else View.GONE
            emptyHint.visibility = if (hasPhoto) View.GONE else View.VISIBLE
            emptyHintTitle.text = "Capture Your Moment"
            emptyHintSubtitle.text = "Take a photo or pick from gallery\nto add GPS location, map & timestamp"
            setConfigureEnabled(hasPhoto)
            saveButton.isEnabled = hasPhoto
        }
        stampStyleTabContainer.visibility = if (hasMedia) View.VISIBLE else View.GONE
        saveButton.visibility = if (hasMedia) View.VISIBLE else View.GONE
        updateStampViews()
    }

    private fun setupVideoTextureView() {
        videoTextureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                videoSurface = Surface(surface)
                if (currentMediaMode == MODE_VIDEO && videoUri != null) {
                    startVideoPreviewPlayer()
                }
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                applyVideoAspectMatrix()
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                releaseVideoPreviewPlayer()
                videoSurface?.release()
                videoSurface = null
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }
    }

    private fun setupVideoControls() {
        videoPlayPauseButton.setOnClickListener {
            val mp = mediaPlayer ?: return@setOnClickListener
            if (mp.isPlaying) {
                mp.pause()
                isVideoPausedByUser = true
            } else {
                mp.start()
                isVideoPausedByUser = false
            }
            updateVideoPlayPauseIcon()
        }

        videoMuteButton.setOnClickListener {
            isVideoMuted = !isVideoMuted
            val vol = if (isVideoMuted) 0f else 1f
            mediaPlayer?.setVolume(vol, vol)
            videoMuteButton.setImageResource(
                if (isVideoMuted) R.drawable.ic_action_volume_off else R.drawable.ic_action_volume_on
            )
        }
    }

    private fun updateVideoPlayPauseIcon() {
        val playing = mediaPlayer?.isPlaying == true
        videoPlayPauseButton.setImageResource(
            if (playing) R.drawable.ic_action_pause else R.drawable.ic_action_play
        )
    }

    private fun startVideoPreviewPlayer() {
        val uri = videoUri ?: return
        val surface = videoSurface ?: return
        releaseVideoPreviewPlayer()
        try {
            val mp = MediaPlayer().apply {
                setDataSource(this@MainActivity, uri)
                setSurface(surface)
                isLooping = true
                val vol = if (isVideoMuted) 0f else 1f
                setVolume(vol, vol)
                setOnVideoSizeChangedListener { _, w, h ->
                    videoNaturalW = w
                    videoNaturalH = h
                    applyVideoAspectMatrix()
                }
                setOnPreparedListener { player ->
                    if (currentMediaMode == MODE_VIDEO) {
                        if (!isVideoPausedByUser) {
                            player.start()
                        }
                        updateVideoPlayPauseIcon()
                    }
                }
                setOnErrorListener { _, _, _ ->
                    toast("Unable to preview this video.")
                    true
                }
                prepareAsync()
            }
            mediaPlayer = mp
        } catch (e: Exception) {
            toast("Unable to open this video: ${e.message}")
        }
    }

    private fun releaseVideoPreviewPlayer() {
        mediaPlayer?.let { mp ->
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.reset() }
            runCatching { mp.release() }
        }
        mediaPlayer = null
    }

    private fun applyVideoAspectMatrix() {
        val viewW = videoTextureView.width.toFloat()
        val viewH = videoTextureView.height.toFloat()
        if (viewW <= 0f || viewH <= 0f || videoNaturalW <= 0 || videoNaturalH <= 0) return
        val scale = minOf(viewW / videoNaturalW.toFloat(), viewH / videoNaturalH.toFloat())
        val sx = (videoNaturalW * scale) / viewW
        val sy = (videoNaturalH * scale) / viewH
        val matrix = Matrix().apply {
            setScale(sx, sy, viewW / 2f, viewH / 2f)
        }
        videoTextureView.setTransform(matrix)
    }

    private fun requestVideoRecordPermissionsAndLaunch() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (needed.isEmpty()) {
            launchVideoRecorder()
        } else {
            videoRecordPermissions.launch(needed.toTypedArray())
        }
    }

    private fun launchVideoRecorder() {
        releaseVideoPreviewPlayer()
        buildStampText()
        VideoRecorderActivity.sharedMapSnapshot = mapSnapshot
        val intent = Intent(this, VideoRecorderActivity::class.java).apply {
            putExtra(VideoRecorderActivity.EXTRA_STAMP_STYLE, selectedStampStyle)
            putExtra(VideoRecorderActivity.EXTRA_TITLE, stampTitle)
            putExtra(VideoRecorderActivity.EXTRA_ADDRESS, stampAddress)
            putExtra(VideoRecorderActivity.EXTRA_COORDS, stampCoords)
            putExtra(VideoRecorderActivity.EXTRA_DATE_TEXT, stampDate)
            putExtra(VideoRecorderActivity.EXTRA_MAP_ATTRIBUTION, mapAttribution)
            putExtra(VideoRecorderActivity.EXTRA_FONT_SIZE, stampFontSize)
            putExtra(VideoRecorderActivity.EXTRA_FONT_COLOR, stampFontColor)
            putExtra(VideoRecorderActivity.EXTRA_MAP_SIZE_DP, stampMapSizeDp)
            putExtra(VideoRecorderActivity.EXTRA_SHOW_ADDRESS, showAddressLine)
            putExtra(VideoRecorderActivity.EXTRA_SHOW_COORDS, showCoordinates)
            putExtra(VideoRecorderActivity.EXTRA_SHOW_DATETIME, showDateTime)
            putExtra(VideoRecorderActivity.EXTRA_USE_CURRENT_TIME, useCurrentRealTime)
        }
        recordVideoLauncher.launch(intent)
    }

    private fun loadVideo(uri: Uri) {
        try {
            val info = VideoStamper.readVideoInfo(this, uri)
            videoUri = uri
            isVideoPausedByUser = false
            val totalSec = (info.durationMs / 1000L).coerceAtLeast(0L)
            val durStr = String.format(Locale.US, "%02d:%02d", totalSec / 60L, totalSec % 60L)
            videoInfoBadge.text = if (info.durationMs > 0) "VIDEO • $durStr" else "VIDEO"

            if (currentMediaMode != MODE_VIDEO) {
                currentMediaMode = MODE_VIDEO
                mediaModeTabLayout.getTabAt(MODE_VIDEO)?.select()
            }
            updateMediaModeUi()
            if (videoSurface != null) {
                startVideoPreviewPlayer()
            }
            if (mapSnapshot == null) {
                fetchMapSnapshot(chosenLat, chosenLon)
            }
        } catch (e: Exception) {
            toast("Unable to open this video.")
        }
    }

    private fun launchCamera() {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "GPSCamera_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        }
        photoUri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        photoUri?.let { takePicture.launch(it) } ?: toast("Could not create camera output.")
    }

    private fun loadPhoto(uri: Uri) {
        try {
            contentResolver.openInputStream(uri).use { stream ->
                photoBitmap = BitmapFactory.decodeStream(stream)
            }
            photoPreview.setImageBitmap(photoBitmap)
            if (currentMediaMode != MODE_PHOTO) {
                currentMediaMode = MODE_PHOTO
                mediaModeTabLayout.getTabAt(MODE_PHOTO)?.select()
            }
            updateMediaModeUi()
            if (mapSnapshot == null) {
                fetchMapSnapshot(chosenLat, chosenLon)
            }
        } catch (e: Exception) { toast("Unable to open this image.") }
    }

    private fun showOptions() {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_stamp_options, null)

        // Setup dialog tabs: Location (default) | Stamp Style | Date & Details
        val dialogTabLayout = dialogView.findViewById<TabLayout>(R.id.dialogTabLayout)
        val tabContentLocation = dialogView.findViewById<View>(R.id.tabContentLocation)
        val tabContentStyle = dialogView.findViewById<View>(R.id.tabContentStyle)
        val tabContentDetails = dialogView.findViewById<View>(R.id.tabContentDetails)

        dialogTabLayout?.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                when (tab?.position) {
                    0 -> {
                        tabContentLocation?.visibility = View.VISIBLE
                        tabContentStyle?.visibility = View.GONE
                        tabContentDetails?.visibility = View.GONE
                    }
                    1 -> {
                        tabContentLocation?.visibility = View.GONE
                        tabContentStyle?.visibility = View.VISIBLE
                        tabContentDetails?.visibility = View.GONE
                    }
                    2 -> {
                        tabContentLocation?.visibility = View.GONE
                        tabContentStyle?.visibility = View.GONE
                        tabContentDetails?.visibility = View.VISIBLE
                    }
                }
            }
            override fun onTabUnselected(tab: TabLayout.Tab?) {}
            override fun onTabReselected(tab: TabLayout.Tab?) {}
        })

        // Ensure Location tab is always selected by default
        dialogTabLayout?.getTabAt(0)?.select()
        dialogTabLayout?.post {
            dialogTabLayout.getTabAt(0)?.select()
        }
        tabContentLocation?.visibility = View.VISIBLE
        tabContentStyle?.visibility = View.GONE
        tabContentDetails?.visibility = View.GONE

        // Setup style selection cards inside dialog
        val cardStyle1 = dialogView.findViewById<View>(R.id.cardStyle1)
        val cardStyle2 = dialogView.findViewById<View>(R.id.cardStyle2)
        val cardStyle3 = dialogView.findViewById<View>(R.id.cardStyle3)
        val radioStyle1 = dialogView.findViewById<RadioButton>(R.id.radioStyle1)
        val radioStyle2 = dialogView.findViewById<RadioButton>(R.id.radioStyle2)
        val radioStyle3 = dialogView.findViewById<RadioButton>(R.id.radioStyle3)
        val summaryView = dialogView.findViewById<TextView>(R.id.styleDescriptionSummary)

        fun refreshStyleUi() {
            val isStyle1 = selectedStampStyle == STAMP_STYLE_DUAL_BOX
            val isStyle2 = selectedStampStyle == STAMP_STYLE_BOTTOM_BAND
            val isStyle3 = selectedStampStyle == STAMP_STYLE_CLASSIC_CARD
            radioStyle1?.isChecked = isStyle1
            radioStyle2?.isChecked = isStyle2
            radioStyle3?.isChecked = isStyle3
            cardStyle1?.setBackgroundResource(if (isStyle1) R.drawable.bg_card_style_selected else R.drawable.bg_card_style_unselected)
            cardStyle2?.setBackgroundResource(if (isStyle2) R.drawable.bg_card_style_selected else R.drawable.bg_card_style_unselected)
            cardStyle3?.setBackgroundResource(if (isStyle3) R.drawable.bg_card_style_selected else R.drawable.bg_card_style_unselected)
            summaryView?.text = when (selectedStampStyle) {
                STAMP_STYLE_BOTTOM_BAND -> "Active: Style 2 (Classic Bottom Band)"
                STAMP_STYLE_CLASSIC_CARD -> "Active: Style 3 (Classic Card)"
                else -> "Active: Style 1 (Modern Dual Box)"
            }
            if (stampStyleTabLayout.selectedTabPosition != selectedStampStyle) {
                stampStyleTabLayout.getTabAt(selectedStampStyle)?.select()
            }
            updateStampViews()
        }
        refreshStyleUi()

        cardStyle1?.setOnClickListener {
            selectedStampStyle = STAMP_STYLE_DUAL_BOX
            refreshStyleUi()
        }
        cardStyle2?.setOnClickListener {
            selectedStampStyle = STAMP_STYLE_BOTTOM_BAND
            refreshStyleUi()
        }
        cardStyle3?.setOnClickListener {
            selectedStampStyle = STAMP_STYLE_CLASSIC_CARD
            refreshStyleUi()
        }
        val mapWidget = dialogView.findViewById<MapView>(R.id.locationMap)
        mapView = mapWidget
        mapWidget.setTileSource(if (satelliteMap) SATELLITE_TILES else STREET_TILES)
        mapWidget.setMultiTouchControls(true)
        mapWidget.setBuiltInZoomControls(false)
        mapWidget.minZoomLevel = 3.0
        mapWidget.maxZoomLevel = 19.0
        mapWidget.setOnTouchListener { v, _ -> v.parent?.requestDisallowInterceptTouchEvent(true); false }
        mapWidget.controller.setZoom(16.0)
        mapWidget.controller.setCenter(GeoPoint(chosenLat, chosenLon))
        addMapMarker(mapWidget, chosenLat, chosenLon)
        val mapEvents = object : MapEventsReceiver {
            override fun singleTapConfirmedHelper(p: GeoPoint): Boolean {
                setLocation(p.latitude, p.longitude)
                addMapMarker(mapWidget, p.latitude, p.longitude)
                return true
            }
            override fun longPressHelper(p: GeoPoint): Boolean {
                setLocation(p.latitude, p.longitude)
                addMapMarker(mapWidget, p.latitude, p.longitude)
                return true
            }
        }
        mapWidget.overlays.add(MapEventsOverlay(mapEvents))
        mapWidget.invalidate()

        // Floating map controls: Street/Satellite toggle + zoom
        val layerButton = dialogView.findViewById<View>(R.id.mapLayerButton)
        val layerLabel = dialogView.findViewById<TextView>(R.id.mapLayerLabel)
        fun refreshLayerLabel() { layerLabel.text = if (satelliteMap) "Satellite" else "Street" }
        refreshLayerLabel()
        layerButton.setOnClickListener {
            satelliteMap = !satelliteMap
            mapWidget.setTileSource(if (satelliteMap) SATELLITE_TILES else STREET_TILES)
            refreshLayerLabel()
            mapWidget.invalidate()
        }
        dialogView.findViewById<View>(R.id.mapZoomIn).setOnClickListener { mapWidget.controller.zoomIn() }
        dialogView.findViewById<View>(R.id.mapZoomOut).setOnClickListener { mapWidget.controller.zoomOut() }
        val fontSizeControl = dialogView.findViewById<SeekBar>(R.id.stampFontSize)
        fontSizeControl.progress = (stampFontSize - 14f).toInt().coerceIn(0, 22)
        dialogView.findViewById<TextView>(R.id.fontSizeValue).text = "${stampFontSize.toInt()} sp"
        fontSizeControl.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                stampFontSize = (14 + progress).toFloat()
                dialogView.findViewById<TextView>(R.id.fontSizeValue).text = "${stampFontSize.toInt()} sp"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        val mapSizeControl = dialogView.findViewById<SeekBar>(R.id.stampMapSize)
        mapSizeControl.progress = (stampMapSizeDp - 90f).toInt().coerceIn(0, 110)
        dialogView.findViewById<TextView>(R.id.mapSizeValue).text = "${stampMapSizeDp.toInt()} dp"
        mapSizeControl.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                stampMapSizeDp = (90 + progress).toFloat()
                dialogView.findViewById<TextView>(R.id.mapSizeValue).text = "${stampMapSizeDp.toInt()} dp"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        // Modern circle color swatches
        val colorSwatchIds = listOf(R.id.colorWhite, R.id.colorYellow, R.id.colorCyan, R.id.colorGreen, R.id.colorOrange, R.id.colorPink)
        val colorValues = listOf(Color.WHITE, Color.YELLOW, Color.CYAN, Color.GREEN, 0xFFFFA500.toInt(), Color.MAGENTA)
        fun updateSwatchSelection() {
            val selectedIndex = colorValues.indexOf(stampFontColor).coerceAtLeast(0)
            colorSwatchIds.forEachIndexed { i, id ->
                val swatch = dialogView.findViewById<View>(id)
                swatch?.background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(colorValues[i])
                    if (i == selectedIndex) {
                        setStroke((2.5f * resources.displayMetrics.density).toInt(), Color.WHITE)
                    } else {
                        setStroke((1.5f * resources.displayMetrics.density).toInt(), Color.argb(40, 255, 255, 255))
                    }
                }
            }
        }
        colorSwatchIds.forEachIndexed { i, id ->
            dialogView.findViewById<View>(id)?.setOnClickListener {
                stampFontColor = colorValues[i]
                updateSwatchSelection()
            }
        }
        updateSwatchSelection()
        dialogView.findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.showAddressLine).isChecked = showAddressLine
        dialogView.findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.showCoordinates).isChecked = showCoordinates
        dialogView.findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.showDateTime).isChecked = showDateTime
        dialogView.findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.showAddressLine).setOnCheckedChangeListener { _, checked -> showAddressLine = checked }
        dialogView.findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.showCoordinates).setOnCheckedChangeListener { _, checked -> showCoordinates = checked }
        dialogView.findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.showDateTime).setOnCheckedChangeListener { _, checked -> showDateTime = checked }

        val dateSummary = dialogView.findViewById<TextView>(R.id.dateTimeSummary)
        val locationSummary = dialogView.findViewById<TextView>(R.id.locationSummary)
        fun refreshDate() { dateSummary.text = StampRenderer.formatDate(chosenDate.time) }
        refreshDate()
        locationSummary.text = "$currentAddress\nLat $chosenLat, Long $chosenLon"
        // Search source switch. Only the address/POI lookup changes; the map keeps using the Esri/OSM tiles.
        val providerTabs = dialogView.findViewById<TabLayout>(R.id.searchProviderTabs)
        val searchHint = dialogView.findViewById<TextView>(R.id.searchPlaceHint)
        fun refreshSearchProviderUi() {
            if (providerTabs.selectedTabPosition != searchProvider) {
                providerTabs.getTabAt(searchProvider)?.select()
            }
            searchHint?.text = if (searchProvider == SEARCH_GOOGLE) {
                "Search place or address… (Google)"
            } else {
                "Search place or address… (OSM)"
            }
        }
        providerTabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                searchProvider = tab?.position ?: SEARCH_OSM
                refreshSearchProviderUi()
            }
            override fun onTabUnselected(tab: TabLayout.Tab?) {}
            override fun onTabReselected(tab: TabLayout.Tab?) {}
        })
        refreshSearchProviderUi()

        dialogView.findViewById<View>(R.id.searchPlaceButton).setOnClickListener {
            val useGoogle = searchProvider == SEARCH_GOOGLE
            val input = EditText(this).apply { hint = "Place or address"; setSingleLine() }
            AlertDialog.Builder(this)
                .setTitle(if (useGoogle) "Search with Google" else "Search with OpenStreetMap")
                .setView(input)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Search") { _, _ ->
                    val query = input.text.toString().trim()
                    if (query.isBlank()) return@setPositiveButton
                    if (useGoogle && BuildConfig.GOOGLE_MAPS_API_KEY.isBlank()) {
                        toast("Google search needs an API key. Set GOOGLE_MAPS_API_KEY, then rebuild the app.")
                        return@setPositiveButton
                    }
                    lifecycleScope.launch {
                        toast("Searching…")
                        val hits = withContext(Dispatchers.IO) {
                            if (useGoogle) searchPlacesGoogle(query) else searchPlaces(query)
                        }
                        when {
                            hits == null -> toast(
                                if (useGoogle) {
                                    "Google search failed: ${googleSearchError?.take(160) ?: "check your connection"}"
                                } else {
                                    "Search failed. Check your internet connection and try again."
                                }
                            )
                            hits.isEmpty() -> toast("Address not found. Try a more specific search.")
                            hits.size == 1 -> applySearchHit(mapWidget, hits[0])
                            else -> AlertDialog.Builder(this@MainActivity)
                                .setTitle(if (useGoogle) "Google results" else "Choose a result")
                                .setItems(hits.map { it.label }.toTypedArray()) { _, i -> applySearchHit(mapWidget, hits[i]) }
                                .setNegativeButton("Cancel", null).show()
                        }
                    }
                }.show()
        }
        dialogView.findViewById<View>(R.id.openGoogleMapsButton).setOnClickListener { openGoogleMaps() }
        dialogView.findViewById<View>(R.id.pasteLinkButton).setOnClickListener { pasteLocationFromClipboard() }
        dialogView.findViewById<View>(R.id.useGpsButton).setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 900)
            } else fetchGpsLocation()
        }
        val useCurrentTimeSwitch = dialogView.findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.useCurrentTime)
        useCurrentTimeSwitch.isChecked = useCurrentRealTime
        useCurrentTimeSwitch.setOnCheckedChangeListener { _, checked ->
            useCurrentRealTime = checked
            if (checked) { chosenDate = Calendar.getInstance(); refreshDate() }
        }
        dialogView.findViewById<Button>(R.id.pickDateButton).setOnClickListener {
            val c = chosenDate
            DatePickerDialog(this, { _, y, m, d ->
                chosenDate.set(y, m, d)
                useCurrentRealTime = false
                useCurrentTimeSwitch.isChecked = false
                refreshDate()
            }, c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH)).show()
        }
        dialogView.findViewById<Button>(R.id.pickTimeButton).setOnClickListener {
            val c = chosenDate
            TimePickerDialog(this, { _, h, min ->
                chosenDate.set(Calendar.HOUR_OF_DAY, h); chosenDate.set(Calendar.MINUTE, min)
                useCurrentRealTime = false
                useCurrentTimeSwitch.isChecked = false
                refreshDate()
            }, c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), false).show()
        }
        val bottomSheet = com.google.android.material.bottomsheet.BottomSheetDialog(this, R.style.Theme_GpsMapCamera_BottomSheet)
        bottomSheet.setContentView(dialogView)
        bottomSheet.behavior.peekHeight = (resources.displayMetrics.heightPixels * 0.85).toInt()
        bottomSheet.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
        bottomSheet.behavior.skipCollapsed = true
        optionsDialog = bottomSheet
        dialogView.findViewById<Button>(R.id.applyOptionsButton).setOnClickListener {
            buildStampText()
            updateStampViews()
            optionsDialog?.dismiss()
            fetchMapSnapshot(chosenLat, chosenLon)
        }
        bottomSheet.show()
    }

    private fun addMapMarker(widget: MapView, lat: Double, lon: Double) {
        widget.overlays.removeAll { it is Marker }
        val marker = Marker(widget).apply {
            position = GeoPoint(lat, lon)
            title = "Selected location"
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
        }
        widget.overlays.add(marker)
        widget.invalidate()
    }

    private fun applySearchHit(widget: MapView, hit: PlaceHit) {
        // Google hits carry their own name/address, so the stamp keeps Google's wording.
        setLocation(hit.lat, hit.lon, hit.displayName, hit.detail)
        widget.controller.setZoom(16.0)
        widget.controller.setCenter(GeoPoint(hit.lat, hit.lon))
        addMapMarker(widget, hit.lat, hit.lon)
    }

    @SuppressLint("MissingPermission")
    private fun fetchGpsLocation() {
        val client = LocationServices.getFusedLocationProviderClient(this)
        client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, CancellationTokenSource().token)
            .addOnSuccessListener { loc ->
                if (loc != null) setLocation(loc.latitude, loc.longitude)
                else client.lastLocation.addOnSuccessListener { last ->
                    if (last != null) setLocation(last.latitude, last.longitude) else toast("Current location is not available. Turn on GPS and try again.")
                }
            }
            .addOnFailureListener { toast("Could not get GPS location: ${it.message}") }
    }

    private fun setLocation(
        lat: Double,
        lon: Double,
        preferredName: String? = null,
        preferredAddress: String? = null
    ) {
        chosenLat = lat; chosenLon = lon
        mapView?.let {
            it.controller.animateTo(GeoPoint(lat, lon))
            addMapMarker(it, lat, lon)
        }
        fetchMapSnapshot(lat, lon)
        optionsDialog?.findViewById<TextView>(R.id.locationSummary)?.text = "Finding address…\nLat $lat, Long $lon"
        geocodeJob?.cancel()
        // A Google result already knows its own name; do not let OSM reverse geocoding rename the place.
        if (!preferredName.isNullOrBlank()) {
            currentAddress = preferredName
            addressLine = preferredAddress?.takeIf { it.isNotBlank() } ?: preferredName
            optionsDialog?.findViewById<TextView>(R.id.locationSummary)?.text = "$currentAddress\nLat $lat, Long $lon"
            buildStampText()
            updateStampViews()
            return
        }
        geocodeJob = lifecycleScope.launch {
            val data = withContext(Dispatchers.IO) { reverseGeocode(lat, lon) }
            currentAddress = data.first
            addressLine = data.second
            optionsDialog?.findViewById<TextView>(R.id.locationSummary)?.text = "$currentAddress\nLat $lat, Long $lon"
            buildStampText()
            updateStampViews()
        }
    }

    // ---------- Google Maps link import (no API key, no billing) ----------

    /** Opens the Google Maps app (or the website if the app is missing) so the person can search there. */
    private fun openGoogleMaps() {
        toast("Search a place in Google Maps, tap Share, then choose GPS Map Camera.")
        val geo = Uri.parse("geo:$chosenLat,$chosenLon?z=15")
        try {
            startActivity(Intent(Intent.ACTION_VIEW, geo).setPackage("com.google.android.apps.maps"))
        } catch (_: ActivityNotFoundException) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/@$chosenLat,$chosenLon,15z")))
            } catch (_: ActivityNotFoundException) {
                toast("No Google Maps app or browser found on this phone.")
            }
        }
    }

    private fun pasteLocationFromClipboard() {
        val clip = (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
        val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(this)?.toString() else null
        if (text.isNullOrBlank()) {
            toast("Nothing copied yet. In Google Maps open a place, tap Share > Copy, then come back and tap Paste.")
        } else importLocationFromText(text)
    }

    private fun handleIncomingIntent(i: Intent?) {
        if (i == null) return
        val text = when (i.action) {
            Intent.ACTION_SEND -> i.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> i.dataString
            else -> null
        }
        if (text.isNullOrBlank()) return
        intent = Intent() // consume it so a screen rotation does not import it again
        importLocationFromText(text)
    }

    private data class GoogleLocationResult(
        val lat: Double,
        val lon: Double,
        val placeName: String? = null,
        val addressDetail: String? = null
    )

    private fun importLocationFromText(raw: String) {
        toast("Reading location from Google Maps…")
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try { resolveSharedLocation(raw) } catch (_: Exception) { null }
            }
            if (result == null) {
                toast("Could not find a location in that link. In Google Maps open a place, tap Share, then choose GPS Map Camera.")
                return@launch
            }
            setLocationFromGoogle(result)
            val displayName = result.placeName ?: String.format(Locale.US, "%.5f, %.5f", result.lat, result.lon)
            toast("Location set: $displayName")
            if (optionsDialog?.isShowing != true) showOptions()
        }
    }

    private fun setLocationFromGoogle(result: GoogleLocationResult) {
        val lat = result.lat
        val lon = result.lon
        chosenLat = lat
        chosenLon = lon

        mapView?.let {
            it.controller.animateTo(GeoPoint(lat, lon))
            addMapMarker(it, lat, lon)
        }
        fetchMapSnapshot(lat, lon)

        // Cancel any pending OSM reverse geocode so OpenStreetMap never overwrites the Google Maps place name
        geocodeJob?.cancel()

        val googleTitle = result.placeName?.takeIf { it.isNotBlank() }
        val googleAddress = result.addressDetail?.takeIf { it.isNotBlank() }

        if (googleTitle != null) {
            currentAddress = googleTitle
            addressLine = googleAddress ?: googleTitle
            optionsDialog?.findViewById<TextView>(R.id.locationSummary)?.text = "$currentAddress\nLat $lat, Long $lon"
            buildStampText()
            updateStampViews()
        } else {
            // Only if Google Maps link contained no place name at all, fall back to OSM reverse geocoding
            optionsDialog?.findViewById<TextView>(R.id.locationSummary)?.text = "Finding address…\nLat $lat, Long $lon"
            geocodeJob = lifecycleScope.launch {
                val data = withContext(Dispatchers.IO) { reverseGeocode(lat, lon) }
                currentAddress = data.first
                addressLine = data.second
                optionsDialog?.findViewById<TextView>(R.id.locationSummary)?.text = "$currentAddress\nLat $lat, Long $lon"
                buildStampText()
                updateStampViews()
            }
        }
    }

    private fun validLatLon(lat: Double, lon: Double) = lat in -90.0..90.0 && lon in -180.0..180.0 && !(lat == 0.0 && lon == 0.0)

    /** Finds coordinates inside a Google Maps link / shared text. [allowPlain] also accepts "25.36, 68.50". */
    private fun parseLatLon(text: String, allowPlain: Boolean): Pair<Double, Double>? {
        val num = "(-?\\d{1,3}\\.\\d+)"
        val patterns = mutableListOf(
            "!3d$num!4d$num",                               // exact place pin inside long Google links
            "@$num,\\s*$num",                               // map centre in the address bar
            "[?&](?:q|query|ll|center|destination|daddr)=$num(?:,|%2C)\\s*$num",
            "geo:$num,$num"
        )
        if (allowPlain) patterns.add("$num\\s*,\\s*$num")
        for (pattern in patterns) {
            val m = Regex(pattern).find(text) ?: continue
            val lat = m.groupValues[1].toDoubleOrNull() ?: continue
            val lon = m.groupValues[2].toDoubleOrNull() ?: continue
            if (validLatLon(lat, lon)) return lat to lon
        }
        return null
    }

    /** Follows short links (maps.app.goo.gl ...) and returns every URL on the way, plus the final page text. */
    private fun followLink(start: String): Pair<List<String>, String> {
        val urls = mutableListOf<String>()
        var current = start
        var body = ""
        for (hop in 0 until 8) {
            urls.add(current)
            runCatching { urls.add(URLDecoder.decode(current, "UTF-8")) }
            val conn = URL(current).openConnection() as HttpURLConnection
            try {
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36")
                conn.setRequestProperty("Accept-Language", "en")
                conn.connectTimeout = 7000
                conn.readTimeout = 7000
                val code = conn.responseCode
                val location = conn.getHeaderField("Location")
                if (code in 300..399 && !location.isNullOrBlank()) {
                    current = URL(URL(current), location).toString()
                    continue
                }
                if (code == 200) {
                    val sb = StringBuilder()
                    conn.inputStream.bufferedReader().use { r ->
                        val buf = CharArray(8192)
                        while (sb.length < 300_000) { val n = r.read(buf); if (n < 0) break; sb.append(buf, 0, n) }
                    }
                    body = sb.toString()
                }
                break
            } finally { conn.disconnect() }
        }
        return urls to body
    }

    /** Extracts the exact place name and address from Google Maps shared text, URL redirect path, or webpage title. */
    private fun extractGooglePlaceInfo(
        raw: String,
        urls: List<String>,
        body: String
    ): Pair<String?, String?> {
        val rawLines = raw.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("http://", ignoreCase = true) && !it.startsWith("https://", ignoreCase = true) }

        if (rawLines.isNotEmpty()) {
            val titleCandidate = rawLines[0]
            val addressCandidate = if (rawLines.size > 1) rawLines.joinToString(", ") else rawLines[0]
            if (titleCandidate.isNotBlank() && !titleCandidate.contains("google.com/maps", ignoreCase = true)) {
                val fullAddress = if (rawLines.size > 1) rawLines.joinToString(", ") else titleCandidate
                return Pair(fullAddress, addressCandidate)
            }
        }

        for (u in urls) {
            val placeMatch = Regex("/maps/place/([^/@?]+)").find(u)?.groupValues?.get(1)
            if (!placeMatch.isNullOrBlank()) {
                val decoded = runCatching { URLDecoder.decode(placeMatch, "UTF-8") }
                    .getOrNull()?.replace('+', ' ')?.trim()
                if (!decoded.isNullOrBlank() && !decoded.contains("http", ignoreCase = true)) {
                    return Pair(decoded, decoded)
                }
            }

            val searchMatch = Regex("/maps/search/([^/@?]+)").find(u)?.groupValues?.get(1)
            if (!searchMatch.isNullOrBlank()) {
                val decoded = runCatching { URLDecoder.decode(searchMatch, "UTF-8") }
                    .getOrNull()?.replace('+', ' ')?.trim()
                if (!decoded.isNullOrBlank() && !decoded.contains("http", ignoreCase = true)) {
                    return Pair(decoded, decoded)
                }
            }
        }

        if (body.isNotEmpty()) {
            val ogTitle = Regex("""<meta\s+property=["']og:title["']\s+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(body)?.groupValues?.get(1)
                ?: Regex("""<meta\s+content=["']([^"']+)["']\s+property=["']og:title["']""", RegexOption.IGNORE_CASE).find(body)?.groupValues?.get(1)
                ?: Regex("""<title>([^<]+)</title>""", RegexOption.IGNORE_CASE).find(body)?.groupValues?.get(1)

            if (!ogTitle.isNullOrBlank()) {
                val clean = ogTitle
                    .replace(" - Google Maps", "", ignoreCase = true)
                    .replace(" · Google Maps", "", ignoreCase = true)
                    .replace(" | Google Maps", "", ignoreCase = true)
                    .replace("·", ",")
                    .trim()
                if (clean.isNotBlank() && !clean.equals("Google Maps", ignoreCase = true)) {
                    return Pair(clean, clean)
                }
            }
        }

        return Pair(null, null)
    }

    private fun resolveSharedLocation(raw: String): GoogleLocationResult? {
        val link = Regex("https?://\\S+").find(raw)?.value?.trimEnd('.', ',', ')', ']', '>')
        var latLon: Pair<Double, Double>? = null
        val (urls, body) = if (link != null) {
            try { followLink(link) } catch (_: Exception) { emptyList<String>() to "" }
        } else {
            emptyList<String>() to ""
        }

        for (u in urls) {
            if (latLon == null) latLon = parseLatLon(u, allowPlain = false)
        }
        if (latLon == null && body.isNotEmpty()) {
            latLon = parseLatLon(body, allowPlain = false)
        }
        if (latLon == null) {
            latLon = parseLatLon(raw, allowPlain = true)
        }

        val (placeName, addressDetail) = extractGooglePlaceInfo(raw, urls, body)

        if (latLon == null) {
            val searchQueries = listOfNotNull(placeName, addressDetail).distinct()
            for (query in searchQueries) {
                val hit = searchPlaces(query)?.firstOrNull()
                if (hit != null) {
                    latLon = hit.lat to hit.lon
                    break
                }
            }
        }

        if (latLon == null) return null
        return GoogleLocationResult(latLon.first, latLon.second, placeName, addressDetail)
    }

    // ---------- Geocoding: OpenStreetMap Nominatim -> Photon -> Android Geocoder (fallbacks) ----------

    private fun httpGet(urlString: String): String {
        val conn = URL(urlString).openConnection() as HttpURLConnection
        try {
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Accept-Language", Locale.getDefault().toLanguageTag())
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            if (conn.responseCode != 200) throw java.io.IOException("HTTP ${conn.responseCode}")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally { conn.disconnect() }
    }

    /** Returns null if every provider failed (network error), empty list if nothing was found. */
    private fun searchPlaces(query: String): List<PlaceHit>? {
        val q = URLEncoder.encode(query, "UTF-8")
        var anySuccess = false
        try {
            val arr = JSONArray(httpGet("https://nominatim.openstreetmap.org/search?q=$q&format=jsonv2&limit=5"))
            anySuccess = true
            val hits = (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                PlaceHit(o.getString("display_name"), o.getString("lat").toDouble(), o.getString("lon").toDouble())
            }
            if (hits.isNotEmpty()) return hits
        } catch (_: Exception) { }
        try {
            val features = JSONObject(httpGet("https://photon.komoot.io/api/?q=$q&limit=5")).getJSONArray("features")
            anySuccess = true
            val hits = (0 until features.length()).map {
                val f = features.getJSONObject(it)
                val c = f.getJSONObject("geometry").getJSONArray("coordinates")
                val pr = f.getJSONObject("properties")
                val label = listOf("name", "street", "city", "state", "country").mapNotNull { k -> pr.optString(k).ifBlank { null } }.distinct().joinToString(", ")
                PlaceHit(label, c.getDouble(1), c.getDouble(0))
            }
            if (hits.isNotEmpty()) return hits
        } catch (_: Exception) { }
        try {
            @Suppress("DEPRECATION")
            val list = Geocoder(this, Locale.getDefault()).getFromLocationName(query, 5)
            anySuccess = true
            val hits = list.orEmpty().map { PlaceHit(it.getAddressLine(0) ?: query, it.latitude, it.longitude) }
            if (hits.isNotEmpty()) return hits
        } catch (_: Exception) { }
        return if (anySuccess) emptyList() else null
    }

    // ---------- Google location search (optional, uses BuildConfig.GOOGLE_MAPS_API_KEY) ----------

    private fun httpPostJson(urlString: String, jsonBody: String, headers: Map<String, String>): String {
        val conn = URL(urlString).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Accept-Language", Locale.getDefault().toLanguageTag())
            headers.forEach { (name, value) -> conn.setRequestProperty(name, value) }
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val details = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw java.io.IOException("HTTP $code ${details.take(400)}".trim())
            }
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Google lookup: Places API (New) Text Search first (businesses + addresses), then the
     * Geocoding API (addresses only) so a key with just one of those APIs enabled still works.
     * Returns null when every Google endpoint failed, empty list when Google found nothing.
     */
    private fun searchPlacesGoogle(query: String): List<PlaceHit>? {
        val key = BuildConfig.GOOGLE_MAPS_API_KEY.trim()
        if (key.isEmpty()) {
            googleSearchError = "no Google API key in this build"
            return null
        }
        googleSearchError = null
        var anySuccess = false

        try {
            val body = JSONObject().apply {
                put("textQuery", query)
                put("pageSize", 5)
                put("languageCode", Locale.getDefault().language.ifBlank { "en" })
                // Bias (not restrict) results around the location currently chosen in the sheet.
                put("locationBias", JSONObject().apply {
                    put("circle", JSONObject().apply {
                        put("center", JSONObject().apply {
                            put("latitude", chosenLat)
                            put("longitude", chosenLon)
                        })
                        put("radius", 50_000.0)
                    })
                })
            }.toString()
            val raw = httpPostJson(
                "https://places.googleapis.com/v1/places:searchText",
                body,
                mapOf(
                    "X-Goog-Api-Key" to key,
                    "X-Goog-FieldMask" to "places.displayName,places.formattedAddress,places.location"
                )
            )
            anySuccess = true
            val places = JSONObject(raw).optJSONArray("places") ?: JSONArray()
            val hits = (0 until places.length()).mapNotNull { index ->
                val place = places.optJSONObject(index) ?: return@mapNotNull null
                val location = place.optJSONObject("location") ?: return@mapNotNull null
                val lat = location.optDouble("latitude", Double.NaN)
                val lon = location.optDouble("longitude", Double.NaN)
                if (lat.isNaN() || lon.isNaN() || !validLatLon(lat, lon)) return@mapNotNull null
                val name = place.optJSONObject("displayName")?.optString("text").orEmpty().trim()
                val address = place.optString("formattedAddress").trim()
                val label = when {
                    name.isNotBlank() && address.isNotBlank() -> "$name • $address"
                    name.isNotBlank() -> name
                    else -> address
                }
                if (label.isBlank()) return@mapNotNull null
                PlaceHit(
                    label = label,
                    lat = lat,
                    lon = lon,
                    displayName = name.takeIf { it.isNotBlank() },
                    detail = address.takeIf { it.isNotBlank() }
                )
            }
            if (hits.isNotEmpty()) return hits
        } catch (e: Exception) {
            googleSearchError = e.message
        }

        // Places answered but matched nothing: that is a real "not found", so do not spend a second call.
        if (anySuccess) return emptyList()

        try {
            val language = Locale.getDefault().language.ifBlank { "en" }
            val url = "https://maps.googleapis.com/maps/api/geocode/json?address=" +
                URLEncoder.encode(query, "UTF-8") + "&language=$language&key=$key"
            val json = JSONObject(httpGet(url))
            when (val status = json.optString("status")) {
                "OK" -> anySuccess = true
                "ZERO_RESULTS" -> return emptyList()
                else -> throw java.io.IOException("$status ${json.optString("error_message")}".trim())
            }
            val results = json.optJSONArray("results") ?: JSONArray()
            return (0 until results.length()).take(5).mapNotNull { index ->
                val row = results.optJSONObject(index) ?: return@mapNotNull null
                val address = row.optString("formatted_address").trim()
                val location = row.optJSONObject("geometry")?.optJSONObject("location")
                    ?: return@mapNotNull null
                val lat = location.optDouble("lat", Double.NaN)
                val lon = location.optDouble("lng", Double.NaN)
                if (address.isBlank() || lat.isNaN() || lon.isNaN() || !validLatLon(lat, lon)) {
                    return@mapNotNull null
                }
                PlaceHit(address, lat, lon)
            }
        } catch (e: Exception) {
            if (googleSearchError.isNullOrBlank()) googleSearchError = e.message
        }

        return if (anySuccess) emptyList() else null
    }

    private fun reverseGeocode(lat: Double, lon: Double): Pair<String, String> {
        try {
            val json = JSONObject(httpGet("https://nominatim.openstreetmap.org/reverse?format=jsonv2&addressdetails=1&zoom=18&lat=$lat&lon=$lon"))
            val a = json.optJSONObject("address")
            if (a != null) {
                fun f(vararg keys: String) = keys.firstNotNullOfOrNull { k -> a.optString(k).ifBlank { null } } ?: ""
                val city = f("city", "town", "village", "municipality", "city_district", "suburb", "county", "state_district")
                val state = f("state", "region")
                val country = f("country")
                val street = f("road", "pedestrian", "neighbourhood", "suburb", "hamlet")
                val title = listOf(city, state, country).filter { it.isNotBlank() }.distinct().joinToString(", ")
                val line = listOf(street, city, state, country).filter { it.isNotBlank() }.distinct().joinToString(", ")
                if (title.isNotBlank()) return Pair(title, line)
            }
            json.optString("display_name").ifBlank { null }?.let { return Pair(it, it) }
        } catch (_: Exception) { }
        return geocoderReverse(lat, lon)
    }

    private fun geocoderReverse(lat: Double, lon: Double): Pair<String, String> {
        return try {
            val geocoder = Geocoder(this, Locale.getDefault())
            val a: Address? = if (Build.VERSION.SDK_INT >= 33) {
                var found: Address? = null
                val latch = java.util.concurrent.CountDownLatch(1)
                geocoder.getFromLocation(lat, lon, 1) { list -> found = list.firstOrNull(); latch.countDown() }
                latch.await(4, java.util.concurrent.TimeUnit.SECONDS)
                found
            } else {
                @Suppress("DEPRECATION") geocoder.getFromLocation(lat, lon, 1)?.firstOrNull()
            }
            if (a == null) Pair("$lat, $lon", "") else {
                val city = a.locality ?: a.subAdminArea ?: a.subLocality ?: ""
                val state = a.adminArea ?: ""
                val country = a.countryName ?: ""
                val title = listOf(city, state, country).filter { it.isNotBlank() }.distinct().joinToString(", ")
                val street = a.thoroughfare ?: a.featureName ?: ""
                val line = listOf(street, city, state, country).filter { it.isNotBlank() }.joinToString(", ")
                Pair(title.ifBlank { a.getAddressLine(0) ?: "$lat, $lon" }, line)
            }
        } catch (_: Exception) { Pair("$lat, $lon", "") }
    }

    private fun buildStampText() {
        val hasFlag = currentAddress.any { Character.isSurrogate(it) }
        val parts = currentAddress.split(",").map { it.trim() }
        val country = parts.lastOrNull().orEmpty()
        val flag = if (!hasFlag) countryFlag(country) else ""
        stampTitle = if (flag.isNotEmpty()) "$currentAddress $flag" else currentAddress

        val plus = try {
            val full = OpenLocationCode(chosenLat, chosenLon).code
            val idx = full.indexOf('+')
            if (idx >= 4) full.substring(idx - 4).lowercase(Locale.ROOT) else full.lowercase(Locale.ROOT)
        } catch (_: Exception) { "" }

        stampAddress = if (plus.isNotBlank() && addressLine.isNotBlank()) {
            "$plus $addressLine"
        } else if (plus.isNotBlank()) {
            plus
        } else {
            addressLine
        }

        stampCoords = String.format(Locale.US, "Lat %.6f° Long %.6f°", chosenLat, chosenLon)
        stampDate = StampRenderer.formatDate(chosenDate.time)
    }

    private fun buildCurrentStampConfig(): StampConfig {
        buildStampText()
        return StampConfig(
            style = selectedStampStyle,
            title = stampTitle,
            address = stampAddress,
            coords = stampCoords,
            dateText = stampDate,
            lat = chosenLat,
            lon = chosenLon,
            time = chosenDate.time,
            fontSizeSp = stampFontSize,
            fontColor = stampFontColor,
            mapSizeDp = stampMapSizeDp,
            showAddress = showAddressLine,
            showCoordinates = showCoordinates,
            showDateTime = showDateTime,
            mapBitmap = mapSnapshot ?: StampRenderer.generateFallbackMapBitmap(),
            mapAttribution = mapAttribution,
            badgeIcon = null
        )
    }

    private fun countryFlag(country: String): String {
        val code = when (country.lowercase(Locale.ROOT)) {
            "pakistan", "sindh", "punjab", "balochistan", "kpk", "khyber pakhtunkhwa", "hyderabad", "karachi", "lahore" -> "PK"
            "india" -> "IN"
            "united states", "united states of america", "usa" -> "US"
            "united kingdom", "uk" -> "GB"
            "canada" -> "CA"
            "australia" -> "AU"
            "united arab emirates", "uae", "dubai" -> "AE"
            "saudi arabia" -> "SA"
            "bangladesh" -> "BD"
            "nepal" -> "NP"
            "china" -> "CN"
            "japan" -> "JP"
            "germany" -> "DE"
            "france" -> "FR"
            "turkey", "türkiye" -> "TR"
            "sri lanka" -> "LK"
            "afghanistan" -> "AF"
            "iran" -> "IR"
            "indonesia" -> "ID"
            else -> ""
        }
        return if (code.isEmpty()) "" else code.map { Character.toChars(0x1F1E6 + it.code - 'A'.code).concatToString() }.joinToString("")
    }

    private fun updateStampViews() {
        val isLoaded = if (currentMediaMode == MODE_VIDEO) videoUri != null else photoBitmap != null
        stampPreview1.visibility = if (isLoaded && selectedStampStyle == STAMP_STYLE_DUAL_BOX) View.VISIBLE else View.GONE
        stampPreview2.visibility = if (isLoaded && selectedStampStyle == STAMP_STYLE_BOTTOM_BAND) View.VISIBLE else View.GONE
        stampPreview3.visibility = if (isLoaded && selectedStampStyle == STAMP_STYLE_CLASSIC_CARD) View.VISIBLE else View.GONE

        // Update Style 1 views
        stampPreview1.findViewById<TextView>(R.id.stampTitle)?.apply {
            text = stampTitle
            setTextColor(stampFontColor)
            textSize = stampFontSize
        }
        val bodySize = stampFontSize * 0.64f
        stampPreview1.findViewById<TextView>(R.id.stampAddress)?.apply {
            text = stampAddress
            setTextColor(stampFontColor)
            textSize = bodySize
            visibility = if (showAddressLine && stampAddress.isNotBlank()) View.VISIBLE else View.GONE
        }
        stampPreview1.findViewById<TextView>(R.id.stampCoordinates)?.apply {
            text = stampCoords
            setTextColor(stampFontColor)
            textSize = bodySize
            visibility = if (showCoordinates && stampCoords.isNotBlank()) View.VISIBLE else View.GONE
        }
        stampPreview1.findViewById<TextView>(R.id.stampDateTime)?.apply {
            text = stampDate
            setTextColor(stampFontColor)
            textSize = bodySize
            visibility = if (showDateTime && stampDate.isNotBlank()) View.VISIBLE else View.GONE
        }
        stampPreview1.findViewById<TextView>(R.id.stampNote)?.apply {
            text = "Note : Captured by GPS Map Camera"
            setTextColor(stampFontColor)
            textSize = bodySize
        }
        stampPreview1.findViewById<ImageView>(R.id.stampMapImage)?.setImageBitmap(mapSnapshot)
        stampPreview1.findViewById<TextView>(R.id.stampMapCredit)?.text = mapAttribution
        val mapCard = stampPreview1.findViewById<View>(R.id.stampMapCard)
        mapCard?.layoutParams?.let {
            val sizePx = (stampMapSizeDp * resources.displayMetrics.density).toInt()
            it.width = sizePx
            it.height = sizePx
            mapCard.layoutParams = it
        }

        // Update Style 2 views (Style spec from gps_stamp_style.md)
        stampPreview2.findViewById<TextView>(R.id.stampTitle2)?.apply {
            text = stampTitle
            setTextColor(stampFontColor)
        }
        stampPreview2.findViewById<TextView>(R.id.stampAddress2)?.apply {
            text = stampAddress
            setTextColor(stampFontColor)
            visibility = if (showAddressLine && stampAddress.isNotBlank()) View.VISIBLE else View.GONE
        }
        stampPreview2.findViewById<TextView>(R.id.stampLatLng2)?.apply {
            text = stampCoords
            setTextColor(stampFontColor)
            visibility = if (showCoordinates && stampCoords.isNotBlank()) View.VISIBLE else View.GONE
        }
        stampPreview2.findViewById<TextView>(R.id.stampTime2)?.apply {
            text = stampDate
            setTextColor(stampFontColor)
            visibility = if (showDateTime && stampDate.isNotBlank()) View.VISIBLE else View.GONE
        }
        stampPreview2.findViewById<ImageView>(R.id.stampMap2)?.setImageBitmap(mapSnapshot)
        stampPreview2.findViewById<TextView>(R.id.stampMapCredit2)?.text = mapAttribution

        // Update Style 3 views (Classic Card blueprint)
        stampPreview3.findViewById<TextView>(R.id.stampTitle3)?.apply {
            text = stampTitle
            setTextColor(stampFontColor)
        }
        stampPreview3.findViewById<TextView>(R.id.stampAddress3)?.apply {
            text = stampAddress
            setTextColor(stampFontColor)
            visibility = if (showAddressLine && stampAddress.isNotBlank()) View.VISIBLE else View.GONE
        }
        stampPreview3.findViewById<TextView>(R.id.stampCoordinates3)?.apply {
            text = stampCoords
            setTextColor(stampFontColor)
            visibility = if (showCoordinates && stampCoords.isNotBlank()) View.VISIBLE else View.GONE
        }
        stampPreview3.findViewById<TextView>(R.id.stampDateTime3)?.apply {
            text = stampDate
            setTextColor(stampFontColor)
            visibility = if (showDateTime && stampDate.isNotBlank()) View.VISIBLE else View.GONE
        }
        stampPreview3.findViewById<ImageView>(R.id.stampMapImage3)?.setImageBitmap(mapSnapshot)
        stampPreview3.findViewById<TextView>(R.id.stampMapCredit3)?.text = mapAttribution
    }

    private fun saveStampedPhoto() {
        val source = photoBitmap ?: return toast("Choose a photo first.")
        if (Build.VERSION.SDK_INT < 29 && ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE); return
        }
        val output = StampRenderer.drawStampOnBitmap(this, source, buildCurrentStampConfig())

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "GPS_Stamped_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/GPSMapCamera")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        if (uri == null) return toast("Could not create gallery file.")
        try {
            contentResolver.openOutputStream(uri).use { stream ->
                output.compress(Bitmap.CompressFormat.JPEG, 95, stream!!)
            }
            toast("Stamped photo saved to Pictures/GPSMapCamera")
            showSavedShareDialog(
                title = "Photo Stamped & Saved",
                message = "Saved to Pictures/GPSMapCamera",
                uri = uri,
                mimeType = "image/jpeg"
            )
        } catch (e: Exception) { toast("Save failed: ${e.message}") }
    }

    private fun saveStampedVideo() {
        val uri = videoUri ?: return toast("Record or select a video first.")
        if (Build.VERSION.SDK_INT < 29 && ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }

        // Release preview decoder so hardware video codec slots are free for stamping
        releaseVideoPreviewPlayer()

        val config = buildCurrentStampConfig()
        val pad = (20 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val statusText = TextView(this).apply {
            text = "Rendering GPS stamp onto video… 0%"
            textSize = 14f
        }
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            isIndeterminate = false
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = pad / 2 }
            layoutParams = lp
        }
        container.addView(statusText)
        container.addView(progressBar)

        val progressDialog = AlertDialog.Builder(this)
            .setTitle("Stamping Video")
            .setView(container)
            .setCancelable(false)
            .setNegativeButton("Cancel") { _, _ ->
                videoStampJob?.cancel()
            }
            .create()
        progressDialog.show()

        videoStampJob = lifecycleScope.launch {
            try {
                val savedUri = VideoStamper.stampAndSaveVideo(
                    context = applicationContext,
                    inputUri = uri,
                    stampConfig = config
                ) { pct ->
                    runOnUiThread {
                        progressBar.progress = pct
                        statusText.text = "Rendering GPS stamp onto video… $pct%"
                    }
                }
                progressDialog.dismiss()
                if (currentMediaMode == MODE_VIDEO && videoSurface != null) {
                    startVideoPreviewPlayer()
                }
                toast("Stamped video saved to Movies/GPSMapCamera")
                showSavedShareDialog(
                    title = "Video Stamped & Saved",
                    message = "Saved to Movies/GPSMapCamera",
                    uri = savedUri,
                    mimeType = "video/mp4"
                )
            } catch (_: CancellationException) {
                progressDialog.dismiss()
                if (currentMediaMode == MODE_VIDEO && videoSurface != null) {
                    startVideoPreviewPlayer()
                }
                toast("Video stamping cancelled.")
            } catch (e: Exception) {
                progressDialog.dismiss()
                if (currentMediaMode == MODE_VIDEO && videoSurface != null) {
                    startVideoPreviewPlayer()
                }
                toast("Video stamp failed: ${e.message}")
            }
        }
    }

    private fun showSavedShareDialog(title: String, message: String, uri: Uri, mimeType: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("Done", null)
            .setPositiveButton("Share") { _, _ ->
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = mimeType
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(shareIntent, "Share stamped media"))
            }
            .show()
    }

    private fun fetchMapSnapshot(lat: Double, lon: Double) {
        lifecycleScope.launch(Dispatchers.IO) {
            val tile = downloadSatelliteMapTile(lat, lon)
                ?: StampRenderer.generateFallbackMapBitmap().also { mapAttribution = "" }
            withContext(Dispatchers.Main) {
                mapSnapshot = tile
                updateStampViews()
            }
        }
    }

    private fun downloadSatelliteMapTile(lat: Double, lon: Double): Bitmap? {
        val zoom = 16
        val n = 1 shl zoom
        val xExact = (lon + 180.0) / 360.0 * n
        val latRad = Math.toRadians(lat)
        val yExact = (1.0 - Math.log(Math.tan(latRad) + 1.0 / Math.cos(latRad)) / Math.PI) / 2.0 * n
        val tileX = xExact.toInt()
        val tileY = yExact.toInt()

        val urls = listOf(
            "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/$zoom/$tileY/$tileX.jpg" to "© Esri",
            "https://tile.openstreetmap.org/$zoom/$tileX/$tileY.png" to "© OpenStreetMap"
        )

        for ((urlString, credit) in urls) {
            try {
                val url = URL(urlString)
                val conn = url.openConnection() as HttpURLConnection
                conn.setRequestProperty("User-Agent", USER_AGENT)
                conn.connectTimeout = 3500
                conn.readTimeout = 3500
                if (conn.responseCode == 200) {
                    val stream = conn.inputStream
                    val original = BitmapFactory.decodeStream(stream)
                    stream.close()
                    conn.disconnect()
                    if (original != null) {
                        mapAttribution = credit
                        return original
                    }
                }
                conn.disconnect()
            } catch (_: Exception) { }
        }
        return null
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 900 && grantResults.any { it == PackageManager.PERMISSION_GRANTED }) {
            fetchGpsLocation()
        }
    }

    override fun onResume() {
        super.onResume()
        mapView?.onResume()
        if (currentMediaMode == MODE_VIDEO && videoUri != null && videoSurface != null) {
            if (mediaPlayer == null) {
                startVideoPreviewPlayer()
            } else if (!isVideoPausedByUser) {
                runCatching { mediaPlayer?.start() }
                updateVideoPlayPauseIcon()
            }
        }
    }

    override fun onPause() {
        mapView?.onPause()
        runCatching {
            if (mediaPlayer?.isPlaying == true) {
                mediaPlayer?.pause()
            }
        }
        super.onPause()
    }

    override fun onDestroy() {
        videoStampJob?.cancel()
        releaseVideoPreviewPlayer()
        recordedTempFile?.delete()
        mapView?.onDetach()
        super.onDestroy()
    }
}
