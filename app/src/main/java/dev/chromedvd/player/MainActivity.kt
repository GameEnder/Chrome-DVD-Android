package dev.chromedvd.player

import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.app.PendingIntent
import android.app.AlertDialog
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.StatFs
import android.os.storage.StorageManager
import android.system.Os
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.KeyEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.documentfile.provider.DocumentFile
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.IOException
import java.io.File
import java.io.FileOutputStream
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

private const val DVD_NAV_UP = 0
private const val DVD_NAV_DOWN = 1
private const val DVD_NAV_LEFT = 2
private const val DVD_NAV_RIGHT = 3
private const val DVD_NAV_SELECT = 4
private const val DVD_NAV_MENU = 5
private const val DVD_NAV_NEXT = 6
private const val DVD_NAV_PREVIOUS = 7

class MainActivity : ComponentActivity(), DvdCopyProgressListener {
    private lateinit var status: TextView
    private lateinit var contents: TextView
    private lateinit var videoSurface: VLCVideoLayout
    private lateinit var videoPlaceholder: View
    private lateinit var videoContainer: FrameLayout
    private lateinit var dvdRemotePanel: View
    private lateinit var mainRoot: LinearLayout
    private lateinit var controlPanel: LinearLayout
    private lateinit var dvdHighlight: DvdMenuHighlightView
    private lateinit var playbackSeek: SeekBar
    private lateinit var playbackElapsed: TextView
    private lateinit var playbackDuration: TextView
    private lateinit var volumeSeek: SeekBar
    private lateinit var volumeValue: TextView
    private var userSeekingPlayback = false
    private var playbackFullscreen = false
    private var muted = false
    private var lastNonZeroVolume = 100
    private var cropRatioIndex = 0
    private var originalSystemUiVisibility = 0
    private var debugFeatures = false
    private var dvdRemoteToggleVisible = true
    private var dvdRemoteExpanded = false
    private val playbackUiHandler = Handler(Looper.getMainLooper())
    private val fullscreenUiHandler = Handler(Looper.getMainLooper())
    private val hideFullscreenControls = Runnable {
        if (playbackFullscreen && ::controlPanel.isInitialized) {
            controlPanel.animate().alpha(0f).setDuration(180).withEndAction {
                if (playbackFullscreen) controlPanel.visibility = View.GONE
            }.start()
        }
    }
    private val playbackUiUpdater = object : Runnable {
        override fun run() {
            updatePlaybackControls()
            if (mediaPlayer != null) playbackUiHandler.postDelayed(this, 500)
        }
    }
    private var libVlc: LibVLC? = null
    private var mediaPlayer: MediaPlayer? = null
    private var cachedDvdTitleIndex = Int.MIN_VALUE
    private var cachedDvdTitles: Array<MediaPlayer.Title> = emptyArray()
    private var lastDvdTitlesQueryMs = 0L
    private var lastDvdMenuUiState: Boolean? = null
    private var titleVobs: List<DocumentFile> = emptyList()
    private var dvdFiles: List<DocumentFile> = emptyList()
    private var selectedVideoTs: DocumentFile? = null
    private var titleSectorCheck: SectorCheck? = null
    private var selectedTreeUri: Uri? = null
    private val diagnosticsLock = Any()
    private val diagnosticLines = mutableListOf<String>()
    private lateinit var diagnosticsCurrentFile: File
    private lateinit var diagnosticsPreviousFile: File
    private var pendingDiagnosticsReport: String? = null
    private val usbManager by lazy { getSystemService(Context.USB_SERVICE) as UsbManager }
    private var pendingUsbDevice: UsbDevice? = null
    private var pendingUsbWaitForDisc = false
    @Volatile private var usbDiscMonitorGeneration = 0
    @Volatile private var usbDiscMonitorThread: Thread? = null
    private var activeUsbDrive: UsbMassStorageDrive? = null
    private var activeRawDiscSession = 0L
    private var activeVlcLogInstance = 0L
    private val playbackDiagnosticHandler = Handler(Looper.getMainLooper())
    private var openingDiagnosticsRunnable: Runnable? = null
    private var openingDiagnosticStartedMs = 0L
    private var hardwareDecode = true
    private val vlcLogFile by lazy { File(cacheDir, "vlc-playback.log") }
    private val activeVobDescriptors = mutableListOf<ParcelFileDescriptor>()
    private val activeVobCallbacks = mutableListOf<UsbVobProxyCallback>()
    private val usbProxyThread = HandlerThread("dvd-usb-vob-proxy").apply { start() }
    private val usbPermissionAction by lazy { "$packageName.USB_DEVICE_PERMISSION" }
    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != usbPermissionAction) return
            val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            } ?: pendingUsbDevice
            if (device == null) return
            if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                if (pendingUsbWaitForDisc) startUsbDiscMonitor(device) else probeUsbDvd(device)
            } else {
                recordDiagnostic("Direct USB access denied by user for ${usbDeviceDescription(device)}")
                status.text = "USB access was not granted. Allow DVD Player to access the selected drive and try again."
            }
            pendingUsbDevice = null
            pendingUsbWaitForDisc = false
        }
    }
    private var usbPermissionReceiverRegistered = false

    private val chooseDvd = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) inspectDvd(uri)
    }

    private val saveDiagnosticsReport = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val report = pendingDiagnosticsReport
        pendingDiagnosticsReport = null
        if (uri == null || report == null) return@registerForActivityResult
        try {
            val output = contentResolver.openOutputStream(uri)
                ?: throw IOException("Could not open the chosen report file")
            output.bufferedWriter(Charsets.UTF_8).use { it.write(report) }
            status.text = "Diagnostics saved. Attach DVD-Player-diagnostics.txt to your message."
            Toast.makeText(this, "Diagnostics report saved", Toast.LENGTH_LONG).show()
            recordDiagnostic("Diagnostic report saved uri=$uri (${report.length} characters)")
        } catch (error: Exception) {
            status.text = "Could not save diagnostics: ${error.message ?: error.javaClass.simpleName}"
            Toast.makeText(this, status.text, Toast.LENGTH_LONG).show()
            recordDiagnostic("Diagnostic report save failed: ${exceptionDetails(error)}")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        contents = findViewById(R.id.disc_files)
        mainRoot = findViewById(R.id.main_root)
        controlPanel = findViewById(R.id.control_panel)
        videoContainer = findViewById(R.id.video_container)
        dvdRemotePanel = findViewById(R.id.dvd_remote_panel)
        val preferences = getSharedPreferences("playback", Context.MODE_PRIVATE)
        hardwareDecode = preferences.getBoolean("hardware_decode", true)
        debugFeatures = preferences.getBoolean("debug_features", false)
        dvdRemoteToggleVisible = preferences.getBoolean("dvd_remote_visible", true)
        updateDebugFeaturesUi()
        preparePersistentDiagnostics()
        val appInfo = packageManager.getPackageInfo(packageName, 0)
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) appInfo.longVersionCode
        else @Suppress("DEPRECATION") appInfo.versionCode.toLong()
        findViewById<TextView>(R.id.library_version).text = "App ${appInfo.versionName} ($versionCode) · VLC playback engine"
        recordDiagnostic("App started version=${appInfo.versionName} code=$versionCode sdk=${Build.VERSION.SDK_INT} abis=${Build.SUPPORTED_ABIS.joinToString()}")
        recordPreviousProcessExitInfo()
        findViewById<Button>(R.id.open_dvd).setOnClickListener { showOpenDvdOptions() }
        findViewById<Button>(R.id.eject_dvd).setOnClickListener { ejectDvd() }
        findViewById<Button>(R.id.copy_diagnostics).setOnClickListener { copyDiagnostics() }
        findViewById<Button>(R.id.save_diagnostics).setOnClickListener { saveDiagnostics() }
        findViewById<Button>(R.id.settings).setOnClickListener { showSettingsDialog() }
        videoSurface = findViewById(R.id.video_surface)
        videoPlaceholder = findViewById(R.id.video_placeholder)
        installFullscreenHoverHandlers()
        playbackSeek = findViewById(R.id.playback_seek)
        playbackElapsed = findViewById(R.id.playback_elapsed)
        playbackDuration = findViewById(R.id.playback_duration)
        volumeSeek = findViewById(R.id.volume_seek)
        volumeValue = findViewById(R.id.volume_value)
        updateMuteButton()
        volumeSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                volumeValue.text = "$progress%"
                if (fromUser) {
                    if (progress > 0) {
                        lastNonZeroVolume = progress
                        muted = false
                    } else {
                        muted = true
                    }
                    mediaPlayer?.setVolume(if (muted) 0 else progress)
                    updateMuteButton()
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
        })
        playbackSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val length = mediaPlayer?.length ?: 0L
                if (length > 0) playbackElapsed.text = formatPlaybackTime(length * progress / seekBar.max)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) { userSeekingPlayback = true }
            override fun onStopTrackingTouch(seekBar: SeekBar) {
                val player = mediaPlayer
                val length = player?.length ?: 0L
                if (player != null && length > 0 && player.isSeekable) {
                    try { player.time = length * seekBar.progress / seekBar.max }
                    catch (error: Exception) { recordDiagnostic("Seek bar request failed: ${exceptionDetails(error)}") }
                }
                userSeekingPlayback = false
                updatePlaybackControls()
            }
        })
        originalSystemUiVisibility = window.decorView.systemUiVisibility
        dvdHighlight = DvdMenuHighlightView(this)
        videoContainer.addView(
            dvdHighlight,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
        )
        dvdHighlight.bringToFront()
        dvdRemotePanel.bringToFront()
        installDvdPointerInput()
        findViewById<Button>(R.id.play_pause).setOnClickListener { togglePlayback() }
        findViewById<Button>(R.id.skip_back).setOnClickListener { seekBy(-10_000L) }
        findViewById<Button>(R.id.skip_forward).setOnClickListener { seekBy(10_000L) }
        findViewById<Button>(R.id.stop).setOnClickListener { stopPlayback() }
        findViewById<Button>(R.id.fullscreen).setOnClickListener { setPlaybackFullscreen(!playbackFullscreen) }
        findViewById<Button>(R.id.volume_mute).setOnClickListener { toggleMute() }
        findViewById<Button>(R.id.next).setOnClickListener {
            if (activeRawDiscSession != 0L) sendDvdNavigation(DVD_NAV_NEXT, "Next chapter") else mediaPlayer?.nextChapter()
            status.text = "Skipping to the next DVD chapter."
        }
        findViewById<Button>(R.id.previous).setOnClickListener {
            if (activeRawDiscSession != 0L) sendDvdNavigation(DVD_NAV_PREVIOUS, "Previous chapter") else mediaPlayer?.previousChapter()
            status.text = "Skipping to the previous DVD chapter."
        }
        findViewById<Button>(R.id.disc_menu).setOnClickListener {
            sendDvdNavigation(DVD_NAV_MENU, "DVD menu")
        }
        findViewById<Button>(R.id.dvd_remote_toggle).setOnClickListener { toggleDvdRemote() }
        findViewById<Button>(R.id.remote_menu_up).setOnClickListener { sendDvdNavigation(DVD_NAV_UP, "Up") }
        findViewById<Button>(R.id.remote_menu_down).setOnClickListener { sendDvdNavigation(DVD_NAV_DOWN, "Down") }
        findViewById<Button>(R.id.remote_menu_left).setOnClickListener { sendDvdNavigation(DVD_NAV_LEFT, "Left") }
        findViewById<Button>(R.id.remote_menu_right).setOnClickListener { sendDvdNavigation(DVD_NAV_RIGHT, "Right") }
        findViewById<Button>(R.id.remote_menu_select).setOnClickListener { sendDvdNavigation(DVD_NAV_SELECT, "Select") }
        val usbFilter = IntentFilter(usbPermissionAction)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbPermissionReceiver, usbFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(usbPermissionReceiver, usbFilter)
        }
        usbPermissionReceiverRegistered = true
        logUsbDevices("App startup")
        handleUsbAttachIntent(intent)
        if (intent.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) startAutomaticDiscDetection()
    }

    private fun decoderModeDescription(): String = if (hardwareDecode) "Hardware preferred (MediaCodec NDK, VLC fallback)" else "Software forced (VLC avcodec)"

    private fun showSettingsDialog() {
        val density = resources.displayMetrics.density
        val padding = (16 * density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
        }
        val decoderLabel = TextView(this).apply {
            text = "Video decoder"
            textSize = 14f
            setTextColor(0xff202124.toInt())
        }
        container.addView(decoderLabel)
        val decoderChoices = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val hardwareChoice = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Hardware preferred (with VLC fallback)"
            isChecked = hardwareDecode
        }
        val softwareChoice = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Software decoding"
            isChecked = !hardwareDecode
        }
        decoderChoices.addView(hardwareChoice)
        decoderChoices.addView(softwareChoice)
        container.addView(decoderChoices)
        val debugChoice = CheckBox(this).apply {
            text = "Show status, debug tools, and disc details"
            isChecked = debugFeatures
            setTextColor(0xff202124.toInt())
        }
        container.addView(debugChoice)
        val dvdRemoteChoice = CheckBox(this).apply {
            text = "Show DVD navigation toggle"
            isChecked = dvdRemoteToggleVisible
            setTextColor(0xff202124.toInt())
        }
        container.addView(dvdRemoteChoice)

        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setView(container)
            .setPositiveButton("Done") { _, _ ->
                val oldHardwareDecode = hardwareDecode
                hardwareDecode = hardwareChoice.isChecked
                debugFeatures = debugChoice.isChecked
                dvdRemoteToggleVisible = dvdRemoteChoice.isChecked
                getSharedPreferences("playback", Context.MODE_PRIVATE).edit()
                    .putBoolean("hardware_decode", hardwareDecode)
                    .putBoolean("debug_features", debugFeatures)
                    .putBoolean("dvd_remote_visible", dvdRemoteToggleVisible)
                    .apply()
                updateDebugFeaturesUi()
                if (oldHardwareDecode != hardwareDecode) {
                    status.text = "${decoderModeDescription()} selected. Reopen the DVD to apply it."
                }
                recordDiagnostic("Settings saved decoder=${decoderModeDescription()} debugFeatures=$debugFeatures dvdRemoteToggleVisible=$dvdRemoteToggleVisible")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun updateDebugFeaturesUi() {
        if (!::contents.isInitialized) return
        val visibility = if (debugFeatures) View.VISIBLE else View.GONE
        findViewById<Button>(R.id.copy_diagnostics).visibility = visibility
        findViewById<Button>(R.id.save_diagnostics).visibility = visibility
        findViewById<View>(R.id.library_version).visibility = visibility
        status.visibility = if (debugFeatures && !playbackFullscreen) View.VISIBLE else View.GONE
        contents.visibility = if (debugFeatures && !playbackFullscreen) View.VISIBLE else View.GONE
        findViewById<View>(R.id.dvd_remote_toggle).visibility = if (dvdRemoteToggleVisible) View.VISIBLE else View.GONE
        if (!dvdRemoteToggleVisible) setDvdRemoteExpanded(false, animate = false)
    }

    private fun toggleMute() {
        if (muted) {
            muted = false
            val restoreVolume = lastNonZeroVolume.coerceIn(1, volumeSeek.max)
            volumeSeek.progress = restoreVolume
            mediaPlayer?.setVolume(restoreVolume)
            recordDiagnostic("Audio unmuted volume=$restoreVolume")
        } else {
            if (volumeSeek.progress > 0) lastNonZeroVolume = volumeSeek.progress
            muted = true
            mediaPlayer?.setVolume(0)
            recordDiagnostic("Audio muted savedVolume=$lastNonZeroVolume")
        }
        updateMuteButton()
    }

    private fun updateMuteButton() {
        if (!::volumeValue.isInitialized) return
        val muteButton = findViewById<Button>(R.id.volume_mute)
        muteButton.text = if (muted) "UNMUTE" else "MUTE"
        muteButton.contentDescription = if (muted) "Unmute audio" else "Mute audio"
        muteButton.tooltipText = muteButton.contentDescription
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUsbAttachIntent(intent)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (event.repeatCount == 0 && handleKeyboardShortcut(keyCode, event)) return true
        return super.onKeyDown(keyCode, event)
    }

    private fun handleKeyboardShortcut(keyCode: Int, event: KeyEvent): Boolean {
        if (playbackFullscreen) showFullscreenControls()
        return when {
            keyCode == KeyEvent.KEYCODE_O && event.isCtrlPressed -> { showOpenDvdOptions(); true }
            keyCode == KeyEvent.KEYCODE_SPACE || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { togglePlayback(); true }
            keyCode == KeyEvent.KEYCODE_S || keyCode == KeyEvent.KEYCODE_MEDIA_STOP -> { stopPlayback(); true }
            keyCode == KeyEvent.KEYCODE_N || keyCode == KeyEvent.KEYCODE_MEDIA_NEXT -> {
                sendDvdNavigation(DVD_NAV_NEXT, "Next chapter"); true
            }
            keyCode == KeyEvent.KEYCODE_P || keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                sendDvdNavigation(DVD_NAV_PREVIOUS, "Previous chapter"); true
            }
            keyCode == KeyEvent.KEYCODE_M -> { toggleMute(); true }
            keyCode == KeyEvent.KEYCODE_B -> { cycleAudioTrack(); true }
            keyCode == KeyEvent.KEYCODE_V -> { cycleSubtitleTrack(); true }
            keyCode == KeyEvent.KEYCODE_A -> { cycleAspectRatio(); true }
            keyCode == KeyEvent.KEYCODE_C -> { cycleCropRatio(); true }
            keyCode == KeyEvent.KEYCODE_DPAD_UP && event.isCtrlPressed -> { adjustVolumeBy(5); true }
            keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.isCtrlPressed -> { adjustVolumeBy(-5); true }
            keyCode == KeyEvent.KEYCODE_DPAD_UP -> { sendDvdNavigation(DVD_NAV_UP, "Up"); true }
            keyCode == KeyEvent.KEYCODE_DPAD_DOWN -> { sendDvdNavigation(DVD_NAV_DOWN, "Down"); true }
            keyCode == KeyEvent.KEYCODE_DPAD_LEFT -> {
                when {
                    event.isShiftPressed -> seekBy(-3_000L)
                    event.isAltPressed -> seekBy(-10_000L)
                    else -> sendDvdNavigation(DVD_NAV_LEFT, "Left")
                }
                true
            }
            keyCode == KeyEvent.KEYCODE_DPAD_RIGHT -> {
                when {
                    event.isShiftPressed -> seekBy(3_000L)
                    event.isAltPressed -> seekBy(10_000L)
                    else -> sendDvdNavigation(DVD_NAV_RIGHT, "Right")
                }
                true
            }
            keyCode == KeyEvent.KEYCODE_F || keyCode == KeyEvent.KEYCODE_F11 ||
                (keyCode == KeyEvent.KEYCODE_ENTER && event.isAltPressed) -> {
                setPlaybackFullscreen(!playbackFullscreen); true
            }
            keyCode == KeyEvent.KEYCODE_PLUS || keyCode == KeyEvent.KEYCODE_NUMPAD_ADD ||
                (keyCode == KeyEvent.KEYCODE_EQUALS && event.isShiftPressed) -> { changePlaybackRate(1); true }
            keyCode == KeyEvent.KEYCODE_MINUS || keyCode == KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> {
                changePlaybackRate(-1); true
            }
            keyCode == KeyEvent.KEYCODE_EQUALS && !event.isShiftPressed -> { setPlaybackRate(1.0f); true }
            (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_DPAD_CENTER) && mediaPlayer != null -> {
                sendDvdNavigation(DVD_NAV_SELECT, "Select"); true
            }
            keyCode == KeyEvent.KEYCODE_ESCAPE && playbackFullscreen -> { setPlaybackFullscreen(false); true }
            else -> false
        }
    }

    private fun adjustVolumeBy(delta: Int) {
        val previousVolume = volumeSeek.progress
        val nextVolume = (if (muted) 0 else previousVolume) + delta
        val volume = nextVolume.coerceIn(0, volumeSeek.max)
        volumeSeek.progress = volume
        if (volume == 0) {
            if (!muted && previousVolume > 0) lastNonZeroVolume = previousVolume
            muted = true
        } else {
            muted = false
            lastNonZeroVolume = volume
        }
        mediaPlayer?.setVolume(if (muted) 0 else volume)
        volumeValue.text = "$volume%"
        updateMuteButton()
        status.text = if (muted) "Audio muted." else "Volume $volume%."
    }

    private fun changePlaybackRate(direction: Int) {
        val player = mediaPlayer ?: return
        val rateSteps = floatArrayOf(0.25f, 0.5f, 0.67f, 0.8f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f, 4.0f)
        val currentIndex = rateSteps.indices.minByOrNull { kotlin.math.abs(rateSteps[it] - player.rate) } ?: 4
        val nextIndex = (currentIndex + direction).coerceIn(0, rateSteps.lastIndex)
        setPlaybackRate(rateSteps[nextIndex])
    }

    private fun setPlaybackRate(rate: Float) {
        val player = mediaPlayer ?: return
        try {
            player.rate = rate
            status.text = if (rate == 1.0f) "Playback speed reset to normal." else "Playback speed ${rate}x."
        } catch (error: Exception) {
            status.text = "Could not change playback speed."
            recordDiagnostic("Playback speed change failed rate=$rate: ${exceptionDetails(error)}")
        }
    }

    private fun cycleAudioTrack() {
        val player = mediaPlayer ?: return
        val tracks = player.audioTracks.orEmpty()
        if (tracks.isEmpty()) {
            status.text = "No audio tracks are available."
            return
        }
        val currentIndex = tracks.indexOfFirst { it.id == player.audioTrack }
        val nextTrack = tracks[if (currentIndex < 0) 0 else (currentIndex + 1) % tracks.size]
        if (player.setAudioTrack(nextTrack.id)) status.text = "Audio track: ${nextTrack.name}"
    }

    private fun cycleSubtitleTrack() {
        val player = mediaPlayer ?: return
        val tracks = player.spuTracks.orEmpty()
        val trackIds = tracks.map { it.id }.distinct().toMutableList()
        if (-1 !in trackIds) trackIds.add(0, -1)
        if (trackIds.size <= 1) {
            status.text = "No subtitle tracks are available."
            return
        }
        val currentIndex = trackIds.indexOf(player.spuTrack)
        val nextId = trackIds[if (currentIndex < 0) 0 else (currentIndex + 1) % trackIds.size]
        if (player.setSpuTrack(nextId)) {
            val nextTrack = tracks.firstOrNull { it.id == nextId }
            status.text = if (nextId == -1) "Subtitles disabled." else "Subtitle track: ${nextTrack?.name ?: nextId}"
        }
    }

    private fun cycleAspectRatio() {
        val player = mediaPlayer ?: run {
            status.text = "Open a DVD before changing its aspect ratio."
            return
        }
        val aspectRatios = listOf<String?>(null, "1:1", "4:3", "16:9", "16:10", "2.21:1", "2.35:1", "2.39:1", "5:4")
        try {
            val current = player.aspectRatio?.takeIf { it.isNotBlank() }
            val currentIndex = aspectRatios.indexOf(current)
            val nextRatio = aspectRatios[(currentIndex + 1) % aspectRatios.size]
            player.setAspectRatio(nextRatio)
            status.text = "Aspect ratio: ${nextRatio ?: "Default"}."
            recordDiagnostic("Aspect ratio changed to=${nextRatio ?: "default"}")
        } catch (error: Exception) {
            status.text = "Could not change the aspect ratio."
            recordDiagnostic("Aspect ratio change failed: ${exceptionDetails(error)}")
        }
    }

    private fun cycleCropRatio() {
        val player = mediaPlayer ?: run {
            status.text = "Open a DVD before changing its crop ratio."
            return
        }
        val cropRatios = listOf<String?>(null, "16:10", "16:9", "1.85:1", "2.21:1", "2.35:1", "2.39:1", "5:3", "4:3", "5:4", "1:1")
        cropRatioIndex = (cropRatioIndex + 1) % cropRatios.size
        val cropRatio = cropRatios[cropRatioIndex]
        try {
            if (DvdNavigation.nativeSetCropGeometry(player.instance, cropRatio)) {
                status.text = "Crop ratio: ${cropRatio ?: "Default"}."
                recordDiagnostic("Crop ratio changed to=${cropRatio ?: "default"}")
            } else {
                status.text = "VLC could not change the crop ratio."
                recordDiagnostic("Crop ratio change failed: LibVLC crop API unavailable")
            }
        } catch (error: Exception) {
            status.text = "Could not change the crop ratio."
            recordDiagnostic("Crop ratio change failed: ${exceptionDetails(error)}")
        }
    }

    private fun handleUsbAttachIntent(intent: Intent) {
        if (intent.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        } ?: run {
            recordDiagnostic("USB attach intent contained no device")
            return
        }
        recordDiagnostic("USB attach intent device=${usbDeviceDescription(device)} hasPermission=${usbManager.hasPermission(device)}")
        requestUsbPermission(device, waitForDisc = true)
    }

    private fun showOpenDvdOptions() {
        val usbDevices = usbManager.deviceList.values.filter { device -> findMassStorageInterface(device) != null }
        logUsbDevices("Open DVD pressed")
        when (usbDevices.size) {
            0 -> {
                val message = "No USB DVD drive visible to Android. Check ChromeOS USB sharing."
                status.text = message
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                recordDiagnostic("Open DVD found no visible USB mass-storage device")
                return
            }
            1 -> {
                recordDiagnostic("Open DVD auto-selected the only USB drive: ${usbDeviceDescription(usbDevices[0])}")
                requestUsbPermission(usbDevices[0])
                return
            }
        }
        val labels = usbDevices.map { "Play DVD from USB drive: ${usbDeviceDescription(it)}" }
        AlertDialog.Builder(this)
            .setTitle("Open DVD")
            .setItems(labels.toTypedArray()) { _, which ->
                requestUsbPermission(usbDevices[which])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Android reports when a USB drive connects, but not when its tray gets a disc. */
    private fun startAutomaticDiscDetection() {
        val devices = usbManager.deviceList.values.filter { findMassStorageInterface(it) != null }
        when (devices.size) {
            0 -> Unit
            1 -> {
                recordDiagnostic("Automatic DVD detection selected the only USB mass-storage device: ${usbDeviceDescription(devices[0])}")
                requestUsbPermission(devices[0], waitForDisc = true)
            }
            else -> {
                recordDiagnostic("Automatic DVD detection found ${devices.size} mass-storage devices; asking which drive to monitor")
                val labels = devices.map { "Monitor for DVDs: ${usbDeviceDescription(it)}" }
                AlertDialog.Builder(this)
                    .setTitle("Select DVD drive")
                    .setItems(labels.toTypedArray()) { _, which ->
                        requestUsbPermission(devices[which], waitForDisc = true)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    private fun stopUsbDiscMonitor() {
        usbDiscMonitorGeneration++
        usbDiscMonitorThread?.interrupt()
        usbDiscMonitorThread = null
    }

    private fun startUsbDiscMonitor(device: UsbDevice) {
        stopUsbDiscMonitor()
        val generation = usbDiscMonitorGeneration
        recordDiagnostic("Automatic DVD detection started device=${usbDeviceDescription(device)} pollIntervalMs=1500")
        status.text = "Waiting for a DVD to be inserted into ${device.productName ?: "the USB drive"}…"
        val monitor = Thread({
            var drive: UsbMassStorageDrive? = null
            var waitingLogged = false
            var lastTransportErrorLogMs = 0L
            try {
                val monitorDrive = UsbMassStorageDrive(this, device)
                drive = monitorDrive
                val inquiry = monitorDrive.inquiry()
                val peripheralType = inquiry.firstOrNull()?.toInt()?.and(0x1f)
                val inquiryText = if (inquiry.size >= 36) {
                    String(inquiry, 8, 28, Charsets.US_ASCII).trim()
                } else "<short INQUIRY response: ${inquiry.size} bytes>"
                if (peripheralType != 5) {
                    recordDiagnostic("Automatic DVD detection stopped: USB device peripheralType=$peripheralType inquiry='$inquiryText' is not an optical drive")
                    runOnUiThread {
                        if (generation == usbDiscMonitorGeneration) {
                            status.text = "The selected USB device is not reporting itself as a DVD drive."
                        }
                    }
                    return@Thread
                }
                recordDiagnostic("Automatic DVD detection monitoring optical drive inquiry='$inquiryText'")
                while (generation == usbDiscMonitorGeneration && !Thread.currentThread().isInterrupted) {
                    try {
                        val readiness = monitorDrive.testUnitReady()
                        recordDiagnostic("Automatic DVD detection found media ready device=${usbDeviceDescription(device)} result='$readiness'")
                        monitorDrive.close()
                        drive = null
                        runOnUiThread {
                            if (generation == usbDiscMonitorGeneration && mediaPlayer == null && !isFinishing) {
                                recordDiagnostic("Automatically opening and starting the inserted DVD")
                                status.text = "DVD detected. Starting playback…"
                                probeUsbDvd(device)
                            }
                        }
                        return@Thread
                    } catch (error: IOException) {
                        val noMedium = error.message.orEmpty().contains("ASC=0x3a", ignoreCase = true)
                        val now = SystemClock.elapsedRealtime()
                        if (!noMedium && now - lastTransportErrorLogMs >= 15_000L) {
                            recordDiagnostic("Automatic DVD detection TEST UNIT READY error: ${exceptionDetails(error)}")
                            lastTransportErrorLogMs = now
                        }
                        if (!waitingLogged) {
                            waitingLogged = true
                            recordDiagnostic("Automatic DVD detection is waiting for media (TEST UNIT READY reports no medium or not ready)")
                        }
                    }
                    try {
                        Thread.sleep(1_500L)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                }
            } catch (error: Exception) {
                if (generation == usbDiscMonitorGeneration) {
                    recordDiagnostic("Automatic DVD detection failed for ${usbDeviceDescription(device)}: ${exceptionDetails(error)}")
                    runOnUiThread {
                        if (generation == usbDiscMonitorGeneration) {
                            status.text = "Could not monitor the DVD drive: ${error.message ?: error.javaClass.simpleName}. Use Open DVD to retry."
                        }
                    }
                }
            } finally {
                try { drive?.close() } catch (_: Exception) { }
                if (generation == usbDiscMonitorGeneration) usbDiscMonitorThread = null
            }
        }, "dvd-disc-insertion-monitor")
        monitor.isDaemon = true
        usbDiscMonitorThread = monitor
        monitor.start()
    }

    private fun logUsbDevices(reason: String) {
        val devices = usbManager.deviceList.values
        recordDiagnostic("USB scan reason=$reason deviceCount=${devices.size}")
        if (devices.isEmpty()) recordDiagnostic("USB scan found no devices visible to Android; ChromeOS may not have passed the drive through")
        devices.forEach { device ->
            val interfaces = (0 until device.interfaceCount).map { index ->
                val intf = device.getInterface(index)
                "if${intf.id}:class=${intf.interfaceClass}/subclass=${intf.interfaceSubclass}/protocol=${intf.interfaceProtocol}/endpoints=${intf.endpointCount}"
            }
            recordDiagnostic("USB device ${usbDeviceDescription(device)} class=${device.deviceClass}/subclass=${device.deviceSubclass}/protocol=${device.deviceProtocol} interfaces=$interfaces massStorage=${findMassStorageInterface(device) != null} hasPermission=${usbManager.hasPermission(device)}")
        }
    }

    private fun usbDeviceDescription(device: UsbDevice): String =
        "${device.manufacturerName ?: "USB"} ${device.productName ?: "device"} (VID=${device.vendorId.toString(16)} PID=${device.productId.toString(16)})"

    private fun findMassStorageInterface(device: UsbDevice) = UsbMassStorageDrive.findMassStorageInterface(device)

    private fun requestUsbPermission(device: UsbDevice, waitForDisc: Boolean = false) {
        stopUsbDiscMonitor()
        pendingUsbDevice = device
        pendingUsbWaitForDisc = waitForDisc
        if (usbManager.hasPermission(device)) {
            pendingUsbDevice = null
            pendingUsbWaitForDisc = false
            if (waitForDisc) startUsbDiscMonitor(device) else probeUsbDvd(device)
            return
        }
        val pendingIntent = PendingIntent.getBroadcast(
            this,
            device.deviceId,
            Intent(usbPermissionAction).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        recordDiagnostic("Requesting direct USB permission for ${usbDeviceDescription(device)}")
        status.text = "Requesting access to ${device.productName ?: "USB DVD drive"}…"
        usbManager.requestPermission(device, pendingIntent)
    }

    private fun probeUsbDvd(device: UsbDevice) {
        releasePlayer()
        findViewById<Button>(R.id.play_pause).isEnabled = false
        status.text = "Connecting to the USB DVD drive…"
        Thread {
            try {
                val drive = UsbMassStorageDrive(this, device)
                var retainDriveForVlc = false
                var rawDiscSession = 0L
                try {
                    recordDiagnostic("USB mass-storage interface claimed device=${usbDeviceDescription(device)}")
                    val inquiry = drive.inquiry()
                    drive.lastTransportRecoveryDiagnostic()?.let(::recordDiagnostic)
                    val inquiryText = if (inquiry.isNotEmpty()) String(inquiry, 8, minOf(28, inquiry.size - 8), Charsets.US_ASCII).trim() else "<empty>"
                    recordDiagnostic(drive.testUnitReady())
                    drive.lastTransportRecoveryDiagnostic()?.let(::recordDiagnostic)
                    val blockCount = drive.readCapacityBlocks()
                    val discBytes = blockCount * UsbMassStorageDrive.DVD_SECTOR_SIZE
                    recordDiagnostic("USB SCSI probe result vendorProduct='$inquiryText' capacityBlocks=$blockCount blockSize=${UsbMassStorageDrive.DVD_SECTOR_SIZE} approxBytes=$discBytes")
                    // libdvdcss stores keys in a per-disc subdirectory. Keep
                    // successfully recovered title keys across opens so the
                    // same encrypted disc does not repeat slow key attacks.
                    val cssCache = File(cacheDir, "dvdcss")
                    val cssCacheRootReused = cssCache.isDirectory
                    if (!cssCacheRootReused && !cssCache.mkdirs()) throw IOException("Could not create the DVD CSS cache")
                    if (!DvdNavigation.configureCss(cssCache.absolutePath)) {
                        throw IOException("Bundled LibVLC CSS stream support is unavailable")
                    }
                    recordDiagnostic("Configured upstream libdvdcss stream support for the raw seekable USB media cache=${cssCache.absolutePath} cacheRootReused=$cssCacheRootReused")

                    recordDiagnostic("Starting DVD CSS host/drive authentication")
                    val cssAuthentication = try {
                        drive.authenticateCss()
                    } catch (error: IOException) {
                        drive.lastTransportRecoveryDiagnostic()?.let(::recordDiagnostic)
                        "Direct USB CSS authentication unavailable: ${error.message}. Continuing with VLC's upstream libdvdcss stream reader; unencrypted discs need no CSS keys."
                    }
                    recordDiagnostic(cssAuthentication)

                    val availableBytes = StatFs(cacheDir.absolutePath).availableBytes
                    val cssCacheDirectory = File(cacheDir, "dvdcss")
                    if (!cssCacheDirectory.mkdirs() && !cssCacheDirectory.isDirectory) error("Could not create DVD CSS cache")
                    if (!DvdNavigation.configureCss(cssCacheDirectory.absolutePath)) {
                        error("VLC's DVD CSS stream support could not be loaded")
                    }
                    recordDiagnostic("Direct USB CSS stream configured method=title cache=${cssCacheDirectory.absolutePath}")
                    val cacheRoot = File(cacheDir, "dvd-usb")
                    val oldCacheDeleted = cacheRoot.deleteRecursively()
                    val videoTsCache = File(cacheRoot, "VIDEO_TS")
                    if (!videoTsCache.mkdirs()) error("Could not create DVD staging folder")
                    recordDiagnostic("Direct DVD staging started device=${usbDeviceDescription(device)} capacityBlocks=$blockCount destination=${videoTsCache.absolutePath} oldCacheDeleted=$oldCacheDeleted")
                    runOnUiThread {
                        findViewById<TextView>(R.id.video_title).text = "USB DVD drive detected"
                        findViewById<TextView>(R.id.video_hint).text = "Reading DVD navigation and VOB sectors directly from the drive…"
                        contents.text = "Drive: $inquiryText\nDisc sectors: $blockCount\nFree app storage: ${availableBytes / (1024 * 1024)} MiB"
                        status.text = "Reading DVD navigation files; video will stream from USB…"
                    }
                    val activePhase = AtomicReference("Entering native DVD staging")
                    val heartbeat = Thread {
                        while (!Thread.currentThread().isInterrupted) {
                            try { Thread.sleep(10_000) } catch (_: InterruptedException) { return@Thread }
                            recordDiagnostic("USB/DVD staging still active phase='${activePhase.get()}'")
                        }
                    }.apply { name = "dvd-staging-watchdog"; isDaemon = true; start() }
                    val result = try {
                        DvdNavigation.stageUsbDvd(drive, videoTsCache.absolutePath, object : DvdCopyProgressListener {
                            override fun onDvdCopyPhase(phase: String) {
                                activePhase.set(phase)
                                recordDiagnostic("Native DVD stage: $phase")
                                runOnUiThread { status.text = "$phase (still working)" }
                            }

                            override fun onDvdCopyProgress(fileName: String, copiedBytes: Long, totalBytes: Long) {
                                this@MainActivity.onDvdCopyProgress(fileName, copiedBytes, totalBytes)
                            }
                        }, blockCount)
                    } finally {
                        heartbeat.interrupt()
                    }
                    val staged = videoTsCache.listFiles()?.sortedBy { it.name } ?: emptyList()
                    recordDiagnostic("Direct DVD staging complete result=$result files=${staged.joinToString { "${it.name}:${it.length()}B" }}")
                    rawDiscSession = DvdNavigation.nativeOpenRawDiscSession(drive, blockCount)
                    if (rawDiscSession == 0L) throw IOException("Could not open the seekable raw USB DVD stream")
                    recordDiagnostic("Persistent raw USB DVD stream opened session=$rawDiscSession blocks=$blockCount; VLC's upstream dvdnav demux will handle menus and playback")
                    runOnUiThread {
                        activeUsbDrive = drive
                        activeRawDiscSession = rawDiscSession
                        findViewById<Button>(R.id.eject_dvd).isEnabled = true
                        findViewById<TextView>(R.id.video_title).text = "DVD ready"
                        findViewById<TextView>(R.id.video_hint).text = "DVD navigation and title playback read directly from the USB drive."
                        contents.text = staged.joinToString("\n") { file ->
                            if (rawDiscSession != 0L && file.extension.equals("vob", true)) {
                                "${file.name} (seekable USB stream)"
                            } else "${file.name} (${file.length() / (1024 * 1024)} MiB; staged)"
                        }
                        findViewById<Button>(R.id.play_pause).isEnabled = true
                        findViewById<Button>(R.id.next).isEnabled = true
                        findViewById<Button>(R.id.previous).isEnabled = true
                        findViewById<Button>(R.id.disc_menu).isEnabled = true
                        setDvdNavigationEnabled(true)
                        openDvdInVlc(cacheRoot, rawDiscSession)
                    }
                    retainDriveForVlc = true
                } finally {
                    if (!retainDriveForVlc) {
                        if (rawDiscSession != 0L) DvdNavigation.nativeCloseRawDiscSession(rawDiscSession)
                        drive.close()
                    }
                }
            } catch (error: Exception) {
                recordDiagnostic("Direct USB DVD preparation failed device=${usbDeviceDescription(device)}: ${exceptionDetails(error)}")
                runOnUiThread {
                    findViewById<Button>(R.id.play_pause).isEnabled = false
                    status.text = "Could not prepare DVD from USB: ${error.message ?: error.javaClass.simpleName}. Copy Diagnostics for details."
                }
            }
        }.start()
    }

    private fun installLiveVobProxies(
        drive: UsbMassStorageDrive,
        videoTsFolder: File,
        capacityBlocks: Long,
    ): Triple<List<ParcelFileDescriptor>, List<UsbVobProxyCallback>, Map<String, Long>> {
        val storageManager = getSystemService(Context.STORAGE_SERVICE) as StorageManager
        val descriptors = mutableListOf<ParcelFileDescriptor>()
        val callbacks = mutableListOf<UsbVobProxyCallback>()
        val sizes = linkedMapOf<String, Long>()
        val vobFiles = videoTsFolder.listFiles()?.filter { file ->
            file.extension.equals("vob", ignoreCase = true) &&
                !file.name.equals("VIDEO_TS.VOB", ignoreCase = true) &&
                !Regex("^VTS_\\d{2}_0\\.VOB$", RegexOption.IGNORE_CASE).matches(file.name)
        }.orEmpty()
        if (vobFiles.isEmpty()) throw IOException("DVD navigation did not report any title VOB streams")
        try {
            for (file in vobFiles) {
                val match = Regex("^VTS_(\\d{2})_(\\d+)\\.VOB$", RegexOption.IGNORE_CASE).matchEntire(file.name)
                    ?: throw IOException("Unrecognized DVD title VOB stream name ${file.name}")
                val title = match.groupValues[1].toInt()
                val partNumber = match.groupValues[2].toInt()
                val part = partNumber - 1
                val menuVob = false
                val nativeHandle = DvdNavigation.nativeOpenUsbVob(drive, capacityBlocks, title, menuVob, part)
                if (nativeHandle == 0L) throw IOException("Could not open ${file.name} for live USB reading")
                val size = try {
                    DvdNavigation.nativeUsbVobSize(nativeHandle)
                } catch (error: Exception) {
                    DvdNavigation.nativeCloseUsbVob(nativeHandle)
                    throw error
                }
                if (size <= 0) {
                    DvdNavigation.nativeCloseUsbVob(nativeHandle)
                    throw IOException("${file.name} has invalid live stream size $size")
                }
                val callback = UsbVobProxyCallback(file.name, nativeHandle, size) { detail -> recordDiagnostic(detail) }
                val descriptor = try {
                    storageManager.openProxyFileDescriptor(
                        ParcelFileDescriptor.MODE_READ_ONLY,
                        callback,
                        Handler(usbProxyThread.looper),
                    )
                } catch (error: Exception) {
                    callback.closeNow()
                    throw error
                }
                callbacks.add(callback)
                descriptors.add(descriptor)
                if (!file.delete()) throw IOException("Could not replace ${file.name} with its live USB stream")
                try {
                    Os.symlink("/proc/self/fd/${descriptor.fd}", file.absolutePath)
                } catch (error: Exception) {
                    throw IOException("Could not attach live USB stream for ${file.name}: ${error.message}", error)
                }
                recordDiagnostic("VOB path open probe name=${file.name} ${DvdNavigation.nativeProbeVobPath(file.absolutePath, descriptor.fd)}")
                sizes[file.name] = size
                recordDiagnostic("VOB proxy installed name=${file.name} size=$size fd=${descriptor.fd}")
            }
            return Triple(descriptors, callbacks, sizes)
        } catch (error: Exception) {
            callbacks.forEach { it.closeNow() }
            descriptors.forEach { descriptor -> try { descriptor.close() } catch (_: Exception) { } }
            throw error
        }
    }

    override fun onDvdCopyProgress(fileName: String, copiedBytes: Long, totalBytes: Long) {
        val percent = if (totalBytes > 0) (copiedBytes * 100 / totalBytes).toInt() else 0
        recordDiagnostic("Native DVD copy progress file=$fileName copied=$copiedBytes total=$totalBytes percent=$percent")
        runOnUiThread { status.text = "Reading $fileName: $percent%" }
    }

    override fun onDvdCopyPhase(phase: String) {
        recordDiagnostic("Native DVD stage: $phase")
        runOnUiThread { status.text = "$phase (still working)" }
    }

    private fun inspectDvd(uri: Uri) {
        selectedTreeUri = uri
            recordDiagnostic("SAF tree selected authority=${uri.authority}; document URI omitted")
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            recordDiagnostic("Persistable read permission granted for authority=${uri.authority}")
        } catch (error: SecurityException) {
            recordDiagnostic("Persistable read permission unavailable: ${exceptionDetails(error)}")
        }
        val selected = try { DocumentFile.fromTreeUri(this, uri) }
        catch (error: SecurityException) { showStorageDenied(error); return }
        if (selected == null) { status.text = "Could not open the selected folder."; return }
        val files = try {
            val rootFiles = selected.listFiles()
            val videoTs = rootFiles.firstOrNull { it.isDirectory && it.name.equals("VIDEO_TS", true) } ?: selected
            selectedVideoTs = videoTs
            recordDiagnostic("DVD folder resolved canRead=${videoTs.canRead()} rootChildren=${rootFiles.size}; folder labels and URIs omitted")
            videoTs.listFiles().sortedBy { it.name?.lowercase(Locale.ROOT) }
        } catch (error: SecurityException) { showStorageDenied(error); return }
        catch (error: IllegalStateException) { showStorageUnavailable(error); return }
        val dvdFiles = files.filter {
            val name = it.name?.uppercase(Locale.ROOT) ?: ""
            name.endsWith(".IFO") || name.endsWith(".BUP") || name.endsWith(".VOB")
        }
        this.dvdFiles = dvdFiles
        dvdFiles.forEach { file ->
            val extension = file.name?.substringAfterLast('.', "unknown")?.uppercase(Locale.ROOT) ?: "unknown"
            recordDiagnostic("SAF DVD file type=$extension authority=${file.uri.authority} canRead=${file.canRead()} reportedLength=${file.length()}")
        }
        titleVobs = chooseMainTitleVobs(dvdFiles)
        val hasVideoManager = dvdFiles.any { it.name.equals("VIDEO_TS.IFO", true) }
        findViewById<TextView>(R.id.video_title).text = if (hasVideoManager) "DVD folder selected" else "DVD folder not recognized"
        findViewById<TextView>(R.id.video_hint).text = if (hasVideoManager) "VLC DVD playback, menu, and CSS handling are ready to test." else "Select the disc root or its VIDEO_TS folder."
        status.text = if (hasVideoManager) "DVD folder found. ${dvdFiles.size} DVD files are visible to the app." else "Folder opened, but VIDEO_TS.IFO was not found. Select the disc root or VIDEO_TS folder."
        contents.text = if (dvdFiles.isEmpty()) "No .IFO, .BUP, or .VOB files are visible. This may indicate a ChromeOS USB access limitation."
        else dvdFiles.joinToString("\n") { file ->
            val size = file.length().takeIf { it > 0 }?.let { " (${it / (1024 * 1024)} MiB)" } ?: ""
            "${file.name}$size"
        }
        findViewById<Button>(R.id.play_pause).isEnabled = titleVobs.isNotEmpty()
        findViewById<Button>(R.id.next).isEnabled = hasVideoManager
        findViewById<Button>(R.id.previous).isEnabled = hasVideoManager
        findViewById<Button>(R.id.disc_menu).isEnabled = hasVideoManager
        setDvdNavigationEnabled(hasVideoManager)
        titleVobs.firstOrNull()?.let { findViewById<TextView>(R.id.video_hint).text = "Ready to open the DVD with VLC's MPEG-2 and CSS support." }

        val firstVob = titleVobs.firstOrNull() ?: dvdFiles.firstOrNull { it.name?.endsWith(".VOB", true) == true } ?: return
        status.append(" Checking title VOB access…")
        Thread {
            val result = inspectFirstVobSector(firstVob)
            runOnUiThread {
                titleSectorCheck = result
                recordDiagnostic("VOB sector inspection file=${firstVob.name} result=$result")
                if (mediaPlayer == null) status.text = when (result) {
                    SectorCheck.Encrypted -> "Title VOB is readable and marked CSS scrambled. VLC will try DVD-level CSS handling during playback."
                    SectorCheck.Clear -> "Title VOB is readable. VLC's DVD navigation and software decoding are ready to test."
                    SectorCheck.Refused -> "The provider refused to read the title VOB sector. VLC may also be unable to seek this source."
                    SectorCheck.ShortRead -> "The title VOB did not provide a full sector; playback may not work with this provider."
                }
            }
        }.start()
    }

    private fun showStorageDenied(error: SecurityException) {
        recordDiagnostic("Storage permission failure: ${exceptionDetails(error)}")
        titleVobs = emptyList(); contents.text = ""
        status.text = "ChromeOS denied access (${error.javaClass.simpleName}). Enable Android access in Chromebook Settings > System preferences > Storage management > External storage preferences, reconnect the drive, and choose it again."
    }

    private fun showStorageUnavailable(error: IllegalStateException) {
        recordDiagnostic("External storage unavailable: ${exceptionDetails(error)}")
        titleVobs = emptyList(); contents.text = ""
        status.text = "The external drive is unavailable (${error.javaClass.simpleName}). Reconnect it and check Chromebook External storage preferences."
    }

    private fun chooseMainTitleVobs(files: List<DocumentFile>): List<DocumentFile> {
        val first = files.firstOrNull { it.name?.uppercase(Locale.ROOT)?.matches(Regex("VTS_\\d{2}_1\\.VOB")) == true } ?: return emptyList()
        val prefix = first.name!!.substring(0, 6)
        return files.filter { file ->
            val name = file.name?.uppercase(Locale.ROOT) ?: ""
            name.startsWith("${prefix}_") && name.endsWith(".VOB") && name.substringAfterLast('_').removeSuffix(".VOB").toIntOrNull()?.let { it > 0 } == true
        }.sortedBy { it.name?.substringAfterLast('_')?.removeSuffix(".VOB")?.toIntOrNull() ?: Int.MAX_VALUE }
    }

    private fun togglePlayback() {
        val player = mediaPlayer
        if (player?.isPlaying == true) {
            recordDiagnostic("User paused playback")
            player.pause(); findViewById<Button>(R.id.play_pause).text = "▶ Play"; status.text = "Paused."
        } else if (player != null) {
            recordDiagnostic("User resumed playback")
            player.play(); findViewById<Button>(R.id.play_pause).text = "⏸ Pause"
        } else playDvd()
        updatePlaybackControls()
    }

    private fun stopPlayback() {
        val player = mediaPlayer ?: return
        recordDiagnostic("User stopped playback")
        player.stop()
        findViewById<Button>(R.id.play_pause).text = "▶"
        showStoppedPlaybackPlaceholder()
        status.text = "Playback stopped. Press Play to start again."
        updatePlaybackControls()
    }

    private fun ejectDvd() {
        val drive = activeUsbDrive
        if (drive == null) {
            status.text = "No USB DVD drive is open."
            return
        }
        recordDiagnostic("User requested stop and eject for device=${usbDeviceDescription(drive.device)}")
        findViewById<Button>(R.id.open_dvd).isEnabled = false
        findViewById<Button>(R.id.eject_dvd).isEnabled = false
        releasePlayer(closeUsbDrive = false)
        showStoppedPlaybackPlaceholder()
        findViewById<TextView>(R.id.video_title).text = "DVD ejected"
        findViewById<TextView>(R.id.video_hint).text = "Insert another disc to start playback automatically."
        status.text = "Playback stopped. Ejecting the DVD…"
        Thread({
            var ejectFailure: String? = null
            try {
                val result = drive.ejectMedium()
                recordDiagnostic("DVD eject command completed device=${usbDeviceDescription(drive.device)} result=$result")
            } catch (error: Exception) {
                ejectFailure = exceptionDetails(error)
                recordDiagnostic("DVD eject command failed device=${usbDeviceDescription(drive.device)}: $ejectFailure")
            } finally {
                try {
                    drive.close()
                } catch (error: Exception) {
                    recordDiagnostic("Could not close USB connection after eject: ${exceptionDetails(error)}")
                }
            }
            runOnUiThread {
                if (activeUsbDrive === drive) activeUsbDrive = null
                findViewById<Button>(R.id.open_dvd).isEnabled = true
                findViewById<Button>(R.id.eject_dvd).isEnabled = false
                status.text = if (ejectFailure == null) {
                    "DVD ejected. Insert another disc to start it automatically."
                } else {
                    "Playback stopped, but the drive could not eject the DVD: $ejectFailure"
                }
                Toast.makeText(
                    this@MainActivity,
                    if (ejectFailure == null) "DVD ejected." else "The drive could not eject the DVD.",
                    Toast.LENGTH_SHORT,
                ).show()
                if (ejectFailure == null) startUsbDiscMonitor(drive.device)
            }
        }, "dvd-drive-eject").start()
    }

    private fun showStoppedPlaybackPlaceholder() {
        videoSurface.visibility = View.GONE
        videoPlaceholder.visibility = View.VISIBLE
        findViewById<TextView>(R.id.video_title).text = "Playback stopped"
        findViewById<TextView>(R.id.video_hint).text = "Press Play to start this DVD again."
        dvdHighlight.showArea(null)
    }

    private fun seekBy(offsetMs: Long) {
        val player = mediaPlayer ?: return
        val length = player.length
        if (length <= 0 || !player.isSeekable) return
        val destination = (player.time + offsetMs).coerceIn(0L, length)
        try {
            player.time = destination
            val seconds = kotlin.math.abs(offsetMs / 1_000L)
            val duration = if (seconds % 60L == 0L) {
                val minutes = seconds / 60L
                "$minutes ${if (minutes == 1L) "minute" else "minutes"}"
            } else {
                "$seconds ${if (seconds == 1L) "second" else "seconds"}"
            }
            status.text = "Skipped ${if (offsetMs < 0) "back" else "forward"} $duration."
        } catch (error: Exception) {
            status.text = "This DVD position cannot be reached."
            recordDiagnostic("Relative seek failed destinationMs=$destination: ${exceptionDetails(error)}")
        }
    }

    private fun updatePlaybackControls() {
        if (!::playbackSeek.isInitialized) return
        val player = mediaPlayer
        val dvdMenuActive = isDvdMenuActive(player)
        findViewById<View>(R.id.playback_timeline).visibility = if (dvdMenuActive) View.GONE else View.VISIBLE
        val length = player?.length ?: 0L
        val time = player?.time?.coerceAtLeast(0L) ?: 0L
        playbackDuration.text = if (length > 0) formatPlaybackTime(length) else "--:--"
        playbackSeek.isEnabled = !dvdMenuActive && player != null && length > 0 && player.isSeekable
        findViewById<Button>(R.id.skip_back).isEnabled = playbackSeek.isEnabled
        findViewById<Button>(R.id.skip_forward).isEnabled = playbackSeek.isEnabled
        findViewById<Button>(R.id.stop).isEnabled = player != null
        if (!userSeekingPlayback) {
            playbackElapsed.text = formatPlaybackTime(time)
            playbackSeek.progress = if (length > 0) ((time.coerceAtMost(length) * playbackSeek.max) / length).toInt() else 0
        }
        if (player != null) {
            if (!muted) {
                val currentVolume = player.volume.coerceIn(0, volumeSeek.max)
                if (currentVolume > 0) {
                    lastNonZeroVolume = currentVolume
                    if (!volumeSeek.isPressed) volumeSeek.progress = currentVolume
                } else {
                    muted = true
                }
            }
            volumeValue.text = "${volumeSeek.progress}%"
            updateMuteButton()
            findViewById<Button>(R.id.play_pause).text = if (player.isPlaying) "Ⅱ" else "▶"
        }
    }

    private fun formatPlaybackTime(milliseconds: Long): String {
        val totalSeconds = milliseconds.coerceAtLeast(0L) / 1_000L
        val hours = totalSeconds / 3_600L
        val minutes = (totalSeconds / 60L) % 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0) String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
        else String.format(Locale.ROOT, "%02d:%02d", totalSeconds / 60L, seconds)
    }

    private fun setPlaybackFullscreen(enabled: Boolean) {
        if (playbackFullscreen == enabled) return
        playbackFullscreen = enabled
        if (enabled) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        val outerPadding = if (enabled) 0 else (8f * resources.displayMetrics.density + 0.5f).toInt()
        mainRoot.setPadding(outerPadding, outerPadding, outerPadding, outerPadding)
        mainRoot.setBackgroundColor(
            if (enabled) android.graphics.Color.BLACK else android.graphics.Color.rgb(17, 19, 21),
        )
        findViewById<View>(R.id.player_header).visibility = if (enabled) View.GONE else View.VISIBLE
        updateDebugFeaturesUi()
        findViewById<Button>(R.id.fullscreen).text = "⛶"
        window.decorView.systemUiVisibility = if (enabled) {
            (View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
        } else originalSystemUiVisibility
        if (enabled) {
            (controlPanel.parent as? ViewGroup)?.removeView(controlPanel)
            controlPanel.setBackgroundColor(0xe6191b20.toInt())
            controlPanel.elevation = 12 * resources.displayMetrics.density
            videoContainer.addView(
                controlPanel,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM),
            )
            showFullscreenControls()
        } else {
            fullscreenUiHandler.removeCallbacks(hideFullscreenControls)
            (controlPanel.parent as? ViewGroup)?.removeView(controlPanel)
            controlPanel.visibility = View.VISIBLE
            controlPanel.alpha = 1f
            controlPanel.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            controlPanel.elevation = 0f
            val insertAt = (mainRoot.indexOfChild(videoContainer) + 1).coerceAtLeast(0)
            mainRoot.addView(controlPanel, insertAt)
        }
    }

    private fun installFullscreenHoverHandlers() {
        val hoverListener = View.OnHoverListener { view, event ->
            if (playbackFullscreen) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                        val bottomZone = 88 * resources.displayMetrics.density
                        if (isInsideControlPanel(view) || event.y >= view.height - bottomZone) showFullscreenControls()
                        else scheduleFullscreenControlsHide()
                    }
                    MotionEvent.ACTION_HOVER_EXIT -> scheduleFullscreenControlsHide()
                }
            }
            false
        }
        videoContainer.setOnHoverListener(hoverListener)
        videoSurface.setOnHoverListener(hoverListener)
        setHoverListenerRecursively(controlPanel, hoverListener)
        setHoverListenerRecursively(dvdRemotePanel, hoverListener)
    }

    private fun installDvdPointerInput() {
        dvdHighlight.isClickable = true
        dvdHighlight.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    forwardDvdPointerEvent(MotionEvent.ACTION_DOWN, event.x, event.y)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    forwardDvdPointerEvent(MotionEvent.ACTION_UP, event.x, event.y)
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    forwardDvdPointerEvent(MotionEvent.ACTION_CANCEL, event.x, event.y)
                    true
                }
                else -> false
            }
        }
        dvdHighlight.setOnHoverListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                    if (playbackFullscreen) {
                        val bottomZone = 88 * resources.displayMetrics.density
                        if (event.y >= dvdHighlight.height - bottomZone) showFullscreenControls()
                        else scheduleFullscreenControlsHide()
                    }
                    forwardDvdPointerEvent(MotionEvent.ACTION_MOVE, event.x, event.y)
                    true
                }
                MotionEvent.ACTION_HOVER_EXIT -> true
                else -> false
            }
        }
    }

    private fun forwardDvdPointerEvent(action: Int, x: Float, y: Float) {
        val player = mediaPlayer ?: return
        val vout = player.vlcVout
        if (!vout.areViewsAttached()) return
        try {
            // Use coordinates local to the video view. Screen coordinates are
            // offset from the video area in resizable ChromeOS app windows.
            // LibVLC's Android API uses button index 0 for the left mouse button.
            vout.sendMouseEvent(action, 0, x.toInt(), y.toInt())
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP) {
                recordDiagnostic("DVD pointer event forwarded action=$action x=${x.toInt()} y=${y.toInt()} videoView=${dvdHighlight.width}x${dvdHighlight.height}")
            }
        } catch (error: Exception) {
            recordDiagnostic("DVD pointer event failed action=$action error=${exceptionDetails(error)}")
        }
    }

    private fun setHoverListenerRecursively(view: View, listener: View.OnHoverListener) {
        view.setOnHoverListener(listener)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) setHoverListenerRecursively(view.getChildAt(index), listener)
        }
    }

    private fun isInsideControlPanel(view: View): Boolean {
        var current: View? = view
        while (current != null) {
            if (current === controlPanel) return true
            current = current.parent as? View
        }
        return false
    }

    private fun showFullscreenControls() {
        if (!playbackFullscreen || !::controlPanel.isInitialized) return
        fullscreenUiHandler.removeCallbacks(hideFullscreenControls)
        if (controlPanel.visibility != View.VISIBLE) {
            controlPanel.alpha = 0f
            controlPanel.visibility = View.VISIBLE
            controlPanel.animate().alpha(1f).setDuration(160).start()
        } else {
            controlPanel.alpha = 1f
        }
        scheduleFullscreenControlsHide()
    }

    private fun scheduleFullscreenControlsHide() {
        fullscreenUiHandler.removeCallbacks(hideFullscreenControls)
        if (playbackFullscreen) fullscreenUiHandler.postDelayed(hideFullscreenControls, 3_000L)
    }

    private fun playDvd() {
        val sourceFolder = selectedVideoTs
        if (sourceFolder == null || dvdFiles.none { it.name.equals("VIDEO_TS.IFO", true) }) {
            status.text = "Select a valid VIDEO_TS folder first."
            recordDiagnostic("Playback rejected: no selected VIDEO_TS directory or VIDEO_TS.IFO")
            return
        }
        recordDiagnostic("DVD staging started source=${sourceFolder.uri} fileCount=${dvdFiles.size} cssSectorCheck=$titleSectorCheck")
        releasePlayer()
        val cssCacheDirectory = File(cacheDir, "dvdcss")
        val cssCacheCreated = cssCacheDirectory.mkdirs() || cssCacheDirectory.isDirectory
        val cssCache = cssCacheDirectory.absolutePath
        val cssConfigured = cssCacheCreated && DvdNavigation.configureCss(cssCache)
        recordDiagnostic("CSS setup method=title cache=$cssCache directoryReady=$cssCacheCreated configured=$cssConfigured")
        if (!cssConfigured) {
            status.text = "Could not configure VLC's DVD CSS cache."
            return
        }
        val cacheStats = StatFs(cacheDir.absolutePath)
        recordDiagnostic("App cache path=${cacheDir.absolutePath} availableBytes=${cacheStats.availableBytes} totalBytes=${cacheStats.totalBytes}")
        val playButton = findViewById<Button>(R.id.play_pause)
        playButton.isEnabled = false
        status.text = "Copying DVD files to app storage for VLC CSS and menu access…"
        Thread {
            try {
                val stagingStarted = System.nanoTime()
                val cacheRoot = File(cacheDir, "dvd-source")
                val cacheDeleted = cacheRoot.deleteRecursively()
                val videoTsCache = File(cacheRoot, "VIDEO_TS")
                if (!videoTsCache.mkdirs()) error("Could not create temporary DVD folder")
                recordDiagnostic("Staging destination=${videoTsCache.absolutePath} previousCacheDeleted=$cacheDeleted")
                // BUP files duplicate their matching IFO files. Don't let an unreadable
                // backup prevent playback when the primary navigation file is present.
                val filesToCopy = dvdFiles.filterNot { document ->
                    val name = document.name?.uppercase(Locale.ROOT) ?: ""
                    name.endsWith(".BUP") && dvdFiles.any { other ->
                        other.name?.equals(name.removeSuffix(".BUP") + ".IFO", ignoreCase = true) == true
                    }
                }
                val skippedBackups = dvdFiles - filesToCopy.toSet()
                skippedBackups.forEach { recordDiagnostic("Skipped redundant backup file=${it.name} because matching IFO exists") }
                recordDiagnostic("Staging file plan count=${filesToCopy.size} files=${filesToCopy.map { it.name }}")
                var totalCopiedBytes = 0L
                filesToCopy.forEachIndexed { index, document ->
                    val name = document.name ?: error("DVD file has no name")
                    val destinationFile = File(videoTsCache, name)
                    var copied = false
                    var lastReadError: Exception? = null
                    for (attempt in 1..3) {
                        val attemptStarted = System.nanoTime()
                        var bytesCopied = 0L
                        try {
                            destinationFile.delete()
                            recordDiagnostic("Read attempt start file=$name attempt=$attempt uri=${document.uri} provider=${document.uri.authority} reportedLength=${document.length()}")
                            val descriptor = contentResolver.openAssetFileDescriptor(document.uri, "r")
                                ?: error("The provider returned no readable file descriptor")
                            descriptor.use { afd ->
                                recordDiagnostic("Opened descriptor file=$name length=${afd.length} startOffset=${afd.startOffset} declaredLength=${afd.declaredLength}")
                                afd.createInputStream().use { source ->
                                    FileOutputStream(destinationFile).use { destination ->
                                        bytesCopied = source.copyTo(destination, 1024 * 1024)
                                    }
                                }
                            }
                            if (bytesCopied == 0L) throw IOException("stream reached EOF without returning any bytes")
                            copied = true
                            totalCopiedBytes += bytesCopied
                            recordDiagnostic("Read attempt success file=$name attempt=$attempt copiedBytes=$bytesCopied destinationBytes=${destinationFile.length()} elapsedMs=${(System.nanoTime() - attemptStarted) / 1_000_000}")
                        } catch (error: Exception) {
                            destinationFile.delete()
                            lastReadError = error
                            recordDiagnostic("Read attempt failure file=$name attempt=$attempt copiedBeforeFailure=$bytesCopied elapsedMs=${(System.nanoTime() - attemptStarted) / 1_000_000}: ${exceptionDetails(error)}")
                            if (attempt < 3) {
                                runOnUiThread { status.text = "Read failed for '$name'; retrying (${attempt + 1}/3)…" }
                                Thread.sleep(400L * attempt)
                            }
                        }
                        if (copied) break
                    }
                    if (!copied) {
                        val reason = lastReadError?.message ?: lastReadError?.javaClass?.simpleName ?: "unknown read error"
                        throw IOException("Could not read '$name' (uri=${document.uri}, provider=${document.uri.authority}, reportedLength=${document.length()}) after 3 attempts: $reason", lastReadError)
                    }
                    runOnUiThread { status.text = "Copying DVD files (${index + 1}/${filesToCopy.size}): $name" }
                }
                val stagedSummary = videoTsCache.listFiles()?.joinToString { "${it.name}:${it.length()}B" } ?: "<list failed>"
                recordDiagnostic("Staging complete files=$stagedSummary totalCopiedBytes=$totalCopiedBytes elapsedMs=${(System.nanoTime() - stagingStarted) / 1_000_000}")
                runOnUiThread {
                    openDvdInVlc(cacheRoot)
                    playButton.isEnabled = true
                }
            } catch (error: Exception) {
                recordDiagnostic("DVD staging failed: ${exceptionDetails(error)}")
                runOnUiThread {
                    playButton.isEnabled = true
                    status.text = "Could not prepare DVD: ${error.message ?: error.javaClass.simpleName}. Tap Copy Diagnostics to copy detailed read logs."
                }
            }
        }.start()
    }

    private fun openDvdInVlc(discRoot: File, rawDiscSession: Long = 0L) {
        try {
            val videoTsFolder = File(discRoot, "VIDEO_TS")
            val navigationFiles = videoTsFolder.listFiles()
            if (!videoTsFolder.isDirectory || navigationFiles == null || navigationFiles.none { it.name.equals("VIDEO_TS.IFO", true) }) {
                throw IOException("DVD root ${discRoot.absolutePath} does not contain VIDEO_TS/VIDEO_TS.IFO")
            }
            // Let VLC drop/skip late frames when software MPEG-2 decoding falls
            // behind. Forcing every frame through caused a long stale-video
            // backlog on the Chromebook's software decoder.
            val engine = libVlc ?: LibVLC(this, arrayListOf("--verbose=2")).also { libVlc = it }
            activeVlcLogInstance = engine.getInstance()
            val vlcLogReady = DvdNavigation.nativeSetVlcLogFile(activeVlcLogInstance, vlcLogFile.absolutePath)
            recordDiagnostic("LibVLC native log capture enabled=$vlcLogReady path=${vlcLogFile.absolutePath}")
            val player = MediaPlayer(engine)
            mediaPlayer = player
            player.setVolume(if (muted) 0 else volumeSeek.progress)
            player.attachViews(videoSurface, null, false, false)
            playbackUiHandler.removeCallbacks(playbackUiUpdater)
            playbackUiHandler.post(playbackUiUpdater)
            player.setEventListener { event ->
                val eventName = when (event.type) {
                    MediaPlayer.Event.MediaChanged -> "MediaChanged"
                    MediaPlayer.Event.Opening -> "Opening"
                    MediaPlayer.Event.Buffering -> "Buffering"
                    MediaPlayer.Event.Playing -> "Playing"
                    MediaPlayer.Event.Paused -> "Paused"
                    MediaPlayer.Event.Stopped -> "Stopped"
                    MediaPlayer.Event.EndReached -> "EndReached"
                    MediaPlayer.Event.EncounteredError -> "EncounteredError"
                    MediaPlayer.Event.SeekableChanged -> "SeekableChanged"
                    MediaPlayer.Event.PausableChanged -> "PausableChanged"
                    MediaPlayer.Event.LengthChanged -> "LengthChanged"
                    MediaPlayer.Event.Vout -> "Vout"
                    else -> "EventType${event.type}"
                }
                if (event.type != MediaPlayer.Event.Buffering && event.type != MediaPlayer.Event.TimeChanged && event.type != MediaPlayer.Event.PositionChanged) {
                    recordDiagnostic("LibVLC event=$eventName currentTimeMs=${player.time} lengthMs=${player.length} isPlaying=${player.isPlaying}")
                }
                when (event.type) {
                MediaPlayer.Event.Opening -> startOpeningDiagnostics(player, rawDiscSession)
                MediaPlayer.Event.Playing -> runOnUiThread {
                    stopOpeningDiagnostics("Playing")
                    videoPlaceholder.visibility = View.GONE; videoSurface.visibility = View.VISIBLE
                    updateDvdHighlight()
                    findViewById<Button>(R.id.play_pause).text = "⏸ Pause"
                    status.text = if (rawDiscSession != 0L) "Playing directly from USB through VLC's built-in DVD navigation." else "Playing the DVD with VLC navigation and software decoding."
                    updatePlaybackControls()
                }
                MediaPlayer.Event.Paused -> runOnUiThread { updatePlaybackControls() }
                MediaPlayer.Event.LengthChanged -> runOnUiThread { updatePlaybackControls() }
                MediaPlayer.Event.Stopped -> runOnUiThread {
                    showStoppedPlaybackPlaceholder()
                    updatePlaybackControls()
                }
                MediaPlayer.Event.EndReached -> runOnUiThread {
                    stopOpeningDiagnostics("EndReached")
                    findViewById<Button>(R.id.play_pause).text = "▶ Play"
                    status.text = "DVD playback finished."
                    updatePlaybackControls()
                }
                MediaPlayer.Event.EncounteredError -> videoSurface.post {
                    stopOpeningDiagnostics("EncounteredError")
                    Log.e("DvdPlayback", "LibVLC could not read DVD source ${videoTsFolder.absolutePath}")
                    val navigationDetails = if (rawDiscSession != 0L) {
                        try { DvdNavigation.nativeRawDiscDiagnostics(rawDiscSession) }
                        catch (error: Exception) { "diagnostic query failed: ${exceptionDetails(error)}" }
                    } else "<no direct USB session>"
                    recordDiagnostic("LibVLC raw USB DVD failure session=$rawDiscSession details=$navigationDetails")
                    findViewById<Button>(R.id.play_pause).isEnabled = false
                    flushVlcLogFile(recordNativeLog = true)
                    val css = if (titleSectorCheck == SectorCheck.Encrypted) " The VOB sector is marked CSS scrambled." else ""
                    status.text = "VLC could not play the direct USB DVD stream.${css} Check the drive and diagnostics."
                    videoSurface.visibility = View.GONE; videoPlaceholder.visibility = View.VISIBLE
                }
                }
            }
            var callbackMedia = 0L
            val media = if (rawDiscSession != 0L) {
                callbackMedia = DvdNavigation.nativeCreateRawDiscMedia(engine.getInstance(), rawDiscSession, hardwareDecode)
                if (callbackMedia == 0L) throw IOException("LibVLC did not create a raw USB DVD callback stream")
                recordDiagnostic("Starting raw sector callback media with VLC's upstream dvdnav demux; decoder=${decoderModeDescription()} independent callback cursor per VLC open session=$rawDiscSession discRoot=${discRoot.absolutePath}")
                Media(engine, "file:///dvdnav-usb-stream")
            } else {
                val dvdMrl = Uri.fromFile(discRoot).toString().replaceFirst("file://", "dvd://")
                recordDiagnostic("Starting LibVLC DVD MRL=$dvdMrl discRoot=${discRoot.absolutePath} VIDEO_TS=${videoTsFolder.absolutePath} files=${videoTsFolder.listFiles()?.joinToString { "${it.name}:${it.length()}B" }}")
                Media(engine, Uri.parse(dvdMrl))
            }
            player.media = media
            if (callbackMedia != 0L) {
                try {
                    if (!DvdNavigation.nativeSetCallbackMediaOnPlayer(player.getInstance(), callbackMedia)) {
                        throw IOException("LibVLC could not attach its callback media to the player")
                    }
                    recordDiagnostic("Attached callback media directly to the native LibVLC player")
                } finally {
                    DvdNavigation.nativeReleaseCallbackMedia(callbackMedia)
                }
            }
            media.release()
            status.text = if (rawDiscSession != 0L) "Opening the direct USB DVD with VLC's built-in DVD navigation…" else "Opening the DVD with VLC's DVD navigation and CSS support…"
            player.play()
        } catch (error: Exception) {
            releasePlayer(); flushVlcLogFile(recordNativeLog = false)
            status.text = "Could not start VLC DVD playback: ${error.message ?: error.javaClass.simpleName}"
        }
    }

    private fun startOpeningDiagnostics(player: MediaPlayer, rawDiscSession: Long) {
        if (openingDiagnosticsRunnable != null) return
        openingDiagnosticStartedMs = SystemClock.elapsedRealtime()
        val task = object : Runnable {
            override fun run() {
                if (mediaPlayer !== player || player.isPlaying) {
                    openingDiagnosticsRunnable = null
                    return
                }
                val elapsedMs = SystemClock.elapsedRealtime() - openingDiagnosticStartedMs
                val rawState = if (rawDiscSession != 0L) {
                    try { DvdNavigation.nativeRawDiscDiagnostics(rawDiscSession) }
                    catch (error: Exception) { "diagnostic query failed: ${exceptionDetails(error)}" }
                } else "<no raw USB session>"
                recordDiagnostic("LibVLC still Opening elapsedMs=$elapsedMs rawDisc={$rawState}")
                playbackDiagnosticHandler.postDelayed(this, 10_000)
            }
        }
        openingDiagnosticsRunnable = task
        playbackDiagnosticHandler.postDelayed(task, 10_000)
    }

    private fun stopOpeningDiagnostics(reason: String) {
        val task = openingDiagnosticsRunnable ?: return
        playbackDiagnosticHandler.removeCallbacks(task)
        val elapsedMs = SystemClock.elapsedRealtime() - openingDiagnosticStartedMs
        openingDiagnosticsRunnable = null
        recordDiagnostic("LibVLC Opening phase ended reason=$reason elapsedMs=$elapsedMs")
    }

    private fun releasePlayer(closeUsbDrive: Boolean = true) {
        stopOpeningDiagnostics("player released")
        playbackUiHandler.removeCallbacks(playbackUiUpdater)
        if (::dvdRemotePanel.isInitialized) setDvdRemoteExpanded(false, animate = false)
        if (playbackFullscreen) setPlaybackFullscreen(false)
        mediaPlayer?.let { player ->
            player.setEventListener(null)
            if (activeRawDiscSession != 0L) DvdNavigation.nativeCancelRawDiscSession(activeRawDiscSession)
            player.stop(); player.media = null; player.detachViews(); player.release()
        }
        mediaPlayer = null
        cropRatioIndex = 0
        findViewById<Button>(R.id.eject_dvd).isEnabled = false
        cachedDvdTitleIndex = Int.MIN_VALUE
        cachedDvdTitles = emptyArray()
        lastDvdTitlesQueryMs = 0L
        lastDvdMenuUiState = null
        if (::playbackSeek.isInitialized) {
            playbackSeek.progress = 0
            playbackSeek.isEnabled = false
            playbackElapsed.text = "00:00"
            playbackDuration.text = "--:--"
            findViewById<Button>(R.id.play_pause).text = "▶"
            findViewById<Button>(R.id.skip_back).isEnabled = false
            findViewById<Button>(R.id.skip_forward).isEnabled = false
            findViewById<Button>(R.id.stop).isEnabled = false
        }
        if (::dvdHighlight.isInitialized) dvdHighlight.showArea(null)
        if (activeRawDiscSession != 0L) {
            try { DvdNavigation.nativeCloseRawDiscSession(activeRawDiscSession) }
            catch (error: Exception) { recordDiagnostic("Could not close raw USB DVD session: ${exceptionDetails(error)}") }
            activeRawDiscSession = 0L
        }
        activeVobCallbacks.forEach { it.closeNow() }
        activeVobCallbacks.clear()
        activeVobDescriptors.forEach { descriptor -> try { descriptor.close() } catch (_: Exception) { } }
        activeVobDescriptors.clear()
        if (closeUsbDrive) {
            activeUsbDrive?.close()
            activeUsbDrive = null
        }
    }

    private fun flushVlcLogFile(recordNativeLog: Boolean) {
        val instance = activeVlcLogInstance
        if (instance != 0L) {
            try { DvdNavigation.nativeFlushVlcLogFile(instance) }
            catch (error: Exception) { recordDiagnostic("Could not flush LibVLC native log: ${error.message}") }
        }
        if (recordNativeLog && vlcLogFile.exists()) {
            try {
                val lines = vlcLogFile.readLines()
                val selected = if (lines.size <= 400) lines else {
                    lines.take(100) + "... ${lines.size - 400} middle VLC log lines omitted ..." + lines.takeLast(300)
                }
                selected.forEach { line -> recordDiagnostic("LibVLC native: $line") }
            } catch (error: Exception) {
                recordDiagnostic("Could not read LibVLC native log: ${error.message}")
            }
        }
    }

    private fun closeVlcLogFile() {
        val instance = activeVlcLogInstance
        if (instance == 0L) return
        try { DvdNavigation.nativeCloseVlcLogFile(instance) }
        catch (error: Exception) { recordDiagnostic("Could not close LibVLC native log: ${error.message}") }
        activeVlcLogInstance = 0L
    }

    override fun onDestroy() {
        stopUsbDiscMonitor()
        if (usbPermissionReceiverRegistered) unregisterReceiver(usbPermissionReceiver)
        fullscreenUiHandler.removeCallbacks(hideFullscreenControls)
        releasePlayer(); libVlc?.release(); libVlc = null; closeVlcLogFile()
        usbProxyThread.quitSafely()
        super.onDestroy()
    }

    private fun setDvdNavigationEnabled(enabled: Boolean) {
        listOf(R.id.remote_menu_up, R.id.remote_menu_down, R.id.remote_menu_left, R.id.remote_menu_right, R.id.remote_menu_select, R.id.dvd_remote_toggle)
            .forEach { findViewById<Button>(it).isEnabled = enabled }
        if (!enabled) setDvdRemoteExpanded(false)
    }

    private fun toggleDvdRemote() {
        if (!findViewById<Button>(R.id.dvd_remote_toggle).isEnabled) return
        setDvdRemoteExpanded(!dvdRemoteExpanded)
    }

    private fun setDvdRemoteExpanded(expanded: Boolean, animate: Boolean = true) {
        if (!::dvdRemotePanel.isInitialized) return
        dvdRemoteExpanded = expanded
        val toggle = findViewById<Button>(R.id.dvd_remote_toggle)
        toggle.text = if (expanded) "DVD PAD -" else "DVD PAD +"
        toggle.isSelected = expanded
        toggle.contentDescription = if (expanded) "Close DVD navigation remote" else "Open DVD navigation remote"
        toggle.tooltipText = toggle.contentDescription

        dvdRemotePanel.animate().cancel()
        val travel = dvdRemotePanel.width.takeIf { it > 0 }
            ?: (170 * resources.displayMetrics.density).toInt()
        if (expanded) {
            dvdRemotePanel.visibility = View.VISIBLE
            dvdRemotePanel.bringToFront()
            dvdRemotePanel.alpha = if (animate) 0f else 1f
            dvdRemotePanel.translationX = if (animate) travel.toFloat() else 0f
            if (animate) dvdRemotePanel.animate().alpha(1f).translationX(0f).setDuration(190).start()
        } else if (dvdRemotePanel.visibility == View.VISIBLE) {
            if (animate) {
                dvdRemotePanel.animate().alpha(0f).translationX(travel.toFloat()).setDuration(160)
                    .withEndAction {
                        dvdRemotePanel.visibility = View.GONE
                        dvdRemotePanel.alpha = 1f
                        dvdRemotePanel.translationX = 0f
                    }.start()
            } else {
                dvdRemotePanel.visibility = View.GONE
                dvdRemotePanel.alpha = 1f
                dvdRemotePanel.translationX = 0f
            }
        }
    }

    private fun sendDvdNavigation(action: Int, label: String) {
        val player = mediaPlayer
        if (player == null) {
            recordDiagnostic("DVD navigation ignored action=$label reason=no active player")
            status.text = "Open a DVD before using its menu controls."
            return
        }
        try {
            when (action) {
                DVD_NAV_NEXT -> player.nextChapter()
                DVD_NAV_PREVIOUS -> player.previousChapter()
                else -> {
                    val vlcAction = when (action) {
                        DVD_NAV_UP -> MediaPlayer.Navigate.Up
                        DVD_NAV_DOWN -> MediaPlayer.Navigate.Down
                        DVD_NAV_LEFT -> MediaPlayer.Navigate.Left
                        DVD_NAV_RIGHT -> MediaPlayer.Navigate.Right
                        DVD_NAV_SELECT -> MediaPlayer.Navigate.Activate
                        DVD_NAV_MENU -> {
                            // VLC's public Navigate.Popup action opens a popup
                            // menu. Its DVD demux maps title 0 to the root menu.
                            player.setTitle(0)
                            null
                        }
                        else -> throw IOException("Unsupported VLC navigation action $action")
                    }
                    if (vlcAction != null) player.navigate(vlcAction)
                }
            }
            recordDiagnostic("VLC upstream DVD navigation sent action=$label target=${if (action == DVD_NAV_MENU) "root-menu-title-0" else "navigation"} playerPlaying=${player.isPlaying} title=${player.title} chapter=${player.chapter}")
            status.text = if (action == DVD_NAV_MENU) "DVD menu command sent. Use the arrows and Select." else "DVD menu action: $label."
        } catch (error: Exception) {
            recordDiagnostic("DVD navigation failed action=$label error=${exceptionDetails(error)}")
            status.text = "Could not send DVD menu command: ${error.message ?: error.javaClass.simpleName}"
        }
    }

    private fun updateDvdHighlight() {
        if (activeRawDiscSession == 0L || !::dvdHighlight.isInitialized) return
        dvdHighlight.showArea(null) // VLC renders the native DVD SPU highlight.
    }

    private fun isDvdMenuActive(player: MediaPlayer?): Boolean {
        if (player == null) return false
        return try {
            val titleIndex = player.title
            val now = SystemClock.elapsedRealtime()
            if (titleIndex != cachedDvdTitleIndex || (cachedDvdTitles.isEmpty() && now - lastDvdTitlesQueryMs >= 2_000L)) {
                cachedDvdTitleIndex = titleIndex
                cachedDvdTitles = player.titles ?: emptyArray()
                lastDvdTitlesQueryMs = now
            }
            val active = cachedDvdTitles.getOrNull(titleIndex)?.isMenu == true
            if (lastDvdMenuUiState != active) {
                recordDiagnostic("DVD timeline visibility changed menuActive=$active titleIndex=$titleIndex titleCount=${cachedDvdTitles.size}")
                lastDvdMenuUiState = active
            }
            active
        } catch (error: Exception) {
            recordDiagnostic("Could not check DVD menu title for timeline visibility: ${exceptionDetails(error)}")
            false
        }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
            handleKeyboardShortcut(event.keyCode, event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun inspectFirstVobSector(file: DocumentFile): SectorCheck = try {
        val sector = ByteArray(2048)
        val input = contentResolver.openInputStream(file.uri) ?: return SectorCheck.Refused
        input.use { stream ->
            var offset = 0
            while (offset < sector.size) {
                val count = stream.read(sector, offset, sector.size - offset)
                if (count < 0) return SectorCheck.ShortRead
                offset += count
            }
        }
        if ((sector[20].toInt() and 0x30) != 0) SectorCheck.Encrypted else SectorCheck.Clear
    } catch (_: SecurityException) { SectorCheck.Refused }
    catch (_: IOException) { SectorCheck.Refused }

    private enum class SectorCheck { Encrypted, Clear, Refused, ShortRead }

    private fun preparePersistentDiagnostics() {
        diagnosticsCurrentFile = File(filesDir, "dvd-diagnostics-current.log")
        diagnosticsPreviousFile = File(filesDir, "dvd-diagnostics-previous.log")
        sanitizePersistedDiagnosticFile(diagnosticsCurrentFile)
        sanitizePersistedDiagnosticFile(diagnosticsPreviousFile)
        sanitizePersistedDiagnosticFile(File(cacheDir, "vlc-playback.log"))
        if (diagnosticsCurrentFile.exists()) {
            try {
                diagnosticsCurrentFile.copyTo(diagnosticsPreviousFile, overwrite = true)
                diagnosticsCurrentFile.delete()
            } catch (error: Exception) {
                Log.e("DvdDiagnostics", "Could not rotate persisted diagnostics", error)
            }
        }
    }

    private fun sanitizeDiagnosticText(message: String): String {
        var safe = message
        safe = safe.replace(Regex("(?i)(?:content|file)://[^\\s\\\"'<>,;)}\\]]+"), "<URI redacted>")
        safe = safe.replace(Regex("(?i)\\b[A-Z]:\\\\[^\\s\\\"'<>,;)}\\]]+"), "<local path redacted>")
        safe = safe.replace(Regex("(?i)(?<![A-Za-z0-9])/(?:data|storage|mnt|sdcard|home|users)/[^\\s\\\"'<>,;)}\\]]+"), "<local path redacted>")
        safe = safe.replace(Regex("(?i)\\b[A-Z0-9][A-Z0-9 _.-]{0,80}\\.(?:IFO|BUP|VOB)\\b"), "<DVD file>")
        safe = safe.replace(Regex("(?i)\\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}\\b"), "<email redacted>")
        return safe
    }

    private fun sanitizePersistedDiagnosticFile(file: File) {
        if (!file.isFile) return
        try {
            val safeLines = file.readLines(Charsets.UTF_8).map(::sanitizeDiagnosticText)
            file.writeText(safeLines.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
        } catch (error: Exception) {
            Log.e("DvdDiagnostics", "Could not sanitize persisted diagnostics file", error)
        }
    }

    private fun recordDiagnostic(message: String) {
        val safeMessage = sanitizeDiagnosticText(message)
        val line = "${Instant.now()} $safeMessage"
        synchronized(diagnosticsLock) {
            if (diagnosticLines.size >= 500) diagnosticLines.removeAt(0)
            diagnosticLines.add(line)
            try {
                diagnosticsCurrentFile.appendText(line + "\n")
            } catch (error: Exception) {
                Log.e("DvdDiagnostics", "Could not persist diagnostic line", error)
            }
        }
        Log.i("DvdDiagnostics", safeMessage)
    }

    private fun recordPreviousProcessExitInfo() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val activityManager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            activityManager.getHistoricalProcessExitReasons(packageName, 0, 3).forEach { exit ->
                recordDiagnostic(
                    "Previous process exit reason=${exit.reason} status=${exit.status} " +
                        "timestamp=${exit.timestamp} description=${exit.description ?: "<none>"} " +
                        "pss=${exit.pss} rss=${exit.rss}"
                )
                if (exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
                    exit.reason == ApplicationExitInfo.REASON_CRASH
                ) {
                    try {
                        val trace = exit.traceInputStream
                        if (trace != null) {
                            val bytes = trace.use { input ->
                                val output = ByteArrayOutputStream()
                                val buffer = ByteArray(8192)
                                while (output.size() < 4 * 1024 * 1024) {
                                    val count = input.read(buffer, 0, minOf(buffer.size, 4 * 1024 * 1024 - output.size()))
                                    if (count < 0) break
                                    output.write(buffer, 0, count)
                                }
                                output.toByteArray()
                            }
                            if (bytes.isNotEmpty()) {
                                val summary = if (exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                                    NativeTombstoneSummary.format(bytes)
                                } else {
                                    bytes.toString(Charsets.UTF_8).take(16_000)
                                }
                                recordDiagnostic("Previous process crash trace:\n$summary")
                            }
                        }
                    } catch (error: Exception) {
                        recordDiagnostic("Could not read previous process crash trace: ${error.message}")
                    }
                }
            }
        } catch (error: Exception) {
            recordDiagnostic("Could not query previous process exit info: ${error.message}")
        }
    }

    private fun exceptionDetails(error: Throwable): String = generateSequence(error) { it.cause }
        .take(6)
        .joinToString(" <- ") { cause -> "${cause.javaClass.name}: ${cause.message ?: "<no message>"}" }

    private fun buildDiagnosticsReport(): String {
        if (activeVlcLogInstance != 0L) {
            try { DvdNavigation.nativeFlushVlcLogFile(activeVlcLogInstance) }
            catch (error: Exception) { recordDiagnostic("Could not flush LibVLC log before diagnostics: ${exceptionDetails(error)}") }
        }
        val appInfo = packageManager.getPackageInfo(packageName, 0)
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) appInfo.longVersionCode
        else @Suppress("DEPRECATION") appInfo.versionCode.toLong()
        val storage = StatFs(cacheDir.absolutePath)
        val fileSummary = dvdFiles.groupBy {
            it.name?.substringAfterLast('.', "unknown")?.uppercase(Locale.ROOT) ?: "UNKNOWN"
        }.entries.joinToString("\n") { (extension, files) ->
            "- $extension files=${files.size} totalBytes=${files.sumOf { it.length() }}"
        }.ifEmpty { "<no DVD files listed>" }
        val logSnapshot = synchronized(diagnosticsLock) { diagnosticLines.toList() }
        val previousProcessLog = try {
            if (diagnosticsPreviousFile.exists()) diagnosticsPreviousFile.readLines().takeLast(500) else emptyList()
        } catch (_: Exception) { emptyList() }
        val vlcNativeLog = try {
            val logFile = File(cacheDir, "vlc-playback.log")
            if (logFile.exists()) {
                val lines = logFile.readLines()
                if (lines.size <= 400) lines else lines.take(100) + "... ${lines.size - 400} middle VLC log lines omitted ..." + lines.takeLast(300)
            } else emptyList()
        } catch (_: Exception) { emptyList() }
        return buildString {
            appendLine("DVD Player diagnostic report")
            appendLine("App: ${appInfo.versionName} ($versionCode)")
            appendLine("Android API=${Build.VERSION.SDK_INT}; ABIs=${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("Selected SAF tree: ${if (selectedTreeUri == null) "<none>" else "<selected; URI omitted>"}")
            appendLine("Resolved VIDEO_TS: ${if (selectedVideoTs == null) "<none>" else "<selected; URI omitted>"}")
            appendLine("CSS sector check: ${titleSectorCheck ?: "<not completed>"}")
            appendLine("App cache storage: available=${storage.availableBytes}; total=${storage.totalBytes}")
            appendLine("Decoder preference: ${decoderModeDescription()}")
            appendLine("Current UI status: ${sanitizeDiagnosticText(status.text.toString())}")
            val navigationDetails = if (activeRawDiscSession != 0L) {
                try { DvdNavigation.nativeRawDiscDiagnostics(activeRawDiscSession) }
                catch (error: Exception) { "diagnostic query failed: ${exceptionDetails(error)}" }
            } else "<no active raw USB session>"
            appendLine("Active direct USB DVD session: ${sanitizeDiagnosticText(navigationDetails)}")
            if (previousProcessLog.isNotEmpty()) {
                appendLine("Persisted log from the previous app process (useful after a crash):")
                previousProcessLog.forEach { appendLine(sanitizeDiagnosticText(it)) }
            }
            appendLine("Selected title VOB sequence count: ${titleVobs.size}")
            appendLine("DVD files reported by provider:")
            appendLine(fileSummary)
            if (vlcNativeLog.isNotEmpty()) {
                appendLine("LibVLC native log (startup and recent ${vlcNativeLog.size} lines):")
                vlcNativeLog.forEach { appendLine(sanitizeDiagnosticText(it)) }
            }
            appendLine("Diagnostic timeline (newest entries last):")
            logSnapshot.forEach { appendLine(sanitizeDiagnosticText(it)) }
        }
    }

    private fun copyDiagnostics() {
        val report = buildDiagnosticsReport()
        val copied = try {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("DVD Player diagnostics", report))
            true
        } catch (error: Exception) {
            recordDiagnostic("Clipboard write failed: ${exceptionDetails(error)}")
            false
        }
        recordDiagnostic("Diagnostic report generated (${report.length} characters); clipboardWrite=$copied")
        status.text = if (copied) "Diagnostics copied. Paste the report into your message." else "Clipboard write failed. Use Save Log to export the report."
        Toast.makeText(this, if (copied) "DVD diagnostics copied" else "Clipboard unavailable; use Save Log", Toast.LENGTH_LONG).show()
    }

    private fun saveDiagnostics() {
        pendingDiagnosticsReport = buildDiagnosticsReport()
        saveDiagnosticsReport.launch("DVD-Player-diagnostics.txt")
    }

}
