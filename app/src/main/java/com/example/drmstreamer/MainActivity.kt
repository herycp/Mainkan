package com.example.drmstreamer

import android.animation.ValueAnimator
import android.app.Dialog
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.InputType
import android.text.TextUtils
import android.util.Log
import android.util.LruCache
import android.util.Rational
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.text.HtmlCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.TimeBar
import com.example.drmstreamer.databinding.ActivityMainBinding
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

class MainActivity : AppCompatActivity() {
    private val typeface: Typeface = Typeface.DEFAULT

    data class SubtitleCueItem(
        val startMs: Long,
        val endMs: Long,
        val text: String
    )

    private data class CueRowHolder(
        val row: LinearLayout,
        val tvTime: TextView,
        val tvText: TextView,
        val progressBar: ProgressBar,
        val cue: SubtitleCueItem
    )

    companion object {
        private const val TAG = "DRMStreamer"
        private const val MIN_SUBTITLE_OFFSET_MS = -600_000L // -10 menit
        private const val MAX_SUBTITLE_OFFSET_MS = 600_000L  // +10 menit
        private const val SEEKBAR_RANGE_MS = 30_000L         // jendela halus seekbar +-30 detik
        private const val SUBTITLE_OFFSET_STEP_MS = 100L
        private const val SUBTITLE_SEEKBAR_MAX = 600         // -30s..+30s step 100ms
        private const val SUBTITLE_SEEKBAR_CENTER = 300
        private const val DEFAULT_GROUP_NAME = "Umum"

        // Simbol Unicode aman (anti-mojibake)
        private const val ICON_CHECK = "\u2713"
        private const val ICON_CLOSE = "\u2715"
        private const val ICON_PLAY = "\u25B6"
        private const val ICON_PAUSE = "\u275A\u275A"
        private const val ICON_ARROW_RIGHT_TRI = "\u25B8"
        private const val ICON_ARROW_DOWN_TRI = "\u25BE"
        private const val ICON_SQUARE_CONTAIN = "\u25A3"
        private const val ICON_BOLT = "\u26A1"
        private const val ICON_BULLET = "\u2022"
        private const val ICON_ARROW_RIGHT = "\u2192"
        private const val ICON_ARROW_LEFT = "\u2190"
        private const val ICON_ARROW_UP = "\u2191"
        private const val ICON_ARROW_DOWN = "\u2193"
        private const val ICON_SYNC = "\u21C4"
        private const val ICON_EM_DASH = "\u2014"
    }

    private lateinit var binding: ActivityMainBinding
    private var player: ExoPlayer? = null

    private var loadedChannels: List<M3uChannel> = emptyList()
    private var currentChannel: M3uChannel? = null
    private var externalSubtitleUri: Uri? = null
    private var subtitleDisabledByUser = false
    private var lastKnownPlaybackPositionMs: Long = 0L

    // Metadata & Grouping M3U state
    @Volatile
    private var channelLogoByUrl: Map<String, String> = emptyMap()
    @Volatile
    private var channelLogoByIndex: Map<Int, String> = emptyMap()
    @Volatile
    private var channelGroupByUrl: Map<String, String> = emptyMap()
    @Volatile
    private var channelGroupByIndex: Map<Int, String> = emptyMap()

    private var selectedPlaylistGroup: String? = null // null = Semua Grup
    private val collapsedPlaylistGroups = mutableSetOf<String>()

    private val logoExecutor = Executors.newFixedThreadPool(4)
    private val inFlightLogoUrls = ConcurrentHashMap.newKeySet<String>()
    private val logoBitmapCache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    // Generation tokens untuk mencegah race condition background thread
    @Volatile
    private var playlistLoadGeneration: Int = 0
    @Volatile
    private var subtitleLoadGeneration: Int = 0

    // Subtitle sync state
    private var subtitleOffsetMs: Long = 0L
    private var initialSubtitleOffsetBeforeSync: Long = 0L
    private var isSubtitleSyncPanelOpen = false
    private val externalSubtitleCues = mutableListOf<SubtitleCueItem>()
    private val embeddedSubtitleCues = mutableListOf<SubtitleCueItem>()
    private var activeSubtitleCues: List<SubtitleCueItem> = emptyList()
    private val cueRowHolders = mutableListOf<CueRowHolder>()
    private var lastHighlightedCueStartMs: Long? = null
    private var selectedSyncCueStartMs: Long? = null
    private var lastRenderedExternalCueKey: String = ""
    private var lastManualCueScrollElapsedMs: Long = 0L
    private var tvSyncStatusDesc: TextView? = null

    // Precision 1ms slide gesture state saat Sync Panel terbuka
    private var isSyncSliding = false
    private var syncSlideStartX = 0f
    private var syncSlideStartOffsetMs = 0L

    private var isPlaylistDrawerOpen = false
    private var isScreenLocked = false
    private var isFullscreen = false
    private var isFastForwarding2x = false
    private var isScrubbingByLongPress = false
    private var isSpeedAdjusting = false
    private var isSpeedLocked = false
    private var currentPlaybackSpeed = 1.0f
    private var lockedPlaybackSpeed = 1.0f
    private var scrubStartX = 0f
    private var scrubStartY = 0f
    private var speedAdjustOriginY = 0f
    private var speedAdjustOriginSpeed = 1.0f
    private var scrubOriginPositionMs = 0L
    private var scrubTargetPositionMs = 0L
    private var lastLiveSeekElapsedMs = 0L

    private var resizeModeIndex = 0
    private var currentVideoAspectRatio: Float = 16f / 9f
    private var currentVideoWidth: Int = 0
    private var currentVideoHeight: Int = 0
    private var currentProgramTitle: String? = null

    private val resizeModes = listOf(
        "Fit",
        "Zoom",
        "Fill",
        "4x3",
        "16x9",
        "1x1"
    )

    private lateinit var speedometerView: StraightSpeedometerView
    private lateinit var tvSpeedLockedBadge: TextView

    private val hudHandler = Handler(Looper.getMainLooper())
    private val hideHudRunnable = Runnable { binding.tvGestureHud.visibility = View.GONE }
    private val hideSpeedHudRunnable = Runnable {
        if (!isSpeedAdjusting && !isFastForwarding2x) {
            speedometerView.visibility = View.GONE
            if (isSpeedLocked) {
                tvSpeedLockedBadge.text =
                    "$ICON_BOLT ${String.format(Locale.US, "%.2fx", lockedPlaybackSpeed)} LOCKED $ICON_BULLET Swipe $ICON_ARROW_RIGHT to unlock"
                tvSpeedLockedBadge.visibility = View.VISIBLE
            } else {
                tvSpeedLockedBadge.visibility = View.GONE
            }
        }
    }
    private val suppressControllerRunnable = Runnable {
        if (isFastForwarding2x || isScrubbingByLongPress || isSpeedAdjusting) {
            binding.playerView.hideController()
        }
    }

    // Loop sinkronisasi real-time: 33ms (~30fps) saat panel sync terbuka, 80ms saat pemutaran biasa
    private val subtitleRenderTickRunnable = object : Runnable {
        override fun run() {
            val hasExt = externalSubtitleUri != null && !subtitleDisabledByUser && externalSubtitleCues.isNotEmpty()
            if (hasExt) {
                renderExternalSubtitlesAtCurrentPosition(force = false)
            }
            if (isSubtitleSyncPanelOpen) {
                updateSyncPanelRuntimeState()
            }
            val exo = player
            val shouldKeepTicking = isSubtitleSyncPanelOpen || (hasExt && exo != null && exo.isPlaying)
            if (shouldKeepTicking) {
                val interval = if (isSubtitleSyncPanelOpen) 33L else 80L
                hudHandler.postDelayed(this, interval)
            }
        }
    }

    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    private val pickSubtitleFileLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {
                }
                applyExternalSubtitle(uri)
            }
        }

    private val defaultChannel = M3uChannel(
        title = "Default Widevine Test",
        streamUrl = "https://storage.googleapis.com/wvmedia/cenc/h264/tears/tears.mpd",
        drmScheme = "widevine",
        licenseUri = "https://proxy.uat.widevine.com/proxy?video_id=2015_tears&provider=widevine_test"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableCutoutAndEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.playerView.controllerShowTimeoutMs = 4000
        binding.playerView.controllerHideOnTouch = false

        setupSpeedometerOverlay()
        setupSubtitleSyncPanel()

        binding.btnDrawerHandle.setOnClickListener {
            openPlaylistDrawer()
        }
        binding.btnDrawerClose.setOnClickListener {
            closePlaylistDrawer()
        }

        setupControlButtons()
        setupTouchGestures()
        handleIncomingIntent(intent)
    }

    private fun enableCutoutAndEdgeToEdge() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun setupSpeedometerOverlay() {
        speedometerView = StraightSpeedometerView(this).apply {
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        binding.playerView.addView(
            speedometerView,
            FrameLayout.LayoutParams(dp(280), dp(124), Gravity.CENTER).apply {
                setMargins(dp(8), dp(8), dp(8), dp(8))
            }
        )

        tvSpeedLockedBadge = TextView(this).apply {
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFFFFE082.toInt())
            setBackgroundResource(R.drawable.bg_glass_pill)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        binding.playerView.addView(
            tvSpeedLockedBadge,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = dp(56)
            }
        )
    }

    private fun setupSubtitleSyncPanel() {
        (binding.subtitleCueListContainer.parent as? ScrollView)?.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE) {
                lastManualCueScrollElapsedMs = SystemClock.elapsedRealtime()
            }
            false
        }

        val panelRoot = binding.subtitleSyncPanel
        val headerIdx = (0 until panelRoot.childCount).firstOrNull {
            panelRoot.getChildAt(it).id == binding.tvSubtitleSyncPos.id ||
                (panelRoot.getChildAt(it) as? android.view.ViewGroup)?.findViewById<View>(binding.tvSubtitleSyncPos.id) != null
        } ?: 0

        val statusDesc = TextView(this).apply {
            textSize = 10.5f
            setTextColor(0xFFB0BEC5.toInt())
            setPadding(dp(4), dp(2), dp(4), dp(4))
            text = "Sinkronisasi normal (0 ms) $ICON_BULLET Geser kiri/kanan pada video untuk presisi 1 ms"
        }
        tvSyncStatusDesc = statusDesc
        panelRoot.addView(statusDesc, (headerIdx + 1).coerceAtMost(panelRoot.childCount))

        val microBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(4))
        }
        val microButtons = listOf(
            "-500ms" to -500L,
            "-1ms" to -1L,
            "+1ms" to 1L,
            "+500ms" to 500L
        )
        microButtons.forEach { (label, delta) ->
            val btn = TextView(this).apply {
                text = label
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(5), dp(6), dp(5))
                background = createSelectableRowBg(true)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(2), 0, dp(2), 0)
                }
                setOnClickListener {
                    nudgeSubtitleOffset(delta, showHud = true)
                }
            }
            microBar.addView(btn)
        }
        panelRoot.addView(microBar, (headerIdx + 2).coerceAtMost(panelRoot.childCount))

        binding.tvSubtitleSyncOffset.isClickable = true
        binding.tvSubtitleSyncOffset.isFocusable = true
        binding.tvSubtitleSyncOffset.setOnClickListener {
            showManualOffsetInputDialog()
        }

        binding.btnSubSyncClose.setOnClickListener {
            closeSubtitleSyncPanel(revertChanges = true)
        }

        attachHoldRepeater(binding.btnSubOffsetMinus, -10L)
        attachHoldRepeater(binding.btnSubOffsetPlus, 10L)

        binding.btnSubOffsetReset.setOnClickListener {
            setSubtitleOffsetInternal(0L, applyEmbeddedNow = true)
            showGestureHud("Subtitle Reset (0 ms)")
        }
        binding.btnSubOffsetApply.setOnClickListener {
            if (externalSubtitleUri == null && !subtitleDisabledByUser) {
                applyEmbeddedSubtitleOffsetPreservingPosition()
            }
            closeSubtitleSyncPanel(revertChanges = false)
            showGestureHud("Applied ${formatOffsetShort(subtitleOffsetMs)}")
        }
        binding.subtitleOffsetSeekBar.max = SUBTITLE_SEEKBAR_MAX
        binding.subtitleOffsetSeekBar.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val newOffset = (progress - SUBTITLE_SEEKBAR_CENTER) * SUBTITLE_OFFSET_STEP_MS
                    setSubtitleOffsetInternal(newOffset, applyEmbeddedNow = false)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    updateSubtitleSyncOffsetUi()
                    if (externalSubtitleUri == null && !subtitleDisabledByUser) {
                        applyEmbeddedSubtitleOffsetPreservingPosition()
                    }
                    showGestureHud("Subtitle ${formatOffsetShort(subtitleOffsetMs)}")
                }
            }
        )
    }

    private fun attachHoldRepeater(view: View, stepMs: Long) {
        var repeatRunnable: Runnable? = null
        view.setOnClickListener {
            nudgeSubtitleOffset(stepMs, showHud = true)
        }
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val r = object : Runnable {
                        override fun run() {
                            if (!v.isPressed) return
                            nudgeSubtitleOffset(stepMs, showHud = true)
                            hudHandler.postDelayed(this, 65L)
                        }
                    }
                    repeatRunnable = r
                    hudHandler.postDelayed(r, 380L)
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    repeatRunnable?.let { hudHandler.removeCallbacks(it) }
                    repeatRunnable = null
                    if (externalSubtitleUri == null && !subtitleDisabledByUser) {
                        applyEmbeddedSubtitleOffsetPreservingPosition()
                    }
                }
            }
            false
        }
    }

    private fun showManualOffsetInputDialog() {
        val dialog = Dialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_dialog_translucent)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val title = TextView(this).apply {
            text = "Input Offset Subtitel (ms)"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(2), 0, dp(2), dp(6))
        }
        root.addView(title)

        val input = EditText(this).apply {
            setText(subtitleOffsetMs.toString())
            setSelection(text.length)
            hint = "Contoh: 102643 atau -450"
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF888888.toInt())
            textSize = 14f
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
            isSingleLine = true
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(6).toFloat()
                setColor(0x33FFFFFF)
                setStroke(dp(1), 0x55FFFFFF)
            }
        }
        root.addView(input, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(8), 0, 0)
        }
        val btnCancel = TextView(this).apply {
            text = "Batal"
            textSize = 13f
            setTextColor(0xFFCCCCCC.toInt())
            setPadding(dp(10), dp(6), dp(10), dp(6))
            isClickable = true
            setOnClickListener { dialog.dismiss() }
        }
        val btnOk = TextView(this).apply {
            text = "OK"
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            isClickable = true
            setOnClickListener {
                val parsed = input.text.toString().trim().toLongOrNull()
                if (parsed != null) {
                    dialog.dismiss()
                    setSubtitleOffsetInternal(parsed, applyEmbeddedNow = true)
                    showGestureHud("Subtitle ${formatOffsetShort(subtitleOffsetMs)}")
                } else {
                    Toast.makeText(this@MainActivity, "Angka ms tidak valid", Toast.LENGTH_SHORT).show()
                }
            }
        }
        btnRow.addView(btnCancel)
        btnRow.addView(btnOk)
        root.addView(btnRow)

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.25f)
            val baseW = binding.playerView.width.takeIf { it > 0 }
                ?: resources.displayMetrics.widthPixels
            val dialogW = minOf(dp(300), (baseW * 0.72f).toInt()).coerceAtLeast(dp(220))
            setLayout(dialogW, WindowManager.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        val target = currentChannel ?: loadedChannels.firstOrNull() ?: defaultChannel
        if (player == null) {
            playChannel(
                target,
                startPositionMs = lastKnownPlaybackPositionMs,
                autoPlay = true,
                resetSpeed = false
            )
        }
        scheduleSubtitleRenderLoop()
    }

    override fun onStop() {
        super.onStop()
        lastKnownPlaybackPositionMs = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
        resetLongPressState()
        hudHandler.removeCallbacks(subtitleRenderTickRunnable)
        hudHandler.removeCallbacks(hideHudRunnable)
        hudHandler.removeCallbacks(hideSpeedHudRunnable)
        hudHandler.removeCallbacks(suppressControllerRunnable)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || !isInPictureInPictureMode) {
            releasePlayer()
        }
    }

    override fun onDestroy() {
        playlistLoadGeneration++
        subtitleLoadGeneration++
        hudHandler.removeCallbacksAndMessages(null)
        logoExecutor.shutdownNow()
        logoBitmapCache.evictAll()
        releasePlayer()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            isSubtitleSyncPanelOpen -> closeSubtitleSyncPanel(revertChanges = true)
            isPlaylistDrawerOpen -> closePlaylistDrawer()
            else -> super.onBackPressed()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            closePlaylistDrawer()
            closeSubtitleSyncPanel(revertChanges = false)
        }
        binding.playerView.useController = !isInPictureInPictureMode && !isScreenLocked
        binding.tvGestureHud.visibility = View.GONE
        binding.loadingSpinner.visibility = View.GONE
        speedometerView.visibility = View.GONE
        setCenterControlsVisible(true)
    }

    private fun AlertDialog.applyTranslucentDarkStyle() {
        window?.setBackgroundDrawableResource(R.drawable.bg_dialog_translucent)
        window?.setDimAmount(0.25f)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun createSelectableRowBg(selected: Boolean): StateListDrawable {
        val pressed = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(8).toFloat()
            setColor(0x33FFFFFF)
        }
        val normal = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(8).toFloat()
            if (selected) {
                setColor(0x28FFFFFF)
            } else {
                setColor(Color.TRANSPARENT)
            }
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
    }

    private fun createDrawerItemBg(selected: Boolean): StateListDrawable {
        val pressed = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(8).toFloat()
            setColor(0x33FFFFFF)
        }
        val normal = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(8).toFloat()
            if (selected) {
                setColor(0x28FFFFFF)
                setStroke(dp(1), 0x55FFFFFF)
            } else {
                setColor(Color.TRANSPARENT)
            }
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
    }

    private fun createGroupChipBg(selected: Boolean): StateListDrawable {
        val pressed = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16).toFloat()
            setColor(0x448AB4F8)
        }
        val normal = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16).toFloat()
            if (selected) {
                setColor(0x3B8AB4F8)
                setStroke(dp(1), 0xFF8AB4F8.toInt())
            } else {
                setColor(0x1CFFFFFF)
                setStroke(dp(1), 0x33FFFFFF)
            }
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
    }

    private fun createGroupHeaderBg(): StateListDrawable {
        val pressed = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(6).toFloat()
            setColor(0x2CFFFFFF)
        }
        val normal = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(6).toFloat()
            setColor(0x18FFFFFF)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
    }

    // ============================================================
    // Channel Logo & Group Extraction + Async Loader
    // ============================================================
    private fun clearPlaylistMetadataCache() {
        channelLogoByUrl = emptyMap()
        channelLogoByIndex = emptyMap()
        channelGroupByUrl = emptyMap()
        channelGroupByIndex = emptyMap()
        selectedPlaylistGroup = null
        collapsedPlaylistGroups.clear()
    }

    private fun extractChannelMetadataFromM3u(rawText: String) {
        val logoByUrl = mutableMapOf<String, String>()
        val logoByIdx = mutableMapOf<Int, String>()
        val grpByUrl = mutableMapOf<String, String>()
        val grpByIdx = mutableMapOf<Int, String>()

        val lines = rawText.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        var pendingLogo: String? = null
        var pendingGroup: String? = null
        var channelIndex = 0

        val logoAttrRegex = Regex("""(?:tvg-logo|logo)\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val groupAttrRegex = Regex("""group-title\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    pendingLogo = logoAttrRegex.find(line)?.groupValues?.get(1)?.trim()
                    val g = groupAttrRegex.find(line)?.groupValues?.get(1)?.trim()
                    if (!g.isNullOrEmpty()) {
                        pendingGroup = g
                    }
                }

                line.startsWith("#EXTIMG", ignoreCase = true) -> {
                    val imgVal = line.substringAfter(":", "").trim()
                    if (imgVal.isNotEmpty()) pendingLogo = imgVal
                }

                line.startsWith("#EXTGRP", ignoreCase = true) -> {
                    val grpVal = line.substringAfter(":", "").trim()
                    if (grpVal.isNotEmpty()) pendingGroup = grpVal
                }

                !line.startsWith("#") -> {
                    if (!pendingLogo.isNullOrEmpty()) {
                        logoByUrl[line] = pendingLogo
                        logoByIdx[channelIndex] = pendingLogo
                    }
                    if (!pendingGroup.isNullOrEmpty()) {
                        grpByUrl[line] = pendingGroup
                        grpByIdx[channelIndex] = pendingGroup
                    }
                    pendingLogo = null
                    pendingGroup = null
                    channelIndex++
                }
            }
        }
        channelLogoByUrl = logoByUrl
        channelLogoByIndex = logoByIdx
        channelGroupByUrl = grpByUrl
        channelGroupByIndex = grpByIdx
        selectedPlaylistGroup = null
        collapsedPlaylistGroups.clear()
    }

    private fun resolveChannelGroup(index: Int, ch: M3uChannel): String {
        val raw = ch.groupTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: channelGroupByUrl[ch.streamUrl]?.trim()?.takeIf { it.isNotEmpty() }
            ?: channelGroupByIndex[index]?.trim()?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_GROUP_NAME
        return raw
    }

    private fun resolveChannelLogoUrl(index: Int, ch: M3uChannel): String? {
        val candidateNames = listOf("logoUrl", "tvgLogo", "logo", "icon")
        for (name in candidateNames) {
            val value = runCatching {
                val getter = "get" + name.replaceFirstChar { it.uppercase(Locale.US) }
                val m = ch.javaClass.methods.firstOrNull { it.name == getter && it.parameterCount == 0 }
                if (m != null) {
                    m.invoke(ch) as? String
                } else {
                    val f = ch.javaClass.declaredFields.firstOrNull { it.name == name }
                    f?.isAccessible = true
                    f?.get(ch) as? String
                }
            }.getOrNull()
            if (!value.isNullOrBlank()) return value.trim()
        }
        return channelLogoByUrl[ch.streamUrl]?.takeIf { it.isNotBlank() }
            ?: channelLogoByIndex[index]?.takeIf { it.isNotBlank() }
    }

    private fun loadChannelLogoInto(
        imageView: ImageView,
        fallbackIcon: View,
        logoUrl: String?,
        headers: Map<String, String>
    ) {
        if (logoUrl.isNullOrBlank()) {
            imageView.tag = null
            imageView.setImageDrawable(null)
            imageView.visibility = View.GONE
            fallbackIcon.visibility = View.VISIBLE
            return
        }

        imageView.tag = logoUrl
        val cached = logoBitmapCache.get(logoUrl)
        if (cached != null && !cached.isRecycled) {
            imageView.setImageBitmap(cached)
            imageView.visibility = View.VISIBLE
            fallbackIcon.visibility = View.GONE
            return
        }

        imageView.setImageDrawable(null)
        imageView.visibility = View.GONE
        fallbackIcon.visibility = View.VISIBLE

        if (!inFlightLogoUrls.add(logoUrl)) {
            hudHandler.postDelayed({
                if (imageView.tag == logoUrl) {
                    val ready = logoBitmapCache.get(logoUrl)
                    if (ready != null && !ready.isRecycled) {
                        imageView.setImageBitmap(ready)
                        imageView.visibility = View.VISIBLE
                        fallbackIcon.visibility = View.GONE
                    }
                }
            }, 350L)
            return
        }

        val reqW = dp(88).coerceAtLeast(1)
        val reqH = dp(50).coerceAtLeast(1)

        logoExecutor.execute {
            var decoded: Bitmap? = null
            try {
                val bytes = downloadLogoBytes(logoUrl, headers)
                if (bytes != null && bytes.isNotEmpty()) {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                        var sample = 1
                        while ((bounds.outWidth / sample) > reqW * 2 || (bounds.outHeight / sample) > reqH * 2) {
                            sample *= 2
                        }
                        val opts = BitmapFactory.Options().apply {
                            inSampleSize = sample
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                        }
                        decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    }
                }
                if (decoded != null) {
                    logoBitmapCache.put(logoUrl, decoded)
                }
            } catch (_: Exception) {
            } finally {
                inFlightLogoUrls.remove(logoUrl)
            }

            val finalBitmap = decoded
            if (finalBitmap != null && !isFinishing && !isDestroyed) {
                runOnUiThread {
                    if (imageView.tag == logoUrl) {
                        imageView.setImageBitmap(finalBitmap)
                        imageView.visibility = View.VISIBLE
                        fallbackIcon.visibility = View.GONE
                    }
                }
            }
        }
    }

    private fun downloadLogoBytes(rawUrl: String, headers: Map<String, String>): ByteArray? {
        val uri = Uri.parse(rawUrl)
        val scheme = uri.scheme?.lowercase(Locale.US)
        if (scheme == "content" || scheme == "file") {
            return contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }
        if (scheme != "http" && scheme != "https") return null

        var currentUrl = rawUrl
        var redirects = 0
        while (redirects < 5) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 10_000
                instanceFollowRedirects = false
                val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
                    ?: "Mozilla/5.0"
                setRequestProperty("User-Agent", ua)
                headers.forEach { (k, v) ->
                    if (!k.equals("User-Agent", ignoreCase = true)) {
                        setRequestProperty(k, v)
                    }
                }
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location") ?: return null
                    currentUrl = URL(URL(currentUrl), location).toString()
                    redirects++
                    continue
                }
                if (code !in 200..299) return null
                return conn.inputStream.use { input ->
                    val buffer = ByteArrayOutputStream()
                    val data = ByteArray(8192)
                    var n: Int
                    var total = 0
                    while (input.read(data).also { n = it } != -1) {
                        total += n
                        if (total > 2 * 1024 * 1024) return null
                        buffer.write(data, 0, n)
                    }
                    buffer.toByteArray()
                }
            } finally {
                conn.disconnect()
            }
        }
        return null
    }

    // ============================================================
    // Direct External Subtitle Rendering Engine (1ms precision)
    // ============================================================
    private fun scheduleSubtitleRenderLoop() {
        hudHandler.removeCallbacks(subtitleRenderTickRunnable)
        val hasExt = externalSubtitleUri != null && !subtitleDisabledByUser && externalSubtitleCues.isNotEmpty()
        if (isSubtitleSyncPanelOpen || (hasExt && player?.isPlaying == true)) {
            hudHandler.post(subtitleRenderTickRunnable)
        }
    }

    private fun renderExternalSubtitlesAtCurrentPosition(force: Boolean) {
        val subtitleView = binding.playerView.subtitleView ?: return
        if (subtitleDisabledByUser || externalSubtitleUri == null || externalSubtitleCues.isEmpty()) {
            if (lastRenderedExternalCueKey.isNotEmpty() || force) {
                lastRenderedExternalCueKey = ""
                subtitleView.setCues(emptyList())
            }
            return
        }

        val videoPosMs = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
        val targetSubTimeMs = videoPosMs - subtitleOffsetMs

        val matchingCues = findMatchingCuesAtTime(externalSubtitleCues, targetSubTimeMs)
        val key = if (matchingCues.isEmpty()) {
            ""
        } else {
            matchingCues.joinToString("|") { "${it.startMs}:${it.endMs}:${it.text}" }
        }

        if (!force && key == lastRenderedExternalCueKey) return
        lastRenderedExternalCueKey = key

        if (matchingCues.isEmpty()) {
            subtitleView.setCues(emptyList())
        } else {
            val media3Cues = matchingCues.map { item ->
                Cue.Builder()
                    .setText(item.text)
                    .build()
            }
            subtitleView.setCues(media3Cues)
        }
    }

    private fun findMatchingCuesAtTime(
        cues: List<SubtitleCueItem>,
        subTimeMs: Long
    ): List<SubtitleCueItem> {
        if (cues.isEmpty()) return emptyList()
        var low = 0
        var high = cues.size - 1
        var firstPossible = 0
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (cues[mid].startMs <= subTimeMs) {
                firstPossible = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        val scanStart = (firstPossible - 12).coerceAtLeast(0)
        val result = mutableListOf<SubtitleCueItem>()
        for (i in scanStart until cues.size) {
            val c = cues[i]
            if (c.startMs > subTimeMs) break
            if (subTimeMs in c.startMs..c.endMs) {
                result.add(c)
            }
        }
        return result
    }

    // ============================================================
    // Subtitle Sync Panel (Left side, compact + progress bar)
    // ============================================================
    private fun hasLoadedSubtitle(): Boolean {
        if (subtitleDisabledByUser) return false
        if (externalSubtitleUri != null) return true
        val exo = player ?: return false
        return exo.currentTracks.groups.any { it.type == C.TRACK_TYPE_TEXT }
    }

    private fun openSubtitleSyncPanel() {
        if (isScreenLocked) return
        closePlaylistDrawer()
        initialSubtitleOffsetBeforeSync = subtitleOffsetMs
        lastManualCueScrollElapsedMs = 0L
        isSubtitleSyncPanelOpen = true
        binding.subtitleSyncPanel.visibility = View.VISIBLE
        binding.btnDrawerHandle.visibility = View.GONE
        binding.playerView.hideController()

        updateSubtitleSyncOffsetUi()
        updateSyncPanelRuntimeState()

        if (externalSubtitleUri != null && !subtitleDisabledByUser) {
            if (externalSubtitleCues.isNotEmpty()) {
                activeSubtitleCues = externalSubtitleCues.toList()
                rebuildSubtitleCueList(activeSubtitleCues)
            } else {
                loadExternalSubtitleCues(externalSubtitleUri!!, openAfterLoad = false)
            }
        } else {
            activeSubtitleCues = embeddedSubtitleCues.toList()
            rebuildSubtitleCueList(activeSubtitleCues)
        }

        scheduleSubtitleRenderLoop()
    }

    private fun closeSubtitleSyncPanel(revertChanges: Boolean) {
        if (!isSubtitleSyncPanelOpen) return
        if (revertChanges && subtitleOffsetMs != initialSubtitleOffsetBeforeSync) {
            setSubtitleOffsetInternal(initialSubtitleOffsetBeforeSync, applyEmbeddedNow = true)
            showGestureHud("Dibatalkan (${formatOffsetShort(subtitleOffsetMs)})")
        }
        isSubtitleSyncPanelOpen = false
        isSyncSliding = false
        binding.subtitleSyncPanel.visibility = View.GONE
        binding.btnDrawerHandle.visibility =
            if (loadedChannels.size > 1 && !isScreenLocked && !isPlaylistDrawerOpen) View.VISIBLE else View.GONE
        scheduleSubtitleRenderLoop()
    }

    private fun loadExternalSubtitleCues(uri: Uri, openAfterLoad: Boolean) {
        val generation = ++subtitleLoadGeneration
        if (isSubtitleSyncPanelOpen) {
            activeSubtitleCues = emptyList()
            rebuildSubtitleCueList(emptyList(), placeholder = "Memuat baris subtitel...")
        }
        thread(name = "SubtitleLoader-$generation") {
            try {
                val raw = readTextFromUri(uri)
                val parsed = parseAnySubtitle(raw)
                if (isFinishing || isDestroyed || generation != subtitleLoadGeneration) return@thread
                runOnUiThread {
                    if (isFinishing || isDestroyed || generation != subtitleLoadGeneration) return@runOnUiThread
                    externalSubtitleCues.clear()
                    externalSubtitleCues.addAll(parsed)
                    lastRenderedExternalCueKey = ""
                    if (parsed.isEmpty()) {
                        Toast.makeText(
                            this,
                            "Format subtitle kosong atau tidak dikenali",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        renderExternalSubtitlesAtCurrentPosition(force = true)
                        scheduleSubtitleRenderLoop()
                        showGestureHud("Sub ON (${parsed.size} baris) $ICON_BULLET Buka Subtitle > Sync")
                    }
                    if (openAfterLoad && !isSubtitleSyncPanelOpen && parsed.isNotEmpty()) {
                        openSubtitleSyncPanel()
                    } else if (isSubtitleSyncPanelOpen && externalSubtitleUri == uri) {
                        activeSubtitleCues = externalSubtitleCues.toList()
                        rebuildSubtitleCueList(activeSubtitleCues)
                    }
                }
            } catch (e: Exception) {
                if (isFinishing || isDestroyed || generation != subtitleLoadGeneration) return@thread
                runOnUiThread {
                    if (isFinishing || isDestroyed || generation != subtitleLoadGeneration) return@runOnUiThread
                    Toast.makeText(
                        this,
                        "Gagal memuat subtitle: ${e.message ?: "Error"}",
                        Toast.LENGTH_SHORT
                    ).show()
                    if (isSubtitleSyncPanelOpen) {
                        rebuildSubtitleCueList(
                            emptyList(),
                            placeholder = "Gagal memuat baris subtitel"
                        )
                    }
                }
            }
        }
    }

    // ============================================================
    // Multi-Format Subtitle Parser
    // ============================================================
    private fun parseAnySubtitle(rawInput: String): List<SubtitleCueItem> {
        val raw = rawInput.removePrefix("\uFEFF").trim()
        if (raw.isEmpty()) return emptyList()

        val head = raw.take(1500).lowercase(Locale.US)
        val parsed = when {
            head.contains("[script info]") || head.contains("[events]") ||
                Regex("""(?m)^dialogue\s*:""", RegexOption.IGNORE_CASE).containsMatchIn(head) -> {
                parseAssOrSsa(raw)
            }

            head.contains("<tt") || head.contains("<tt:") ||
                Regex("""<p\b[^>]*\bbegin\s*=""", RegexOption.IGNORE_CASE).containsMatchIn(head) -> {
                parseTtmlXml(raw)
            }

            Regex("""(?m)^\{\d+\}\{\d+\}""").containsMatchIn(head) -> {
                parseMicroDvdSub(raw)
            }

            Regex("""(?m)^\[\d{1,2}:\d{2}[.:]\d{2,3}\]""").containsMatchIn(head) -> {
                parseLrc(raw)
            }

            Regex("""(?m)^(?:\d{1,2}:)?\d{1,2}:\d{2}[.,]\d{1,3}\s*,\s*(?:\d{1,2}:)?\d{1,2}:\d{2}[.,]\d{1,3}\s*$""")
                .containsMatchIn(head) -> {
                parseSbvOrSubViewer(raw)
            }

            else -> {
                parseSrtOrVtt(raw)
            }
        }

        return parsed
            .filter { it.text.isNotBlank() }
            .sortedBy { it.startMs }
    }

    private fun parseSrtOrVtt(rawText: String): List<SubtitleCueItem> {
        val cues = mutableListOf<SubtitleCueItem>()
        val normalized = rawText.replace("\r\n", "\n").replace('\r', '\n')
        val blocks = normalized.split(Regex("\\n\\s*\\n"))
        val timeRegex = Regex(
            """(?:(\d{1,2}):)?(\d{1,2}):(\d{1,2})[.,](\d{1,3})\s*-->\s*(?:(\d{1,2}):)?(\d{1,2}):(\d{1,2})[.,](\d{1,3})"""
        )
        for (block in blocks) {
            val lines = block.trim().split('\n')
            if (lines.isEmpty()) continue
            val timeLineIdx = lines.indexOfFirst { timeRegex.containsMatchIn(it) }
            if (timeLineIdx == -1) continue
            val match = timeRegex.find(lines[timeLineIdx]) ?: continue
            val g = match.groupValues
            val startMs = parseTimeParts(g[1], g[2], g[3], g[4])
            val endMs = parseTimeParts(g[5], g[6], g[7], g[8])
            val textLines = lines.drop(timeLineIdx + 1).filter { it.isNotBlank() }
            val text = cleanSubtitleText(textLines.joinToString("\n"))
            if (text.isNotEmpty()) {
                cues.add(SubtitleCueItem(startMs, endMs.coerceAtLeast(startMs + 500L), text))
            }
        }
        return cues
    }

    private fun parseAssOrSsa(rawText: String): List<SubtitleCueItem> {
        val cues = mutableListOf<SubtitleCueItem>()
        val lines = rawText.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        var startIdx = 1
        var endIdx = 2
        var textIdx = 9

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("Format:", ignoreCase = true)) {
                val cols = trimmed.substringAfter(":").split(",").map { it.trim().lowercase(Locale.US) }
                val s = cols.indexOf("start")
                val e = cols.indexOf("end")
                val t = cols.indexOf("text")
                if (s >= 0 && e >= 0 && t >= 0) {
                    startIdx = s
                    endIdx = e
                    textIdx = t
                }
            } else if (trimmed.startsWith("Dialogue:", ignoreCase = true)) {
                val payload = trimmed.substringAfter(":").trimStart()
                val parts = payload.split(",", limit = textIdx + 1)
                if (parts.size > textIdx) {
                    val startMs = parseAssTimestamp(parts[startIdx].trim())
                    val endMs = parseAssTimestamp(parts[endIdx].trim())
                    val rawDialogue = parts[textIdx]
                    if (rawDialogue.contains(Regex("""\{\\p[1-9]\d*\}"""))) continue
                    val cleaned = rawDialogue
                        .replace(Regex("""\{[^}]*\}"""), "")
                        .replace("\\N", "\n")
                        .replace("\\n", "\n")
                        .replace("\\h", " ")
                        .trim()
                    val text = cleanSubtitleText(cleaned)
                    if (startMs >= 0L && text.isNotEmpty()) {
                        cues.add(SubtitleCueItem(startMs, endMs.coerceAtLeast(startMs + 500L), text))
                    }
                }
            }
        }
        return cues
    }

    private fun parseAssTimestamp(ts: String): Long {
        val m = Regex("""(\d+):(\d{1,2}):(\d{1,2})[.,](\d{1,3})""").find(ts) ?: return -1L
        val h = m.groupValues[1].toLongOrNull() ?: 0L
        val min = m.groupValues[2].toLongOrNull() ?: 0L
        val sec = m.groupValues[3].toLongOrNull() ?: 0L
        val frac = m.groupValues[4]
        val ms = when (frac.length) {
            1 -> (frac.toLongOrNull() ?: 0L) * 100L
            2 -> (frac.toLongOrNull() ?: 0L) * 10L
            else -> frac.take(3).toLongOrNull() ?: 0L
        }
        return h * 3600_000L + min * 60_000L + sec * 1000L + ms
    }

    private fun parseTtmlXml(rawText: String): List<SubtitleCueItem> {
        val cues = mutableListOf<SubtitleCueItem>()
        val tickRateMatch = Regex("""tickRate\s*=\s*["'](\d+)["']""").find(rawText)
        val tickRate = tickRateMatch?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0L } ?: 10_000_000L

        val pRegex = Regex("""<p\b([^>]*)>(.*?)</p>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val beginRegex = Regex("""\bbegin\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val endRegex = Regex("""\bend\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val durRegex = Regex("""\bdur\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)

        for (match in pRegex.findAll(rawText)) {
            val attrs = match.groupValues[1]
            val inner = match.groupValues[2]
            val beginStr = beginRegex.find(attrs)?.groupValues?.get(1) ?: continue
            val startMs = parseTtmlTime(beginStr, tickRate)
            if (startMs < 0L) continue

            val endStr = endRegex.find(attrs)?.groupValues?.get(1)
            val durStr = durRegex.find(attrs)?.groupValues?.get(1)
            val endMs = when {
                endStr != null -> parseTtmlTime(endStr, tickRate)
                durStr != null -> startMs + parseTtmlTime(durStr, tickRate).coerceAtLeast(500L)
                else -> startMs + 2500L
            }

            val withNewlines = inner.replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
            val text = cleanSubtitleText(withNewlines)
            if (text.isNotEmpty()) {
                cues.add(SubtitleCueItem(startMs, endMs.coerceAtLeast(startMs + 500L), text))
            }
        }
        return cues
    }

    private fun parseTtmlTime(raw: String, tickRate: Long): Long {
        val v = raw.trim()
        if (v.endsWith("t", ignoreCase = true)) {
            val ticks = v.dropLast(1).toLongOrNull() ?: return -1L
            return (ticks * 1000L) / tickRate
        }
        if (v.endsWith("ms", ignoreCase = true)) {
            return v.dropLast(2).toDoubleOrNull()?.roundToLong() ?: -1L
        }
        if (v.endsWith("s", ignoreCase = true)) {
            return ((v.dropLast(1).toDoubleOrNull() ?: return -1L) * 1000.0).roundToLong()
        }
        if (v.endsWith("m", ignoreCase = true)) {
            return ((v.dropLast(1).toDoubleOrNull() ?: return -1L) * 60_000.0).roundToLong()
        }
        if (v.endsWith("h", ignoreCase = true)) {
            return ((v.dropLast(1).toDoubleOrNull() ?: return -1L) * 3600_000.0).roundToLong()
        }
        val clock = Regex("""(?:(\d+):)?(\d{1,2}):(\d{1,2})(?:[.,:](\d{1,3}))?""").find(v) ?: return -1L
        val h = clock.groupValues[1].toLongOrNull() ?: 0L
        val m = clock.groupValues[2].toLongOrNull() ?: 0L
        val s = clock.groupValues[3].toLongOrNull() ?: 0L
        val frac = clock.groupValues[4]
        val ms = when (frac.length) {
            0 -> 0L
            1 -> (frac.toLongOrNull() ?: 0L) * 100L
            2 -> (frac.toLongOrNull() ?: 0L) * 10L
            else -> frac.take(3).toLongOrNull() ?: 0L
        }
        return h * 3600_000L + m * 60_000L + s * 1000L + ms
    }

    private fun parseMicroDvdSub(rawText: String): List<SubtitleCueItem> {
        val cues = mutableListOf<SubtitleCueItem>()
        val lines = rawText.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        var fps = 23.976
        val lineRegex = Regex("""^\{(\d+)\}\{(\d+)\}(.*)$""")

        for (line in lines) {
            val m = lineRegex.find(line.trim()) ?: continue
            val startFrame = m.groupValues[1].toLongOrNull() ?: continue
            val endFrame = m.groupValues[2].toLongOrNull() ?: continue
            val content = m.groupValues[3].trim()
            if ((startFrame <= 1L && endFrame <= 1L) && content.toDoubleOrNull() != null) {
                val detectedFps = content.toDoubleOrNull()
                if (detectedFps != null && detectedFps in 10.0..120.0) {
                    fps = detectedFps
                }
                continue
            }
            val startMs = ((startFrame * 1000.0) / fps).roundToLong()
            val endMs = ((endFrame * 1000.0) / fps).roundToLong()
            val cleaned = content
                .replace(Regex("""\{[^}]*\}"""), "")
                .replace("|", "\n")
            val text = cleanSubtitleText(cleaned)
            if (text.isNotEmpty()) {
                cues.add(SubtitleCueItem(startMs, endMs.coerceAtLeast(startMs + 500L), text))
            }
        }
        return cues
    }

    private fun parseSbvOrSubViewer(rawText: String): List<SubtitleCueItem> {
        val cues = mutableListOf<SubtitleCueItem>()
        val normalized = rawText.replace("\r\n", "\n").replace('\r', '\n')
        val blocks = normalized.split(Regex("\\n\\s*\\n"))
        val timeRegex = Regex(
            """^(?:(\d{1,2}):)?(\d{1,2}):(\d{1,2})[.,](\d{1,3})\s*,\s*(?:(\d{1,2}):)?(\d{1,2}):(\d{1,2})[.,](\d{1,3})\s*$"""
        )
        for (block in blocks) {
            val lines = block.trim().split('\n')
            if (lines.isEmpty()) continue
            val timeLineIdx = lines.indexOfFirst { timeRegex.matches(it.trim()) }
            if (timeLineIdx == -1) continue
            val m = timeRegex.find(lines[timeLineIdx].trim()) ?: continue
            val g = m.groupValues
            val startMs = parseTimeParts(g[1], g[2], g[3], g[4])
            val endMs = parseTimeParts(g[5], g[6], g[7], g[8])
            val joined = lines.drop(timeLineIdx + 1)
                .filter { it.isNotBlank() }
                .joinToString("\n")
                .replace("[br]", "\n", ignoreCase = true)
            val text = cleanSubtitleText(joined)
            if (text.isNotEmpty()) {
                cues.add(SubtitleCueItem(startMs, endMs.coerceAtLeast(startMs + 500L), text))
            }
        }
        return cues
    }

    private fun parseLrc(rawText: String): List<SubtitleCueItem> {
        val lines = rawText.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        var lrcOffsetMs = 0L
        val entries = mutableListOf<Pair<Long, String>>()
        val tagRegex = Regex("""\[(\d{1,2}):(\d{2})[.:](\d{2,3})\]""")

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("[offset:", ignoreCase = true) && trimmed.endsWith("]")) {
                lrcOffsetMs = trimmed.substring(8, trimmed.length - 1).trim().toLongOrNull() ?: 0L
                continue
            }
            val matches = tagRegex.findAll(trimmed).toList()
            if (matches.isEmpty()) continue
            val textPart = cleanSubtitleText(trimmed.replace(tagRegex, "").trim())
            if (textPart.isEmpty()) continue
            for (m in matches) {
                val min = m.groupValues[1].toLongOrNull() ?: 0L
                val sec = m.groupValues[2].toLongOrNull() ?: 0L
                val frac = m.groupValues[3]
                val ms = if (frac.length == 2) (frac.toLongOrNull() ?: 0L) * 10L else (frac.toLongOrNull() ?: 0L)
                val ts = (min * 60_000L + sec * 1000L + ms + lrcOffsetMs).coerceAtLeast(0L)
                entries.add(ts to textPart)
            }
        }
        entries.sortBy { it.first }
        val cues = mutableListOf<SubtitleCueItem>()
        for (i in entries.indices) {
            val (start, txt) = entries[i]
            val nextStart = entries.getOrNull(i + 1)?.first
            val end = if (nextStart != null && nextStart > start) {
                nextStart.coerceAtMost(start + 8000L)
            } else {
                start + 4000L
            }
            cues.add(SubtitleCueItem(start, end.coerceAtLeast(start + 500L), txt))
        }
        return cues
    }

    private fun cleanSubtitleText(raw: String): String {
        val withoutTags = raw.replace(Regex("<[^>]+>"), "")
        return HtmlCompat.fromHtml(
            withoutTags.replace("\n", "<br/>"),
            HtmlCompat.FROM_HTML_MODE_LEGACY
        ).toString().trim()
    }

    private fun parseTimeParts(h: String, m: String, s: String, msStr: String): Long {
        val hours = if (h.isNotEmpty()) h.toLong() else 0L
        val mins = if (m.isNotEmpty()) m.toLong() else 0L
        val secs = if (s.isNotEmpty()) s.toLong() else 0L
        val ms = when (msStr.length) {
            1 -> msStr.toLong() * 100L
            2 -> msStr.toLong() * 10L
            else -> msStr.take(3).toLong()
        }
        return hours * 3600_000L + mins * 60_000L + secs * 1000L + ms
    }

    // ============================================================
    // Sync Cue List Builder & Active Cue Progress Bar
    // ============================================================
    private fun rebuildSubtitleCueList(
        cues: List<SubtitleCueItem>,
        placeholder: String? = null
    ) {
        val container = binding.subtitleCueListContainer
        container.removeAllViews()
        cueRowHolders.clear()
        lastHighlightedCueStartMs = null

        if (cues.isEmpty()) {
            val tv = TextView(this).apply {
                text = placeholder ?: "Belum ada baris subtitel.\nPutar adegan bersubtitel atau muat file/URL subtitel"
                textSize = 11.5f
                setTextColor(0xFF888888.toInt())
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(16), dp(10), dp(16))
            }
            container.addView(tv)
            return
        }

        cues.forEach { cue ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(7), dp(6), dp(7), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, dp(2), 0, dp(2))
                }
                isClickable = true
                isFocusable = true
            }

            val topLine = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }

            val tvTime = TextView(this).apply {
                text = formatCueTime(cue.startMs)
                textSize = 10.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(0xFF8AB4F8.toInt())
                setPadding(0, dp(1), dp(6), 0)
            }
            val tvText = TextView(this).apply {
                text = cue.text
                textSize = 12f
                setTextColor(0xFFBBBBBB.toInt())
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            topLine.addView(tvTime)
            topLine.addView(tvText)
            row.addView(topLine)

            val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = 0
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(3)
                ).apply {
                    topMargin = dp(4)
                }
            }
            val bgClip = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(2).toFloat()
                setColor(0x38FFFFFF)
            }
            val fgClip = android.graphics.drawable.ClipDrawable(
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(2).toFloat()
                    setColor(Color.WHITE)
                },
                Gravity.START,
                android.graphics.drawable.ClipDrawable.HORIZONTAL
            )
            progressBar.progressDrawable = android.graphics.drawable.LayerDrawable(arrayOf(bgClip, fgClip)).apply {
                setId(0, android.R.id.background)
                setId(1, android.R.id.progress)
            }
            row.addView(progressBar)

            row.setOnClickListener {
                val posMs = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
                val desiredOffset = (posMs - cue.startMs)
                    .coerceIn(MIN_SUBTITLE_OFFSET_MS, MAX_SUBTITLE_OFFSET_MS)
                selectedSyncCueStartMs = cue.startMs
                lastManualCueScrollElapsedMs = 0L
                setSubtitleOffsetInternal(desiredOffset, applyEmbeddedNow = true)
                showGestureHud(
                    "Synced $ICON_ARROW_RIGHT ${formatCueTime(cue.startMs)} (${formatOffsetShort(desiredOffset)})"
                )
            }

            container.addView(row)
            cueRowHolders.add(CueRowHolder(row, tvTime, tvText, progressBar, cue))
        }
        updateCueRowHighlights(forceScroll = true)
    }

    private fun updateCueRowHighlights(forceScroll: Boolean = false) {
        val posMs = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
        val targetSubTimeMs = posMs - subtitleOffsetMs

        var activeHolder: CueRowHolder? = null
        for (holder in cueRowHolders) {
            if (targetSubTimeMs in holder.cue.startMs..holder.cue.endMs) {
                activeHolder = holder
                break
            }
        }

        if (activeHolder != null) {
            val dur = (activeHolder.cue.endMs - activeHolder.cue.startMs).coerceAtLeast(1L)
            val ratio = ((targetSubTimeMs - activeHolder.cue.startMs).toFloat() / dur.toFloat())
                .coerceIn(0f, 1f)
            activeHolder.progressBar.progress = (ratio * 1000f).roundToInt()
        }

        val activeStart = activeHolder?.cue?.startMs
        if (!forceScroll && activeStart == lastHighlightedCueStartMs) return
        lastHighlightedCueStartMs = activeStart

        for (holder in cueRowHolders) {
            val isActive = holder.cue.startMs == activeStart
            val isPassed = holder.cue.endMs < targetSubTimeMs
            val isSelected = holder.cue.startMs == selectedSyncCueStartMs

            holder.row.background = createSelectableRowBg(isActive || isSelected)
            holder.progressBar.visibility = if (isActive) View.VISIBLE else View.GONE

            when {
                isActive -> {
                    holder.tvText.setTextColor(Color.WHITE)
                    holder.tvText.setTypeface(typeface, Typeface.BOLD)
                    holder.tvTime.setTextColor(0xFFFFD54F.toInt())
                }

                isPassed -> {
                    holder.tvText.setTextColor(0xFFE0E0E0.toInt())
                    holder.tvText.setTypeface(typeface, Typeface.NORMAL)
                    holder.tvTime.setTextColor(0xFF8AB4F8.toInt())
                }

                else -> {
                    holder.tvText.setTextColor(0xFF8E8E8E.toInt())
                    holder.tvText.setTypeface(typeface, Typeface.NORMAL)
                    holder.tvTime.setTextColor(0xFF6B8BB8.toInt())
                }
            }
        }

        val scrollView = binding.subtitleCueListContainer.parent as? ScrollView
        val nowElapsed = SystemClock.elapsedRealtime()
        if (activeHolder != null && scrollView != null &&
            (forceScroll || nowElapsed - lastManualCueScrollElapsedMs > 2500L)
        ) {
            scrollView.post {
                val targetY = (activeHolder.row.top - (scrollView.height / 2) + (activeHolder.row.height / 2))
                    .coerceAtLeast(0)
                scrollView.smoothScrollTo(0, targetY)
            }
        }
    }

    private fun updateSubtitleSyncOffsetUi() {
        val clampedForBar = subtitleOffsetMs.coerceIn(-SEEKBAR_RANGE_MS, SEEKBAR_RANGE_MS)
        val progress = ((clampedForBar + SEEKBAR_RANGE_MS) / SUBTITLE_OFFSET_STEP_MS)
            .toInt()
            .coerceIn(0, SUBTITLE_SEEKBAR_MAX)
        if (binding.subtitleOffsetSeekBar.progress != progress) {
            binding.subtitleOffsetSeekBar.progress = progress
        }
        binding.tvSubtitleSyncOffset.text = "${subtitleOffsetMs} ms"
        tvSyncStatusDesc?.text = when {
            subtitleOffsetMs > 0L ->
                "Subtitel ditampilkan ${subtitleOffsetMs} ms lebih lambat $ICON_BULLET Geser $ICON_ARROW_LEFT/$ICON_ARROW_RIGHT presisi 1 ms"
            subtitleOffsetMs < 0L ->
                "Subtitel ditampilkan ${abs(subtitleOffsetMs)} ms lebih cepat $ICON_BULLET Geser $ICON_ARROW_LEFT/$ICON_ARROW_RIGHT presisi 1 ms"
            else ->
                "Sinkronisasi normal (0 ms) $ICON_BULLET Geser $ICON_ARROW_LEFT/$ICON_ARROW_RIGHT pada video untuk presisi 1 ms"
        }
    }

    private fun updateSyncPanelRuntimeState() {
        val posMs = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
        binding.tvSubtitleSyncPos.text = "Video ${formatCueTimePrecise(posMs)}"
        updateCueRowHighlights(forceScroll = false)
    }

    private fun nudgeSubtitleOffset(deltaMs: Long, showHud: Boolean) {
        val next = (subtitleOffsetMs + deltaMs).coerceIn(MIN_SUBTITLE_OFFSET_MS, MAX_SUBTITLE_OFFSET_MS)
        setSubtitleOffsetInternal(next, applyEmbeddedNow = false)
        if (showHud) {
            showGestureHud("Subtitle ${formatOffsetShort(subtitleOffsetMs)}")
        }
    }

    private fun setSubtitleOffsetInternal(newOffsetMs: Long, applyEmbeddedNow: Boolean) {
        subtitleOffsetMs = newOffsetMs.coerceIn(MIN_SUBTITLE_OFFSET_MS, MAX_SUBTITLE_OFFSET_MS)
        updateSubtitleSyncOffsetUi()

        if (externalSubtitleUri != null && !subtitleDisabledByUser) {
            renderExternalSubtitlesAtCurrentPosition(force = true)
        } else if (applyEmbeddedNow) {
            applyEmbeddedSubtitleOffsetPreservingPosition()
        }
        updateCueRowHighlights(forceScroll = true)
    }

    private fun applyEmbeddedSubtitleOffsetPreservingPosition() {
        val exo = player ?: return
        val ch = currentChannel ?: return
        if (externalSubtitleUri != null && !subtitleDisabledByUser) return
        val posMs = exo.currentPosition.coerceAtLeast(0L)
        val wasPlaying = exo.playWhenReady
        playChannel(
            ch,
            startPositionMs = posMs,
            autoPlay = wasPlaying,
            resetSpeed = false
        )
    }

    private fun formatOffsetShort(ms: Long): String {
        val sign = if (ms > 0L) "+" else ""
        return String.format(Locale.US, "%s%d ms (%+.3fs)", sign, ms, ms / 1000.0)
    }

    private fun formatCueTime(ms: Long): String {
        val totalMs = ms.coerceAtLeast(0L)
        val totalSec = totalMs / 1000L
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        val tenths = (totalMs % 1000L) / 100L
        return String.format(Locale.US, "%02d:%02d.%d", mins, secs, tenths)
    }

    private fun formatCueTimePrecise(ms: Long): String {
        val totalMs = ms.coerceAtLeast(0L)
        val totalSec = totalMs / 1000L
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        val millis = totalMs % 1000L
        return String.format(Locale.US, "%02d:%02d.%03d", mins, secs, millis)
    }

    // ============================================================
    // Right-Side Playlist Drawer (M3U Grouping + Channel Logo)
    // ============================================================
    private fun openPlaylistDrawer() {
        if (loadedChannels.size <= 1) return
        closeSubtitleSyncPanel(revertChanges = false)
        isPlaylistDrawerOpen = true
        val currentIdx = loadedChannels.indexOf(currentChannel)
        if (currentIdx >= 0) {
            val activeGroup = resolveChannelGroup(currentIdx, loadedChannels[currentIdx])
            collapsedPlaylistGroups.remove(activeGroup)
        }
        rebuildPlaylistDrawerItems()
        binding.playlistDrawer.visibility = View.VISIBLE
        binding.btnDrawerHandle.visibility = View.GONE
        binding.playerView.hideController()
    }

    private fun closePlaylistDrawer() {
        isPlaylistDrawerOpen = false
        binding.playlistDrawer.visibility = View.GONE
        binding.btnDrawerHandle.visibility =
            if (loadedChannels.size > 1 && !isScreenLocked && !isSubtitleSyncPanelOpen) View.VISIBLE else View.GONE
    }

    private fun togglePlaylistDrawer() {
        if (isPlaylistDrawerOpen) closePlaylistDrawer() else openPlaylistDrawer()
    }

    private fun rebuildPlaylistDrawerItems() {
        val container = binding.drawerListContainer
        container.removeAllViews()

        val currentIdx = loadedChannels.indexOf(currentChannel)

        data class IndexedChannel(val index: Int, val channel: M3uChannel, val group: String)

        val indexedAll = loadedChannels.mapIndexed { idx, ch ->
            IndexedChannel(idx, ch, resolveChannelGroup(idx, ch))
        }
        val groupedMap = linkedMapOf<String, MutableList<IndexedChannel>>()
        for (item in indexedAll) {
            groupedMap.getOrPut(item.group) { mutableListOf() }.add(item)
        }

        if (selectedPlaylistGroup != null && !groupedMap.containsKey(selectedPlaylistGroup)) {
            selectedPlaylistGroup = null
        }

        val visibleCount = if (selectedPlaylistGroup == null) {
            loadedChannels.size
        } else {
            groupedMap[selectedPlaylistGroup]?.size ?: 0
        }
        binding.tvDrawerCount.text = if (selectedPlaylistGroup == null) {
            "${loadedChannels.size} ch $ICON_BULLET ${groupedMap.size} grup"
        } else {
            "$visibleCount/${loadedChannels.size} ch"
        }

        if (groupedMap.size > 1) {
            val chipScroll = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                setPadding(dp(8), dp(6), dp(8), dp(6))
            }
            val chipRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            fun addFilterChip(label: String, groupKey: String?) {
                val isSelected = selectedPlaylistGroup == groupKey
                val chip = TextView(this).apply {
                    text = label
                    textSize = 11.5f
                    setTypeface(typeface, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(if (isSelected) Color.WHITE else 0xFFCCCCCC.toInt())
                    setPadding(dp(11), dp(5), dp(11), dp(5))
                    background = createGroupChipBg(isSelected)
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginEnd = dp(6)
                    }
                    setOnClickListener {
                        selectedPlaylistGroup = groupKey
                        if (groupKey != null) {
                            collapsedPlaylistGroups.remove(groupKey)
                        }
                        rebuildPlaylistDrawerItems()
                    }
                }
                chipRow.addView(chip)
            }

            addFilterChip("Semua (${loadedChannels.size})", null)
            groupedMap.forEach { (grpName, list) ->
                addFilterChip("$grpName (${list.size})", grpName)
            }

            chipScroll.addView(chipRow)
            container.addView(chipScroll)
        }

        fun buildChannelCard(item: IndexedChannel): LinearLayout {
            val index = item.index
            val ch = item.channel
            val groupStr = item.group
            val isSelected = index == currentIdx

            val itemRoot = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = createDrawerItemBg(isSelected)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(dp(8), dp(4), dp(8), dp(4))
                }
                setOnClickListener {
                    if (ch == currentChannel && player != null) {
                        val p = player
                        if (p != null && !p.isPlaying && p.playbackState == Player.STATE_READY) {
                            p.play()
                        }
                    } else {
                        playChannel(ch)
                    }
                    rebuildPlaylistDrawerItems()
                }
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }

            val thumb = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(88), dp(50)).apply {
                    marginEnd = dp(10)
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(4).toFloat()
                    setColor(if (isSelected) 0xFF233242.toInt() else 0xFF1D222A.toInt())
                    setStroke(dp(1), if (isSelected) 0xFF66B2FF.toInt() else 0xFF3A3A3A.toInt())
                }
            }
            val logoImageView = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(6), dp(5), dp(6), dp(5))
                visibility = View.GONE
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            val playIcon = TextView(this).apply {
                text = ICON_PLAY
                textSize = 16f
                setTextColor(if (isSelected) Color.WHITE else 0xFFCCCCCC.toInt())
                gravity = Gravity.CENTER
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            val idxBadge = TextView(this).apply {
                text = "${index + 1}"
                textSize = 10f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setBackgroundColor(0xAA000000.toInt())
                setPadding(dp(5), dp(1), dp(5), dp(1))
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.START
                )
            }
            thumb.addView(logoImageView)
            thumb.addView(playIcon)
            thumb.addView(idxBadge)

            val logoUrl = resolveChannelLogoUrl(index, ch)
            loadChannelLogoInto(logoImageView, playIcon, logoUrl, ch.headers)

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvTitle = TextView(this).apply {
                text = ch.title
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(if (isSelected) Color.WHITE else 0xFFF0F0F0.toInt())
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            val drmTag = ch.drmScheme?.takeIf { it.isNotBlank() }?.uppercase()?.let { " $ICON_BULLET $it" } ?: ""
            val hostStr = runCatching { Uri.parse(ch.streamUrl).host }.getOrNull() ?: "Stream"
            val tvMeta = TextView(this).apply {
                text = if (isSelected) "Sedang diputar $ICON_BULLET $groupStr$drmTag" else "$groupStr$drmTag"
                textSize = 11f
                setTextColor(if (isSelected) 0xFF8AB4F8.toInt() else 0xFF999999.toInt())
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
            }
            textCol.addView(tvTitle)
            textCol.addView(tvMeta)

            topRow.addView(thumb)
            topRow.addView(textCol)
            itemRoot.addView(topRow)

            val tvDesc = TextView(this).apply {
                text = "$hostStr\n${ch.streamUrl}"
                textSize = 11f
                setTextColor(0xFF888888.toInt())
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(6), 0, 0)
            }
            itemRoot.addView(tvDesc)
            return itemRoot
        }

        val targetGroups: Map<String, List<IndexedChannel>> = if (selectedPlaylistGroup != null) {
            val selectedName = selectedPlaylistGroup!!
            mapOf(selectedName to (groupedMap[selectedName] ?: emptyList()))
        } else {
            groupedMap
        }

        val showGroupHeaders = groupedMap.size > 1
        targetGroups.forEach { (grpName, itemsInGroup) ->
            val isCollapsed = (selectedPlaylistGroup == null) && collapsedPlaylistGroups.contains(grpName)
            val hasPlayingChannel = itemsInGroup.any { it.index == currentIdx }

            if (showGroupHeaders) {
                val headerRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(7), dp(10), dp(7))
                    background = createGroupHeaderBg()
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        setMargins(dp(8), dp(6), dp(8), dp(2))
                    }
                    if (selectedPlaylistGroup == null) {
                        setOnClickListener {
                            if (collapsedPlaylistGroups.contains(grpName)) {
                                collapsedPlaylistGroups.remove(grpName)
                            } else {
                                collapsedPlaylistGroups.add(grpName)
                            }
                            rebuildPlaylistDrawerItems()
                        }
                    }
                }

                val arrow = when {
                    selectedPlaylistGroup != null -> ICON_SQUARE_CONTAIN
                    isCollapsed -> ICON_ARROW_RIGHT_TRI
                    else -> ICON_ARROW_DOWN_TRI
                }
                val tvGroupTitle = TextView(this).apply {
                    text = "$arrow  $grpName"
                    textSize = 12f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(if (hasPlayingChannel) 0xFF8AB4F8.toInt() else 0xFFE0E0E0.toInt())
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val tvGroupCount = TextView(this).apply {
                    text = "${itemsInGroup.size}"
                    textSize = 11f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(0xFFB0BEC5.toInt())
                    setPadding(dp(6), 0, 0, 0)
                }
                headerRow.addView(tvGroupTitle)
                headerRow.addView(tvGroupCount)
                container.addView(headerRow)
            }

            if (!isCollapsed) {
                itemsInGroup.forEach { item ->
                    container.addView(buildChannelCard(item))
                }
            }
        }
    }

    private fun setCenterControlsVisible(visible: Boolean) {
        binding.playerView.findViewById<View>(R.id.centerSeekBar)?.visibility =
            if (visible) View.VISIBLE else View.GONE
    }

    private fun suppressPlayerControllerDuringGesture() {
        binding.playerView.controllerShowTimeoutMs = 0
        binding.playerView.hideController()
        hudHandler.removeCallbacks(suppressControllerRunnable)
        hudHandler.post(suppressControllerRunnable)
        hudHandler.postDelayed(suppressControllerRunnable, 60L)
    }

    private fun restorePlayerControllerTimeout() {
        hudHandler.removeCallbacks(suppressControllerRunnable)
        binding.playerView.controllerShowTimeoutMs = 4000
    }

    private fun setPlaybackSpeedInternal(speed: Float) {
        currentPlaybackSpeed = speed
        player?.playbackParameters = PlaybackParameters(speed, 1.0f)
    }

    private fun lockCurrentSpeed() {
        isSpeedAdjusting = false
        isScrubbingByLongPress = false
        isSpeedLocked = true
        lockedPlaybackSpeed = currentPlaybackSpeed
        setPlaybackSpeedInternal(lockedPlaybackSpeed)
        speedometerView.setSpeed(lockedPlaybackSpeed, locked = true, adjusting = false, animate = true)
        speedometerView.visibility = View.VISIBLE
        tvSpeedLockedBadge.visibility = View.GONE
        showGestureHud("Speed Locked: ${String.format(Locale.US, "%.2fx", lockedPlaybackSpeed)}")
        hudHandler.removeCallbacks(hideSpeedHudRunnable)
        hudHandler.postDelayed(hideSpeedHudRunnable, 1400L)
    }

    private fun unlockSpeedLock() {
        isSpeedLocked = false
        isSpeedAdjusting = false
        isScrubbingByLongPress = false
        isFastForwarding2x = false
        lockedPlaybackSpeed = 1.0f
        setPlaybackSpeedInternal(1.0f)
        speedometerView.setSpeed(1.0f, locked = false, adjusting = false, animate = true)
        tvSpeedLockedBadge.visibility = View.GONE
        showGestureHud("Speed Unlocked (1.0x)")
        hudHandler.removeCallbacks(hideSpeedHudRunnable)
        hudHandler.postDelayed(hideSpeedHudRunnable, 600L)
        restorePlayerControllerTimeout()
    }

    private fun resetLongPressState() {
        if (isFastForwarding2x || isScrubbingByLongPress || isSpeedAdjusting) {
            isFastForwarding2x = false
            isScrubbingByLongPress = false
            isSpeedAdjusting = false
            lastLiveSeekElapsedMs = 0L
            if (isSpeedLocked) {
                setPlaybackSpeedInternal(lockedPlaybackSpeed)
            } else {
                setPlaybackSpeedInternal(1.0f)
            }
            speedometerView.visibility = View.GONE
            binding.tvGestureHud.visibility = View.GONE
            restorePlayerControllerTimeout()
        }
    }

    private fun syncTimeBarImmediate(positionMs: Long) {
        val exo = player ?: return
        val clampedPos = positionMs.coerceAtLeast(0L)

        val posId = resources.getIdentifier("exo_position", "id", packageName)
        if (posId != 0) {
            (binding.playerView.findViewById<View>(posId) as? TextView)?.text =
                formatTimeMs(clampedPos)
        }

        val progressId = resources.getIdentifier("exo_progress", "id", packageName)
        if (progressId != 0) {
            val progressView = binding.playerView.findViewById<View>(progressId) as? TimeBar
            if (progressView != null) {
                val duration = exo.duration.takeIf { it > 0L && it != C.TIME_UNSET } ?: 0L
                val buffered = exo.bufferedPosition.coerceAtLeast(clampedPos)
                progressView.setPosition(clampedPos)
                progressView.setBufferedPosition(buffered)
                if (duration > 0L) {
                    progressView.setDuration(duration)
                }
            }
        }
    }

    private fun seekOnTheFly(targetMs: Long, showControllerAfter: Boolean) {
        val exo = player ?: return

        if (!exo.isCurrentMediaItemSeekable) {
            showGestureHud("Stream tidak mendukung seek")
            return
        }

        val duration = exo.duration.takeIf { it > 0L && it != C.TIME_UNSET }
        val clamped = if (duration != null) {
            targetMs.coerceIn(0L, duration)
        } else {
            targetMs.coerceAtLeast(0L)
        }

        exo.seekTo(clamped)
        syncTimeBarImmediate(clamped)
        if (externalSubtitleUri != null && !subtitleDisabledByUser) {
            renderExternalSubtitlesAtCurrentPosition(force = true)
        }

        if (showControllerAfter) {
            restorePlayerControllerTimeout()
            binding.playerView.showController()
        } else {
            suppressPlayerControllerDuringGesture()
        }
    }

    private fun updateHeaderLabels() {
        val pv = binding.playerView
        val tvChannelRes = pv.findViewById<TextView>(R.id.tvChannelResolution)
        val tvMediaTitle = pv.findViewById<TextView>(R.id.tvMediaTitle)

        val channelName = currentChannel?.title?.takeIf { it.isNotBlank() } ?: "Stream"
        val resText = if (currentVideoWidth > 0 && currentVideoHeight > 0) {
            " - ${currentVideoWidth}x${currentVideoHeight}"
        } else {
            ""
        }
        tvChannelRes?.text = "$channelName$resText"

        val programName = currentProgramTitle?.takeIf { it.isNotBlank() }
        if (!programName.isNullOrEmpty() && programName != channelName) {
            tvMediaTitle?.text = programName
            tvMediaTitle?.visibility = View.VISIBLE
        } else {
            tvMediaTitle?.text = channelName
            tvMediaTitle?.visibility = View.VISIBLE
        }
    }

    private fun updatePlayPauseIcon(isPlaying: Boolean) {
        val btnPlayPause = binding.playerView.findViewById<ImageButton>(R.id.btnPlayPause)
        btnPlayPause?.setImageResource(
            if (isPlaying) R.drawable.ic_pause_big else R.drawable.ic_play_big
        )
    }

    private fun setScreenLock(locked: Boolean) {
        isScreenLocked = locked
        if (locked) {
            closePlaylistDrawer()
            closeSubtitleSyncPanel(revertChanges = false)
            resetLongPressState()
            binding.playerView.hideController()
            binding.playerView.useController = false
            binding.btnUnlockScreen.visibility = View.VISIBLE
            binding.btnDrawerHandle.visibility = View.GONE
            showGestureHud(getString(R.string.lock_button))
        } else {
            binding.btnUnlockScreen.visibility = View.GONE
            binding.playerView.useController = true
            restorePlayerControllerTimeout()
            binding.playerView.showController()
            if (loadedChannels.size > 1) {
                binding.btnDrawerHandle.visibility = View.VISIBLE
            }
            showGestureHud(getString(R.string.unlock_button))
        }
    }

    private fun setupControlButtons() {
        val pv = binding.playerView

        pv.findViewById<ImageButton>(R.id.btnBack)?.setOnClickListener {
            when {
                isSubtitleSyncPanelOpen -> closeSubtitleSyncPanel(revertChanges = true)
                isPlaylistDrawerOpen -> closePlaylistDrawer()
                else -> finish()
            }
        }

        pv.findViewById<View>(R.id.actionPlaylist)?.setOnClickListener {
            showChannelPicker()
        }

        pv.findViewById<ImageButton>(R.id.btnRew5)?.setOnClickListener {
            val cur = player?.currentPosition ?: 0L
            seekOnTheFly(cur - 5000L, showControllerAfter = true)
            showGestureHud("<<< -5s")
        }

        pv.findViewById<ImageButton>(R.id.btnPlayPause)?.setOnClickListener {
            val exo = player ?: return@setOnClickListener
            if (exo.isPlaying) {
                exo.pause()
            } else {
                exo.play()
            }
        }

        pv.findViewById<ImageButton>(R.id.btnFwd5)?.setOnClickListener {
            val cur = player?.currentPosition ?: 0L
            seekOnTheFly(cur + 5000L, showControllerAfter = true)
            showGestureHud("+5s >>>")
        }

        pv.findViewById<View>(R.id.actionLock)?.setOnClickListener {
            setScreenLock(true)
        }

        binding.btnUnlockScreen.setOnClickListener {
            setScreenLock(false)
        }

        pv.findViewById<View>(R.id.actionResizeMode)?.setOnClickListener {
            showResizeModeDialog()
        }

        pv.findViewById<View>(R.id.actionMediaTrack)?.setOnClickListener {
            showMediaTrackDialog()
        }

        pv.findViewById<View>(R.id.actionSubtitle)?.setOnClickListener {
            showSubtitleOptionsDialog()
        }

        pv.findViewById<ImageButton>(R.id.btnFullscreen)?.apply {
            setOnClickListener { toggleFullscreen() }
            setOnLongClickListener {
                showGestureHud(getString(R.string.fullscreen_hint))
                true
            }
        }

        pv.findViewById<ImageButton>(R.id.btnPip)?.apply {
            setOnClickListener { enterPipMode() }
            setOnLongClickListener {
                showGestureHud(getString(R.string.pip_hint))
                true
            }
        }
    }

    private fun setupTouchGestures() {
        var gestureStartX = 0f
        var gestureStartY = 0f
        var isVerticalSwipe = false
        var swipeSideRight = false
        var initialVolume = 0
        var initialBrightness = 0.5f

        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onLongPress(e: MotionEvent) {
                if (isScreenLocked || isSubtitleSyncPanelOpen) return
                val exoPlayer = player ?: return
                isFastForwarding2x = true
                isScrubbingByLongPress = false
                isSpeedAdjusting = false
                lastLiveSeekElapsedMs = 0L
                scrubStartX = e.x
                scrubStartY = e.y
                speedAdjustOriginY = e.y
                scrubOriginPositionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
                scrubTargetPositionMs = scrubOriginPositionMs

                if (isSpeedLocked) {
                    speedAdjustOriginSpeed = lockedPlaybackSpeed
                    setPlaybackSpeedInternal(lockedPlaybackSpeed)
                    speedometerView.setSpeed(
                        lockedPlaybackSpeed,
                        locked = true,
                        adjusting = false,
                        animate = false
                    )
                    speedometerView.visibility = View.VISIBLE
                    binding.tvGestureHud.visibility = View.GONE
                } else {
                    speedAdjustOriginSpeed = 2.0f
                    setPlaybackSpeedInternal(2.0f)
                    speedometerView.setSpeed(2.0f, locked = false, adjusting = false, animate = false)
                    binding.tvGestureHud.text =
                        "2x >>  |  Swipe $ICON_ARROW_LEFT/$ICON_ARROW_RIGHT Seek $ICON_BULLET $ICON_ARROW_UP/$ICON_ARROW_DOWN Speed $ICON_BULLET $ICON_ARROW_LEFT Lock"
                    binding.tvGestureHud.visibility = View.VISIBLE
                    hudHandler.removeCallbacks(hideHudRunnable)
                }
                suppressPlayerControllerDuringGesture()
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (isScreenLocked || isSubtitleSyncPanelOpen) return true
                suppressPlayerControllerDuringGesture()
                val width = binding.playerView.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
                val cur = player?.currentPosition ?: 0L
                if (e.x < width * 0.45f) {
                    seekOnTheFly(cur - 5000L, showControllerAfter = false)
                    showGestureHud("<<< -5s")
                } else if (e.x > width * 0.55f) {
                    seekOnTheFly(cur + 5000L, showControllerAfter = false)
                    showGestureHud("+5s >>>")
                }
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (isScreenLocked) {
                    binding.btnUnlockScreen.visibility =
                        if (binding.btnUnlockScreen.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    return true
                }
                if (isSubtitleSyncPanelOpen) {
                    val exo = player
                    if (exo != null) {
                        if (exo.isPlaying) {
                            exo.pause()
                            showGestureHud("$ICON_PAUSE Paused (Geser $ICON_ARROW_LEFT/$ICON_ARROW_RIGHT untuk 1 ms)")
                        } else {
                            exo.play()
                            showGestureHud("$ICON_PLAY Playing")
                        }
                    }
                    return true
                }
                if (isFastForwarding2x || isScrubbingByLongPress || isSpeedAdjusting) {
                    suppressPlayerControllerDuringGesture()
                    return true
                }
                restorePlayerControllerTimeout()
                if (binding.playerView.isControllerFullyVisible) {
                    binding.playerView.hideController()
                } else {
                    binding.playerView.showController()
                }
                return true
            }
        })

        binding.playerView.setOnTouchListener { view, event ->
            val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 2f

            if (isSubtitleSyncPanelOpen && !isScreenLocked) {
                gestureDetector.onTouchEvent(event)
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        syncSlideStartX = event.x
                        syncSlideStartOffsetMs = subtitleOffsetMs
                        isSyncSliding = false
                    }

                    MotionEvent.ACTION_MOVE -> {
                        val dxPx = event.x - syncSlideStartX
                        val dxDp = dxPx / density
                        if (!isSyncSliding && abs(dxDp) >= 1.0f) {
                            isSyncSliding = true
                        }
                        if (isSyncSliding) {
                            val absDp = abs(dxDp)
                            val deltaMs = if (absDp <= 60f) {
                                dxDp.roundToLong()
                            } else {
                                val sign = if (dxDp >= 0f) 1L else -1L
                                sign * (60L + ((absDp - 60f) * 4f).roundToLong())
                            }
                            val targetOffset = (syncSlideStartOffsetMs + deltaMs)
                                .coerceIn(MIN_SUBTITLE_OFFSET_MS, MAX_SUBTITLE_OFFSET_MS)
                            if (targetOffset != subtitleOffsetMs) {
                                setSubtitleOffsetInternal(targetOffset, applyEmbeddedNow = false)
                            }
                            binding.tvGestureHud.text =
                                "$ICON_SYNC Sub Offset: ${formatOffsetShort(subtitleOffsetMs)}"
                            binding.tvGestureHud.visibility = View.VISIBLE
                            hudHandler.removeCallbacks(hideHudRunnable)
                        }
                    }

                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (isSyncSliding) {
                            isSyncSliding = false
                            if (externalSubtitleUri == null && !subtitleDisabledByUser) {
                                applyEmbeddedSubtitleOffsetPreservingPosition()
                            }
                            hudHandler.removeCallbacks(hideHudRunnable)
                            hudHandler.postDelayed(hideHudRunnable, 1100L)
                        }
                    }
                }
                return@setOnTouchListener true
            }

            gestureDetector.onTouchEvent(event)

            if (isScreenLocked) {
                return@setOnTouchListener true
            }

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    gestureStartX = event.x
                    gestureStartY = event.y
                    isVerticalSwipe = false
                    isScrubbingByLongPress = false
                    val w = view.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
                    swipeSideRight = event.x >= w * 0.5f
                    initialVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    val curBright = window.attributes.screenBrightness
                    initialBrightness = if (curBright < 0f) 0.5f else curBright
                }

                MotionEvent.ACTION_MOVE -> {
                    val dxDp = (event.x - gestureStartX) / density
                    val dyDp = (gestureStartY - event.y) / density

                    if (isSpeedLocked && !isFastForwarding2x) {
                        if (dxDp >= 36f && abs(dxDp) > abs(dyDp) * 1.2f) {
                            unlockSpeedLock()
                            return@setOnTouchListener true
                        }
                    }

                    if (isFastForwarding2x) {
                        suppressPlayerControllerDuringGesture()
                        val dxFromLongPress = (event.x - scrubStartX) / density
                        val dyFromLongPress = (scrubStartY - event.y) / density

                        if (isSpeedLocked && !isSpeedAdjusting && !isScrubbingByLongPress &&
                            dxFromLongPress >= 36f && abs(dxFromLongPress) > abs(dyFromLongPress) * 1.2f
                        ) {
                            unlockSpeedLock()
                            return@setOnTouchListener true
                        }

                        if (!isScrubbingByLongPress && !isSpeedAdjusting) {
                            if (abs(dyFromLongPress) >= 8f &&
                                abs(dyFromLongPress) > abs(dxFromLongPress) * 1.15f
                            ) {
                                isSpeedAdjusting = true
                                isScrubbingByLongPress = false
                                speedAdjustOriginY = event.y
                                speedAdjustOriginSpeed =
                                    if (isSpeedLocked) lockedPlaybackSpeed else currentPlaybackSpeed
                                speedometerView.visibility = View.VISIBLE
                                tvSpeedLockedBadge.visibility = View.GONE
                                binding.tvGestureHud.visibility = View.GONE
                            } else if (abs(dxFromLongPress) >= 8f &&
                                abs(dxFromLongPress) > abs(dyFromLongPress) * 1.15f
                            ) {
                                isScrubbingByLongPress = true
                                isSpeedAdjusting = false
                                lastLiveSeekElapsedMs = 0L
                                if (!isSpeedLocked) {
                                    setPlaybackSpeedInternal(1.0f)
                                }
                                speedometerView.visibility = View.GONE
                            }
                        }

                        if (isSpeedAdjusting) {
                            if (dxFromLongPress <= -35f &&
                                abs(dxFromLongPress) > abs(dyFromLongPress) * 0.6f
                            ) {
                                lockCurrentSpeed()
                                return@setOnTouchListener true
                            }

                            val dySinceAdjust = (speedAdjustOriginY - event.y) / density
                            val rawSpeed = speedAdjustOriginSpeed + dySinceAdjust * 0.02f
                            val roundedSpeed =
                                (rawSpeed.coerceIn(
                                    StraightSpeedometerView.MIN_SPEED,
                                    StraightSpeedometerView.MAX_SPEED
                                ) * 20f).roundToInt() / 20f
                            val finalSpeed = roundedSpeed.coerceIn(
                                StraightSpeedometerView.MIN_SPEED,
                                StraightSpeedometerView.MAX_SPEED
                            )
                            setPlaybackSpeedInternal(finalSpeed)
                            speedometerView.setSpeed(
                                finalSpeed,
                                locked = false,
                                adjusting = true,
                                animate = true
                            )
                            speedometerView.visibility = View.VISIBLE
                            binding.tvGestureHud.visibility = View.GONE
                            return@setOnTouchListener true
                        }

                        if (isScrubbingByLongPress) {
                            val exoPlayer = player
                            val deltaMs = (dxFromLongPress * (1000f / 10f)).toLong()
                            val durationMs = exoPlayer?.duration?.takeIf { it > 0L && it != C.TIME_UNSET }
                            val rawTarget = scrubOriginPositionMs + deltaMs
                            val clampedTarget = if (durationMs != null) {
                                rawTarget.coerceIn(0L, durationMs)
                            } else {
                                rawTarget.coerceAtLeast(0L)
                            }
                            scrubTargetPositionMs = clampedTarget

                            syncTimeBarImmediate(clampedTarget)
                            val diffSec = (clampedTarget - scrubOriginPositionMs) / 1000L
                            val sign = if (diffSec >= 0) "+" else ""
                            binding.tvGestureHud.text =
                                "${formatTimeMs(clampedTarget)} ($sign${diffSec}s)"
                            binding.tvGestureHud.visibility = View.VISIBLE
                            hudHandler.removeCallbacks(hideHudRunnable)

                            val nowElapsed = SystemClock.elapsedRealtime()
                            if (nowElapsed - lastLiveSeekElapsedMs >= 350L) {
                                lastLiveSeekElapsedMs = nowElapsed
                                exoPlayer?.seekTo(clampedTarget)
                            }
                        }
                        return@setOnTouchListener true
                    }

                    val dx = abs(event.x - gestureStartX)
                    val dy = gestureStartY - event.y
                    if (!isVerticalSwipe && abs(dy) > 32f && abs(dy) > dx * 1.4f) {
                        isVerticalSwipe = true
                        binding.playerView.hideController()
                    }

                    if (isVerticalSwipe) {
                        val h = view.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
                        val deltaRatio = (dy / (h * 0.65f)).coerceIn(-1f, 1f)
                        if (swipeSideRight) {
                            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                            val targetVol =
                                (initialVolume + (deltaRatio * maxVol).toInt()).coerceIn(0, maxVol)
                            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                            val pct = if (maxVol > 0) (targetVol * 100) / maxVol else 0
                            showGestureHud("Vol $pct%")
                        } else {
                            val targetBright = (initialBrightness + deltaRatio).coerceIn(0.05f, 1.0f)
                            val attrs = window.attributes
                            attrs.screenBrightness = targetBright
                            window.attributes = attrs
                            showGestureHud("Bright ${(targetBright * 100).toInt()}%")
                        }
                        return@setOnTouchListener true
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (isSpeedAdjusting) {
                        isSpeedAdjusting = false
                        isFastForwarding2x = false
                        isScrubbingByLongPress = false
                        if (!isSpeedLocked) {
                            setPlaybackSpeedInternal(1.0f)
                            speedometerView.setSpeed(
                                1.0f,
                                locked = false,
                                adjusting = false,
                                animate = true
                            )
                            hudHandler.removeCallbacks(hideSpeedHudRunnable)
                            hudHandler.postDelayed(hideSpeedHudRunnable, 350L)
                        } else {
                            speedometerView.setSpeed(
                                lockedPlaybackSpeed,
                                locked = true,
                                adjusting = false,
                                animate = false
                            )
                            hudHandler.removeCallbacks(hideSpeedHudRunnable)
                            hudHandler.postDelayed(hideSpeedHudRunnable, 1200L)
                        }
                        suppressPlayerControllerDuringGesture()
                        hudHandler.postDelayed({ restorePlayerControllerTimeout() }, 350L)
                        return@setOnTouchListener true
                    }

                    if (isFastForwarding2x) {
                        val shouldSeek = isScrubbingByLongPress
                        val targetMs = scrubTargetPositionMs
                        isFastForwarding2x = false
                        isScrubbingByLongPress = false
                        isSpeedAdjusting = false
                        lastLiveSeekElapsedMs = 0L

                        if (!isSpeedLocked) {
                            setPlaybackSpeedInternal(1.0f)
                        } else {
                            setPlaybackSpeedInternal(lockedPlaybackSpeed)
                        }
                        speedometerView.visibility = View.GONE
                        if (isSpeedLocked) {
                            tvSpeedLockedBadge.text =
                                "$ICON_BOLT ${String.format(Locale.US, "%.2fx", lockedPlaybackSpeed)} LOCKED $ICON_BULLET Swipe $ICON_ARROW_RIGHT to unlock"
                            tvSpeedLockedBadge.visibility = View.VISIBLE
                        } else {
                            tvSpeedLockedBadge.visibility = View.GONE
                        }

                        if (shouldSeek) {
                            player?.seekTo(targetMs)
                            syncTimeBarImmediate(targetMs)
                            showGestureHud(formatTimeMs(targetMs))
                        } else {
                            binding.tvGestureHud.visibility = View.GONE
                        }
                        suppressPlayerControllerDuringGesture()
                        hudHandler.postDelayed({ restorePlayerControllerTimeout() }, 350L)
                        return@setOnTouchListener true
                    }

                    if (isVerticalSwipe) {
                        isVerticalSwipe = false
                    }
                }
            }
            true
        }
    }

    private fun formatTimeMs(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L)) / 1000L
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }

    private fun showGestureHud(text: String) {
        binding.tvGestureHud.text = text
        binding.tvGestureHud.visibility = View.VISIBLE
        hudHandler.removeCallbacks(hideHudRunnable)
        hudHandler.postDelayed(hideHudRunnable, 1000L)
    }

    private fun showResizeModeDialog() {
        val dialog = Dialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_dialog_translucent)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        val title = TextView(this).apply {
            text = getString(R.string.resize_button)
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(4), 0, dp(4), dp(8))
        }
        root.addView(title)

        val gridContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        resizeModes.chunked(2).forEach { rowItems ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            rowItems.forEach { label ->
                val index = resizeModes.indexOf(label)
                val selected = index == resizeModeIndex
                val cell = TextView(this).apply {
                    text = if (selected) "$ICON_CHECK  $label" else label
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setTextColor(if (selected) Color.WHITE else 0xFFDDDDDD.toInt())
                    setTypeface(typeface, if (selected) Typeface.BOLD else Typeface.NORMAL)
                    setPadding(dp(10), dp(9), dp(10), dp(9))
                    background = createSelectableRowBg(selected)
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    ).apply {
                        setMargins(dp(3), dp(3), dp(3), dp(3))
                    }
                    setOnClickListener {
                        resizeModeIndex = index
                        applyResizeMode(index)
                        dialog.dismiss()
                    }
                }
                row.addView(cell)
            }
            if (rowItems.size == 1) {
                row.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                })
            }
            gridContainer.addView(row)
        }
        root.addView(gridContainer)

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.25f)
            val baseW = binding.playerView.width.takeIf { it > 0 }
                ?: resources.displayMetrics.widthPixels
            val dialogW = minOf(dp(300), (baseW * 0.72f).toInt()).coerceAtLeast(dp(220))
            setLayout(dialogW, WindowManager.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
    }

    private fun applyResizeMode(index: Int) {
        val label = resizeModes[index]
        val surface = binding.playerView.videoSurfaceView ?: return

        when (label) {
            "Fit" -> {
                binding.playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                surface.scaleX = 1f
                surface.scaleY = 1f
            }

            "Zoom" -> {
                binding.playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                surface.scaleX = 1f
                surface.scaleY = 1f
            }

            "Fill" -> {
                binding.playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
                surface.scaleX = 1f
                surface.scaleY = 1f
            }

            "4x3", "16x9", "1x1" -> {
                binding.playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                val targetRatio = when (label) {
                    "4x3" -> 4f / 3f
                    "16x9" -> 16f / 9f
                    else -> 1f
                }
                val sourceRatio = currentVideoAspectRatio.takeIf { it > 0f } ?: (16f / 9f)

                if (targetRatio < sourceRatio) {
                    surface.scaleX = (targetRatio / sourceRatio).coerceIn(0.25f, 1.0f)
                    surface.scaleY = 1f
                } else {
                    surface.scaleX = 1f
                    surface.scaleY = (sourceRatio / targetRatio).coerceIn(0.25f, 1.0f)
                }
            }
        }

        showGestureHud(label)
    }

    private fun buildTrackRow(label: String, selected: Boolean, onClick: () -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = createSelectableRowBg(selected)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, dp(2), 0, dp(2))
            }
        }
        val indicator = TextView(this).apply {
            text = if (selected) ICON_CHECK else ""
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(18), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val title = TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(if (selected) Color.WHITE else 0xFFDDDDDD.toInt())
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(indicator)
        row.addView(title)
        return row
    }

    private fun showMediaTrackDialog() {
        player ?: return

        data class TrackEntry(
            val groupIdx: Int,
            val trackIdx: Int,
            val label: String,
            val width: Int = 0,
            val height: Int = 0,
            val area: Int = 0
        )

        fun collectTrackLabels(): Pair<List<TrackEntry>, List<TrackEntry>> {
            val currentPlayer = player ?: return emptyList<TrackEntry>() to emptyList()
            val v = mutableListOf<TrackEntry>()
            val a = mutableListOf<TrackEntry>()
            currentPlayer.currentTracks.groups.forEachIndexed { gIdx, group ->
                if (group.type == C.TRACK_TYPE_VIDEO || group.type == C.TRACK_TYPE_AUDIO) {
                    for (tIdx in 0 until group.length) {
                        val fmt = group.getTrackFormat(tIdx)
                        val res = if (fmt.width > 0 && fmt.height > 0) "${fmt.width}x${fmt.height}" else ""
                        val channels = if (group.type == C.TRACK_TYPE_AUDIO && fmt.channelCount > 0) {
                            when (fmt.channelCount) {
                                1 -> "mono"
                                2 -> "stereo"
                                6 -> "5.1"
                                8 -> "7.1"
                                else -> "${fmt.channelCount}ch"
                            }
                        } else ""
                        val lang = fmt.language?.takeIf { it.isNotBlank() && it != "und" }
                        val label = fmt.label?.takeIf { it.isNotBlank() }
                        val parts = listOfNotNull(
                            res.takeIf { it.isNotEmpty() },
                            channels.takeIf { it.isNotEmpty() },
                            lang?.let { "[$it]" },
                            label
                        )
                        val desc = parts.joinToString(" ").ifEmpty { "Track ${tIdx + 1}" }
                        val entry = TrackEntry(
                            groupIdx = gIdx,
                            trackIdx = tIdx,
                            label = desc,
                            width = fmt.width,
                            height = fmt.height,
                            area = if (fmt.width > 0 && fmt.height > 0) fmt.width * fmt.height else 0
                        )
                        if (group.type == C.TRACK_TYPE_VIDEO) v.add(entry) else a.add(entry)
                    }
                }
            }
            v.sortWith(
                compareByDescending<TrackEntry> { it.area }
                    .thenByDescending { it.width }
                    .thenByDescending { it.height }
            )
            return v to a
        }

        val (videoTracks, audioTracks) = collectTrackLabels()
        if (videoTracks.isEmpty() && audioTracks.isEmpty()) {
            Toast.makeText(this, "No audio/video tracks available", Toast.LENGTH_SHORT).show()
            return
        }

        val dialog = Dialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_dialog_translucent)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), dp(8))
        }
        val title = TextView(this).apply {
            text = getString(R.string.trek_button)
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnClose = TextView(this).apply {
            text = ICON_CLOSE
            textSize = 15f
            setTextColor(0xFFCCCCCC.toInt())
            setPadding(dp(10), dp(4), dp(4), dp(4))
            isClickable = true
            setOnClickListener { dialog.dismiss() }
        }
        titleRow.addView(title)
        titleRow.addView(btnClose)
        root.addView(titleRow)

        val videoListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val audioListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun buildColumn(header: String, container: LinearLayout, isVideo: Boolean) {
            container.removeAllViews()
            val currentPlayer = player ?: return
            val params = currentPlayer.trackSelectionParameters
            val trackType = if (isVideo) C.TRACK_TYPE_VIDEO else C.TRACK_TYPE_AUDIO
            val tracks = if (isVideo) videoTracks else audioTracks
            val hasOverride = currentPlayer.currentTracks.groups.any {
                it.type == trackType && params.overrides.containsKey(it.mediaTrackGroup)
            }

            val headerView = TextView(this).apply {
                text = header
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(0xFFA8A8A8.toInt())
                setPadding(dp(6), dp(2), dp(6), dp(4))
            }
            container.addView(headerView)

            if (tracks.isEmpty()) {
                val empty = TextView(this).apply {
                    text = ICON_EM_DASH
                    textSize = 13f
                    setTextColor(0xFF777777.toInt())
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                }
                container.addView(empty)
                return
            }

            if (tracks.size > 1) {
                val autoSelected = !hasOverride
                container.addView(buildTrackRow("Auto (adaptive)", autoSelected) {
                    val p = player ?: return@buildTrackRow
                    p.trackSelectionParameters = p.trackSelectionParameters
                        .buildUpon()
                        .clearOverridesOfType(trackType)
                        .build()
                    showGestureHud(if (isVideo) "Video: Auto" else "Audio: Auto")
                    buildColumn(header, container, isVideo)
                })
            }

            tracks.forEach { track ->
                val group = currentPlayer.currentTracks.groups.getOrNull(track.groupIdx)
                val override = group?.let { params.overrides[it.mediaTrackGroup] }
                val selected = if (tracks.size == 1) {
                    true
                } else {
                    hasOverride && override?.trackIndices?.contains(track.trackIdx) == true
                }
                container.addView(buildTrackRow(track.label, selected) {
                    val p = player ?: return@buildTrackRow
                    val grp = p.currentTracks.groups.getOrNull(track.groupIdx) ?: return@buildTrackRow
                    val overrideObj = TrackSelectionOverride(grp.mediaTrackGroup, listOf(track.trackIdx))
                    p.trackSelectionParameters = p.trackSelectionParameters
                        .buildUpon()
                        .setOverrideForType(overrideObj)
                        .build()
                    if (isVideo) {
                        val fmt = grp.getTrackFormat(track.trackIdx)
                        if (fmt.width > 0 && fmt.height > 0) {
                            currentVideoWidth = fmt.width
                            currentVideoHeight = fmt.height
                            updateHeaderLabels()
                        }
                    }
                    showGestureHud((if (isVideo) "Video: " else "Audio: ") + track.label)
                    buildColumn(header, container, isVideo)
                })
            }
        }

        buildColumn("VIDEO", videoListContainer, true)
        buildColumn("AUDIO", audioListContainer, false)

        val baseH = binding.playerView.height.takeIf { it > 0 }
            ?: resources.displayMetrics.heightPixels
        val columnMaxH = minOf(dp(210), (baseH * 0.55f).toInt()).coerceAtLeast(dp(90))

        val videoScroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val spec = MeasureSpec.makeMeasureSpec(columnMaxH, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, spec)
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            addView(videoListContainer)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val audioScroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val spec = MeasureSpec.makeMeasureSpec(columnMaxH, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, spec)
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            addView(audioListContainer)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val columnsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        columnsRow.addView(videoScroll)
        columnsRow.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(1), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
            }
            setBackgroundColor(0x33FFFFFF)
        })
        columnsRow.addView(audioScroll)
        root.addView(columnsRow)

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.25f)
            val baseW = binding.playerView.width.takeIf { it > 0 }
                ?: resources.displayMetrics.widthPixels
            val dialogW = minOf(dp(420), (baseW * 0.78f).toInt()).coerceAtLeast(dp(260))
            setLayout(dialogW, WindowManager.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
    }

    // ============================================================
    // Compact Subtitle Options Dialog
    // ============================================================
    private fun showSubtitleOptionsDialog() {
        val dialog = Dialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_dialog_translucent)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        val title = TextView(this).apply {
            text = getString(R.string.subtitle_button)
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(4), 0, dp(4), dp(6))
        }
        root.addView(title)

        val hasSub = hasLoadedSubtitle()
        if (hasSub) {
            val syncRow = TextView(this).apply {
                text = "$ICON_SYNC  Sync Subtitle / Delay (${formatOffsetShort(subtitleOffsetMs)})"
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(0xFFFFD54F.toInt())
                setPadding(dp(8), dp(7), dp(8), dp(7))
                background = createSelectableRowBg(true)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, dp(2), 0, dp(4))
                }
                setOnClickListener {
                    dialog.dismiss()
                    openSubtitleSyncPanel()
                }
            }
            root.addView(syncRow)
        }

        val items = listOf(
            "Embedded Subtitles",
            "Local File",
            "Online URL",
            "Turn Off Subtitles"
        )
        val currentChecked = when {
            subtitleDisabledByUser -> 3
            externalSubtitleUri != null -> 2
            else -> 0
        }

        items.forEachIndexed { index, label ->
            val selected = index == currentChecked
            val row = TextView(this).apply {
                text = if (selected) "$ICON_CHECK  $label" else "      $label"
                textSize = 13f
                setTextColor(if (selected) Color.WHITE else 0xFFDDDDDD.toInt())
                setTypeface(typeface, if (selected) Typeface.BOLD else Typeface.NORMAL)
                setPadding(dp(8), dp(7), dp(8), dp(7))
                background = createSelectableRowBg(selected)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, dp(2), 0, dp(2))
                }
                setOnClickListener {
                    dialog.dismiss()
                    when (index) {
                        0 -> showEmbeddedSubtitlePicker()
                        1 -> pickSubtitleFileLauncher.launch(arrayOf("*/*"))
                        2 -> showSubtitleUrlDialog()
                        3 -> {
                            subtitleDisabledByUser = true
                            externalSubtitleUri = null
                            externalSubtitleCues.clear()
                            lastRenderedExternalCueKey = ""
                            subtitleOffsetMs = 0L
                            closeSubtitleSyncPanel(revertChanges = false)
                            binding.playerView.subtitleView?.setCues(emptyList())
                            player?.let { exo ->
                                exo.trackSelectionParameters = exo.trackSelectionParameters
                                    .buildUpon()
                                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                    .build()
                            }
                            showGestureHud("Sub OFF")
                        }
                    }
                }
            }
            root.addView(row)
        }

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.25f)
            val baseW = binding.playerView.width.takeIf { it > 0 }
                ?: resources.displayMetrics.widthPixels
            val dialogW = minOf(dp(300), (baseW * 0.72f).toInt()).coerceAtLeast(dp(220))
            setLayout(dialogW, WindowManager.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
    }

    private fun showEmbeddedSubtitlePicker() {
        val exoPlayer = player ?: return
        val groups = exoPlayer.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        val choices = mutableListOf<Pair<String, Pair<Int, Int>?>>()
        choices.add("Off" to null)
        var checkedIdx = if (exoPlayer.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) 0 else -1

        groups.forEachIndexed { gIdx, group ->
            for (tIdx in 0 until group.length) {
                val fmt = group.getTrackFormat(tIdx)
                val lang = fmt.language ?: "und"
                val name = fmt.label ?: "Sub ${tIdx + 1}"
                if (group.isTrackSelected(tIdx) && checkedIdx == -1) {
                    checkedIdx = choices.size
                }
                choices.add("$name [$lang]" to (gIdx to tIdx))
            }
        }

        val dialog = Dialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_dialog_translucent)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), dp(6))
        }
        val title = TextView(this).apply {
            text = getString(R.string.subtitle_button)
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnClose = TextView(this).apply {
            text = ICON_CLOSE
            textSize = 14f
            setTextColor(0xFFCCCCCC.toInt())
            setPadding(dp(8), dp(2), dp(2), dp(2))
            isClickable = true
            setOnClickListener { dialog.dismiss() }
        }
        titleRow.addView(title)
        titleRow.addView(btnClose)
        root.addView(titleRow)

        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        choices.forEachIndexed { index, (label, _) ->
            val selected = index == checkedIdx
            val row = TextView(this).apply {
                text = if (selected) "$ICON_CHECK  $label" else "      $label"
                textSize = 13f
                setTextColor(if (selected) Color.WHITE else 0xFFDDDDDD.toInt())
                setTypeface(typeface, if (selected) Typeface.BOLD else Typeface.NORMAL)
                setPadding(dp(8), dp(7), dp(8), dp(7))
                background = createSelectableRowBg(selected)
                isClickable = true
                isFocusable = true
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, dp(2), 0, dp(2))
                }
                setOnClickListener {
                    val target = choices[index].second
                    externalSubtitleUri = null
                    externalSubtitleCues.clear()
                    lastRenderedExternalCueKey = ""
                    binding.playerView.subtitleView?.setCues(emptyList())

                    val builder = exoPlayer.trackSelectionParameters.buildUpon()
                    if (target == null) {
                        subtitleDisabledByUser = true
                        builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    } else {
                        subtitleDisabledByUser = false
                        builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        val group = groups[target.first]
                        builder.setOverrideForType(
                            TrackSelectionOverride(group.mediaTrackGroup, listOf(target.second))
                        )
                        showGestureHud("Embedded Sub ON $ICON_BULLET Buka Subtitle > Sync")
                    }
                    exoPlayer.trackSelectionParameters = builder.build()
                    dialog.dismiss()
                }
            }
            listContainer.addView(row)
        }

        val baseH = binding.playerView.height.takeIf { it > 0 }
            ?: resources.displayMetrics.heightPixels
        val listMaxH = minOf(dp(200), (baseH * 0.5f).toInt()).coerceAtLeast(dp(80))

        val scroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val spec = MeasureSpec.makeMeasureSpec(listMaxH, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, spec)
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            addView(listContainer)
        }
        root.addView(scroll)

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.25f)
            val baseW = binding.playerView.width.takeIf { it > 0 }
                ?: resources.displayMetrics.widthPixels
            val dialogW = minOf(dp(300), (baseW * 0.7f).toInt()).coerceAtLeast(dp(210))
            setLayout(dialogW, WindowManager.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
    }

    private fun showSubtitleUrlDialog() {
        val dialog = Dialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_dialog_translucent)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        val title = TextView(this).apply {
            text = "Subtitle URL"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(4), 0, dp(4), dp(6))
        }
        root.addView(title)

        val input = EditText(this).apply {
            hint = "https://..."
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF888888.toInt())
            textSize = 13f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(6).toFloat()
                setColor(0x33FFFFFF)
                setStroke(dp(1), 0x55FFFFFF)
            }
        }
        root.addView(input, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(8), 0, 0)
        }
        val btnCancel = TextView(this).apply {
            text = "Cancel"
            textSize = 13f
            setTextColor(0xFFCCCCCC.toInt())
            setPadding(dp(10), dp(6), dp(10), dp(6))
            isClickable = true
            setOnClickListener { dialog.dismiss() }
        }
        val btnOk = TextView(this).apply {
            text = "OK"
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            isClickable = true
            setOnClickListener {
                val raw = input.text.toString().trim()
                if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) {
                    dialog.dismiss()
                    applyExternalSubtitle(Uri.parse(raw))
                } else {
                    Toast.makeText(this@MainActivity, "Invalid URL", Toast.LENGTH_SHORT).show()
                }
            }
        }
        btnRow.addView(btnCancel)
        btnRow.addView(btnOk)
        root.addView(btnRow)

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.25f)
            val baseW = binding.playerView.width.takeIf { it > 0 }
                ?: resources.displayMetrics.widthPixels
            val dialogW = minOf(dp(310), (baseW * 0.72f).toInt()).coerceAtLeast(dp(220))
            setLayout(dialogW, WindowManager.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
    }

    private fun applyExternalSubtitle(uri: Uri) {
        subtitleDisabledByUser = false
        externalSubtitleUri = uri
        externalSubtitleCues.clear()
        lastRenderedExternalCueKey = ""
        subtitleOffsetMs = 0L

        player?.let { exo ->
            exo.trackSelectionParameters = exo.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
        }
        binding.playerView.subtitleView?.setCues(emptyList())
        showGestureHud("Memuat subtitel...")
        loadExternalSubtitleCues(uri, openAfterLoad = false)
    }

    private fun toggleFullscreen() {
        isFullscreen = !isFullscreen
        val controller = WindowCompat.getInsetsController(window, binding.root)
        if (isFullscreen) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    private fun enterPipMode() {
        closePlaylistDrawer()
        closeSubtitleSyncPanel(revertChanges = false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .build()
            enterPictureInPictureMode(params)
        } else {
            Toast.makeText(this, "PiP requires Android 8.0+", Toast.LENGTH_SHORT).show()
        }
    }

    private fun buildBufferLoadControl(): DefaultLoadControl {
        return DefaultLoadControl.Builder()
            .setBackBuffer(300_000, true)
            .setBufferDurationsMs(
                30_000,
                300_000,
                1_200,
                2_500
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
    }

    private fun ensurePlayerInitialized() {
        if (player == null) {
            val exoPlayer = ExoPlayer.Builder(this)
                .setLoadControl(buildBufferLoadControl())
                .setSeekBackIncrementMs(5000L)
                .setSeekForwardIncrementMs(5000L)
                .build()

            exoPlayer.setSeekParameters(SeekParameters.EXACT)

            exoPlayer.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    updatePlayPauseIcon(isPlaying)
                    scheduleSubtitleRenderLoop()
                }

                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int
                ) {
                    if (externalSubtitleUri != null && !subtitleDisabledByUser) {
                        renderExternalSubtitlesAtCurrentPosition(force = true)
                    }
                    if (isSubtitleSyncPanelOpen) {
                        updateSyncPanelRuntimeState()
                    }
                }

                override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                    currentProgramTitle = mediaMetadata.title?.toString()
                        ?: mediaMetadata.displayTitle?.toString()
                    updateHeaderLabels()
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    val isBuffering = playbackState == Player.STATE_BUFFERING
                    if (!isFastForwarding2x && !isScrubbingByLongPress) {
                        binding.loadingSpinner.visibility = if (isBuffering) View.VISIBLE else View.GONE
                        setCenterControlsVisible(!isBuffering)
                    }
                    if (playbackState == Player.STATE_READY &&
                        externalSubtitleUri != null && !subtitleDisabledByUser
                    ) {
                        renderExternalSubtitlesAtCurrentPosition(force = true)
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    Log.e(TAG, "Playback error: ${error.errorCodeName}", error)
                    binding.loadingSpinner.visibility = View.GONE
                    setCenterControlsVisible(true)
                    Toast.makeText(
                        this@MainActivity,
                        "Playback error: ${error.errorCodeName}",
                        Toast.LENGTH_SHORT
                    ).show()
                }

                override fun onCues(cueGroup: CueGroup) {
                    if (externalSubtitleUri != null && !subtitleDisabledByUser) {
                        renderExternalSubtitlesAtCurrentPosition(force = true)
                        return
                    }
                    val posMs = (cueGroup.presentationTimeUs / 1000L).coerceAtLeast(0L)
                    val rawStartMs = (posMs - subtitleOffsetMs).coerceAtLeast(0L)
                    var added = false
                    for (cue in cueGroup.cues) {
                        val text = cue.text?.toString()?.trim().orEmpty()
                        if (text.isNotEmpty()) {
                            val exists = embeddedSubtitleCues.any {
                                abs(it.startMs - rawStartMs) < 150L && it.text == text
                            }
                            if (!exists) {
                                embeddedSubtitleCues.add(
                                    SubtitleCueItem(
                                        startMs = rawStartMs,
                                        endMs = rawStartMs + 3000L,
                                        text = text
                                    )
                                )
                                added = true
                            }
                        }
                    }
                    if (added) {
                        embeddedSubtitleCues.sortBy { it.startMs }
                        if (isSubtitleSyncPanelOpen && (externalSubtitleUri == null || subtitleDisabledByUser)) {
                            runOnUiThread {
                                activeSubtitleCues = embeddedSubtitleCues.toList()
                                rebuildSubtitleCueList(activeSubtitleCues)
                            }
                        }
                    }
                }

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        currentVideoWidth = videoSize.width
                        currentVideoHeight = videoSize.height
                        currentVideoAspectRatio =
                            (videoSize.width.toFloat() * videoSize.pixelWidthHeightRatio) / videoSize.height.toFloat()
                        updateHeaderLabels()
                        val currentLabel = resizeModes.getOrNull(resizeModeIndex)
                        if (currentLabel == "4x3" || currentLabel == "16x9" || currentLabel == "1x1") {
                            applyResizeMode(resizeModeIndex)
                        }
                    }
                }
            })

            binding.playerView.player = exoPlayer
            player = exoPlayer
        }
    }

    private fun updatePlaylistActionVisibility(size: Int) {
        val hasPlaylist = size > 1
        binding.playerView.findViewById<View>(R.id.actionPlaylist)?.visibility =
            if (hasPlaylist) View.VISIBLE else View.GONE

        if (!hasPlaylist) {
            closePlaylistDrawer()
            binding.btnDrawerHandle.visibility = View.GONE
        } else {
            binding.btnDrawerHandle.visibility =
                if (!isPlaylistDrawerOpen && !isScreenLocked && !isSubtitleSyncPanelOpen) View.VISIBLE else View.GONE
        }
    }

    // ============================================================
    // Deteksi HLS (.m3u8) vs M3U Playlist
    // ============================================================
    private fun isExplicitM3uPlaylistUri(uri: Uri): Boolean {
        val cleanUrl = uri.toString().substringBefore('?').substringBefore('#').lowercase(Locale.US)
        if (cleanUrl.endsWith(".m3u")) return true

        val pathLower = uri.path?.lowercase(Locale.US).orEmpty()
        if (pathLower.endsWith(".m3u")) return true

        val displayName = if (uri.scheme.equals("content", ignoreCase = true)) {
            queryContentDisplayName(uri)?.lowercase(Locale.US).orEmpty()
        } else {
            uri.lastPathSegment?.lowercase(Locale.US).orEmpty()
        }
        return displayName.endsWith(".m3u")
    }

    private fun isHlsM3u8Uri(uri: Uri): Boolean {
        if (isExplicitM3uPlaylistUri(uri)) return false

        val cleanUrl = uri.toString().substringBefore('?').substringBefore('#').lowercase(Locale.US)
        if (cleanUrl.endsWith(".m3u8")) return true

        val pathLower = uri.path?.lowercase(Locale.US).orEmpty()
        if (pathLower.endsWith(".m3u8")) return true

        val segmentLower = uri.lastPathSegment?.lowercase(Locale.US).orEmpty()
        if (segmentLower.endsWith(".m3u8")) return true

        if (uri.scheme.equals("content", ignoreCase = true)) {
            val displayName = queryContentDisplayName(uri)?.lowercase(Locale.US).orEmpty()
            if (displayName.endsWith(".m3u8")) return true

            val mime = runCatching { contentResolver.getType(uri)?.lowercase(Locale.US) }.getOrNull().orEmpty()
            if (mime == "application/vnd.apple.mpegurl" || mime.contains("m3u8")) return true
        }
        return false
    }

    private fun isM3uPlaylistUri(uri: Uri): Boolean {
        if (isHlsM3u8Uri(uri)) return false
        if (isExplicitM3uPlaylistUri(uri)) return true

        val fullLower = uri.toString().lowercase(Locale.US)
        return Regex("""\.m3u(?:$|[/?#&])""").containsMatchIn(fullLower) ||
            fullLower.contains("playlist")
    }

    private fun isHlsManifestContent(rawText: String): Boolean {
        val head = rawText.removePrefix("\uFEFF").trimStart().take(4000).uppercase(Locale.US)
        if (!head.contains("#EXTM3U")) return false

        val iptvIndicators = listOf(
            "#KODIPROP:",
            "GROUP-TITLE=",
            "TVG-LOGO=",
            "TVG-ID=",
            "#EXTGRP:"
        )
        if (iptvIndicators.any { head.contains(it) }) return false

        val hlsDirectives = listOf(
            "#EXT-X-TARGETDURATION",
            "#EXT-X-STREAM-INF",
            "#EXT-X-I-FRAME-STREAM-INF",
            "#EXT-X-MEDIA-SEQUENCE",
            "#EXT-X-PLAYLIST-TYPE",
            "#EXT-X-ENDLIST",
            "#EXT-X-MAP"
        )
        return hlsDirectives.any { head.contains(it) }
    }

    private fun queryContentDisplayName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun resolveTitleFromUri(uri: Uri, fallback: String): String {
        val fromDisplay = if (uri.scheme.equals("content", ignoreCase = true)) {
            queryContentDisplayName(uri)?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        val fromSegment = uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.substringBefore('?')
            ?.takeIf { it.isNotBlank() }
        return fromDisplay ?: fromSegment ?: fallback
    }

    private fun playAsSingleStream(uri: Uri, defaultTitle: String = "HLS Stream") {
        playlistLoadGeneration++
        clearPlaylistMetadataCache()
        val title = resolveTitleFromUri(uri, defaultTitle)
        val singleChannel = M3uChannel(title = title, streamUrl = uri.toString())
        loadedChannels = listOf(singleChannel)
        updatePlaylistActionVisibility(1)
        playChannel(singleChannel)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val uri = extractUriFromIntent(intent)
        if (uri == null) {
            playlistLoadGeneration++
            clearPlaylistMetadataCache()
            loadedChannels = listOf(defaultChannel)
            updatePlaylistActionVisibility(1)
            playChannel(defaultChannel)
            return
        }

        if (isHlsM3u8Uri(uri)) {
            playAsSingleStream(uri)
            return
        }

        val unwrappedStream = extractStreamParamIfPresent(uri)
        if (unwrappedStream != null) {
            playAsSingleStream(Uri.parse(unwrappedStream), defaultTitle = "Stream Intent")
            return
        }

        if (isM3uPlaylistUri(uri)) {
            loadM3uFromUri(uri)
        } else {
            loadM3uOrDirectStream(uri)
        }
    }

    private fun extractStreamParamIfPresent(uri: Uri): String? {
        val streamVal = uri.getQueryParameter("stream")?.trim()
        if (!streamVal.isNullOrEmpty() &&
            (streamVal.startsWith("http://", true) || streamVal.startsWith("https://", true))
        ) {
            val innerUri = Uri.parse(streamVal)
            if (!isM3uPlaylistUri(innerUri)) {
                return streamVal
            }
        }
        return null
    }

    private fun extractUriFromIntent(intent: Intent?): Uri? {
        if (intent == null) return null
        intent.data?.let { return it }

        if (intent.action == Intent.ACTION_SEND) {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
            if (!sharedText.isNullOrEmpty() &&
                (sharedText.startsWith("http://", true) || sharedText.startsWith("https://", true))
            ) {
                return Uri.parse(sharedText)
            }
        }
        return null
    }

    private fun loadM3uOrDirectStream(uri: Uri) {
        if (isHlsM3u8Uri(uri)) {
            playAsSingleStream(uri)
            return
        }

        val generation = ++playlistLoadGeneration
        binding.loadingSpinner.visibility = View.VISIBLE
        setCenterControlsVisible(false)
        thread(name = "StreamLoader-$generation") {
            try {
                val rawText = readTextFromUri(uri)
                if (!isExplicitM3uPlaylistUri(uri) && isHlsManifestContent(rawText)) {
                    if (isFinishing || isDestroyed || generation != playlistLoadGeneration) return@thread
                    runOnUiThread {
                        if (isFinishing || isDestroyed || generation != playlistLoadGeneration) return@runOnUiThread
                        binding.loadingSpinner.visibility = View.GONE
                        playAsSingleStream(uri)
                    }
                    return@thread
                }

                val channels = M3uParser.parse(rawText)
                extractChannelMetadataFromM3u(rawText)
                if (isFinishing || isDestroyed || generation != playlistLoadGeneration) return@thread
                runOnUiThread {
                    if (isFinishing || isDestroyed || generation != playlistLoadGeneration) return@runOnUiThread
                    binding.loadingSpinner.visibility = View.GONE
                    if (channels.isNotEmpty()) {
                        loadedChannels = channels
                        updatePlaylistActionVisibility(channels.size)
                        playChannel(channels.first())
                    } else {
                        playAsSingleStream(uri, defaultTitle = "Stream")
                    }
                }
            } catch (_: Exception) {
                if (isFinishing || isDestroyed || generation != playlistLoadGeneration) return@thread
                runOnUiThread {
                    if (isFinishing || isDestroyed || generation != playlistLoadGeneration) return@runOnUiThread
                    binding.loadingSpinner.visibility = View.GONE
                    playAsSingleStream(uri, defaultTitle = "Stream")
                }
            }
        }
    }

    private fun loadM3uFromUri(uri: Uri) {
        if (isHlsM3u8Uri(uri)) {
            playAsSingleStream(uri)
            return
        }

        val generation = ++playlistLoadGeneration
        binding.loadingSpinner.visibility = View.VISIBLE
        setCenterControlsVisible(false)
        thread(name = "M3uLoader-$generation") {
            try {
                val rawText = readTextFromUri(uri)
                if (!isExplicitM3uPlaylistUri(uri) && isHlsManifestContent(rawText)) {
                    if (isFinishing || isDestroyed || generation != playlistLoadGeneration) return@thread
                    runOnUiThread {
                        if (isFinishing || isDestroyed || generation != playlistLoadGeneration) return@runOnUiThread
                        binding.loadingSpinner.visibility = View.GONE
                        playAsSingleStream(uri)
                    }
                    return@thread
                }

                val channels = M3uParser.parse(rawText)
                extractChannelMetadataFromM3u(rawText)
                if (isFinishing || isDestroyed || generation != playlistLoadGeneration) return@thread
                runOnUiThread {
                    if (isFinishing || isDestroyed || generation != playlistLoadGeneration) return@runOnUiThread
                    binding.loadingSpinner.visibility = View.GONE
                    if (channels.isEmpty()) {
                        Toast.makeText(this, "M3U playlist is empty", Toast.LENGTH_SHORT).show()
                    } else {
                        loadedChannels = channels
                        updatePlaylistActionVisibility(channels.size)
                        playChannel(channels.first())
                    }
                }
            } catch (e: Exception) {
                if (isFinishing || isDestroyed || generation != playlistLoadGeneration) return@thread
                runOnUiThread {
                    if (isFinishing || isDestroyed || generation != playlistLoadGeneration) return@runOnUiThread
                    binding.loadingSpinner.visibility = View.GONE
                    Toast.makeText(this, "Failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun readTextFromUri(uri: Uri): String {
        return when (uri.scheme?.lowercase(Locale.US)) {
            "content", "file" -> {
                contentResolver.openInputStream(uri)?.use { input ->
                    BufferedReader(InputStreamReader(input, Charsets.UTF_8)).readText()
                } ?: error("Failed to read file")
            }

            "http", "https" -> {
                val conn = (URL(uri.toString()).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 15000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                }
                try {
                    conn.inputStream.use { input ->
                        BufferedReader(InputStreamReader(input, Charsets.UTF_8)).readText()
                    }
                } finally {
                    conn.disconnect()
                }
            }

            else -> error("Unsupported scheme")
        }
    }

    private fun showChannelPicker() {
        togglePlaylistDrawer()
    }

    private fun playChannel(
        channel: M3uChannel,
        startPositionMs: Long = 0L,
        autoPlay: Boolean = true,
        resetSpeed: Boolean = true
    ) {
        val isSwitchingChannel = currentChannel != channel
        currentChannel = channel

        ensurePlayerInitialized()
        val exoPlayer = player ?: return

        isFastForwarding2x = false
        isScrubbingByLongPress = false
        lastLiveSeekElapsedMs = 0L
        hudHandler.removeCallbacks(suppressControllerRunnable)

        if (isSwitchingChannel) {
            currentVideoWidth = 0
            currentVideoHeight = 0
            currentProgramTitle = null
            embeddedSubtitleCues.clear()
            selectedSyncCueStartMs = null
            lastHighlightedCueStartMs = null
            lastKnownPlaybackPositionMs = 0L
            exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .build()
        }

        val hasExternalSub = externalSubtitleUri != null && !subtitleDisabledByUser
        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, subtitleDisabledByUser || hasExternalSub)
            .build()

        if (resetSpeed) {
            isSpeedLocked = false
            isSpeedAdjusting = false
            lockedPlaybackSpeed = 1.0f
            setPlaybackSpeedInternal(1.0f)
            speedometerView.visibility = View.GONE
            tvSpeedLockedBadge.visibility = View.GONE
        } else {
            isSpeedAdjusting = false
            setPlaybackSpeedInternal(if (isSpeedLocked) lockedPlaybackSpeed else currentPlaybackSpeed)
        }

        updateHeaderLabels()
        binding.loadingSpinner.visibility = View.VISIBLE
        setCenterControlsVisible(false)

        val httpFactory = DefaultHttpDataSource.Factory().apply {
            setAllowCrossProtocolRedirects(true)
            val nonUaHeaders = channel.headers.filterKeys { !it.equals("User-Agent", ignoreCase = true) }
            if (nonUaHeaders.isNotEmpty()) {
                setDefaultRequestProperties(nonUaHeaders)
            }
            channel.headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.let {
                setUserAgent(it.value)
            }
        }
        val unifiedDataSourceFactory = DefaultDataSource.Factory(this, httpFactory)

        val streamUri = Uri.parse(channel.streamUrl)
        val mimeType = when {
            isHlsM3u8Uri(streamUri) || channel.streamUrl.contains(".m3u8", ignoreCase = true) -> MimeTypes.APPLICATION_M3U8
            channel.streamUrl.contains(".mpd", ignoreCase = true) -> MimeTypes.APPLICATION_MPD
            else -> null
        }

        val drmConfig = when (channel.drmScheme) {
            "clearkey" -> {
                if (channel.clearKeyJson != null) {
                    MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID).build()
                } else if (channel.licenseUri != null) {
                    MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID)
                        .setLicenseUri(channel.licenseUri)
                        .setLicenseRequestHeaders(channel.headers)
                        .build()
                } else {
                    null
                }
            }

            "widevine" -> {
                if (channel.licenseUri != null) {
                    MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID)
                        .setLicenseUri(channel.licenseUri)
                        .setLicenseRequestHeaders(channel.headers)
                        .build()
                } else {
                    null
                }
            }

            else -> null
        }

        val mediaItemBuilder = MediaItem.Builder().setUri(streamUri)
        if (mimeType != null) {
            mediaItemBuilder.setMimeType(mimeType)
        }
        if (drmConfig != null) {
            mediaItemBuilder.setDrmConfiguration(drmConfig)
        }

        val mediaSourceFactory = DefaultMediaSourceFactory(this)
            .setDataSourceFactory(unifiedDataSourceFactory)

        if (channel.drmScheme == "clearkey" && channel.clearKeyJson != null) {
            val clearKeyBytes = channel.clearKeyJson.toByteArray(Charsets.UTF_8)
            mediaSourceFactory.setDrmSessionManagerProvider {
                DefaultDrmSessionManager.Builder()
                    .setUuidAndExoMediaDrmProvider(
                        C.CLEARKEY_UUID,
                        FrameworkMediaDrm.DEFAULT_PROVIDER
                    )
                    .build(LocalMediaDrmCallback(clearKeyBytes))
            }
        }

        val baseSource = mediaSourceFactory.createMediaSource(mediaItemBuilder.build())
        val sourceToPlay = if (!hasExternalSub && subtitleOffsetMs != 0L) {
            SubtitleOffsetMediaSource(baseSource, subtitleOffsetMs)
        } else {
            baseSource
        }

        if (startPositionMs > 0L) {
            exoPlayer.setMediaSource(sourceToPlay, startPositionMs)
        } else {
            exoPlayer.setMediaSource(sourceToPlay)
        }
        exoPlayer.prepare()
        exoPlayer.playWhenReady = autoPlay

        if (hasExternalSub && externalSubtitleCues.isEmpty()) {
            loadExternalSubtitleCues(externalSubtitleUri!!, openAfterLoad = false)
        } else if (hasExternalSub) {
            renderExternalSubtitlesAtCurrentPosition(force = true)
            scheduleSubtitleRenderLoop()
        }
    }

    private fun releasePlayer() {
        binding.playerView.player = null
        player?.release()
        player = null
    }
}

// ============================================================
// MediaSource Wrapper: offset subtitle embedded via SampleStream
// ============================================================
private class SubtitleOffsetMediaSource(
    wrapped: MediaSource,
    private val offsetMs: Long
) : WrappingMediaSource(wrapped) {

    override fun createPeriod(
        id: MediaSource.MediaPeriodId,
        allocator: Allocator,
        startPositionUs: Long
    ): MediaPeriod {
        return SubtitleOffsetMediaPeriod(
            super.createPeriod(id, allocator, startPositionUs),
            offsetMs
        )
    }

    override fun releasePeriod(mediaPeriod: MediaPeriod) {
        if (mediaPeriod is SubtitleOffsetMediaPeriod) {
            super.releasePeriod(mediaPeriod.delegate)
        } else {
            super.releasePeriod(mediaPeriod)
        }
    }
}

private class SubtitleOffsetMediaPeriod(
    val delegate: MediaPeriod,
    private val offsetMs: Long
) : MediaPeriod {

    private fun isTextSelection(selection: ExoTrackSelection?): Boolean {
        if (selection == null || selection.length() <= 0) return false
        val fmt = selection.getFormat(0)
        val mime = fmt.sampleMimeType ?: return false
        return MimeTypes.getTrackType(mime) == C.TRACK_TYPE_TEXT
    }

    override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
        val wrappedCallback = object : MediaPeriod.Callback {
            override fun onPrepared(mediaPeriod: MediaPeriod) {
                callback.onPrepared(this@SubtitleOffsetMediaPeriod)
            }

            override fun onContinueLoadingRequested(mediaPeriod: MediaPeriod) {
                callback.onContinueLoadingRequested(this@SubtitleOffsetMediaPeriod)
            }
        }
        delegate.prepare(wrappedCallback, positionUs)
    }

    override fun maybeThrowPrepareError() = delegate.maybeThrowPrepareError()

    override fun getTrackGroups() = delegate.trackGroups

    override fun selectTracks(
        selections: Array<ExoTrackSelection?>,
        mayRetainStreamFlags: BooleanArray,
        streams: Array<SampleStream?>,
        streamResetFlags: BooleanArray,
        positionUs: Long
    ): Long {
        for (i in streams.indices) {
            val s = streams[i]
            if (s is SubtitleOffsetSampleStream) {
                streams[i] = s.delegate
            }
        }
        val result = delegate.selectTracks(
            selections, mayRetainStreamFlags, streams, streamResetFlags, positionUs
        )
        if (offsetMs != 0L) {
            for (i in streams.indices) {
                val s = streams[i]
                if (s != null && isTextSelection(selections[i])) {
                    streams[i] = SubtitleOffsetSampleStream(s, offsetMs)
                }
            }
        }
        return result
    }

    override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) =
        delegate.discardBuffer(positionUs, toKeyframe)

    override fun readDiscontinuity(): Long = delegate.readDiscontinuity()

    override fun seekToUs(positionUs: Long): Long = delegate.seekToUs(positionUs)

    override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters): Long =
        delegate.getAdjustedSeekPositionUs(positionUs, seekParameters)

    override fun getBufferedPositionUs(): Long = delegate.bufferedPositionUs

    override fun getNextLoadPositionUs(): Long = delegate.nextLoadPositionUs

    override fun continueLoading(loadingInfo: LoadingInfo): Boolean =
        delegate.continueLoading(loadingInfo)

    override fun isLoading(): Boolean = delegate.isLoading

    override fun reevaluateBuffer(positionUs: Long) = delegate.reevaluateBuffer(positionUs)
}

private class SubtitleOffsetSampleStream(
    val delegate: SampleStream,
    private val offsetMs: Long
) : SampleStream {

    override fun isReady(): Boolean = delegate.isReady

    override fun maybeThrowError() = delegate.maybeThrowError()

    override fun readData(
        formatHolder: FormatHolder,
        sampleHolder: DecoderInputBuffer,
        readFlags: Int
    ): Int {
        val result = delegate.readData(formatHolder, sampleHolder, readFlags)
        if (offsetMs != 0L) {
            if (result == C.RESULT_FORMAT_READ) {
                val fmt = formatHolder.format
                if (fmt != null && fmt.subsampleOffsetUs != androidx.media3.common.Format.OFFSET_SAMPLE_RELATIVE) {
                    val targetOffsetUs = -offsetMs * 1000L
                    if (fmt.subsampleOffsetUs != targetOffsetUs) {
                        formatHolder.format = fmt.buildUpon()
                            .setSubsampleOffsetUs(targetOffsetUs)
                            .build()
                    }
                }
            } else if (result == C.RESULT_BUFFER_READ && !sampleHolder.isEndOfStream) {
                sampleHolder.timeUs = (sampleHolder.timeUs + offsetMs * 1000L).coerceAtLeast(0L)
            }
        }
        return result
    }

    override fun skipData(positionUs: Long): Int = delegate.skipData(positionUs)
}

// ============================================================
// Custom View: Speedometer Lurus
// ============================================================
class StraightSpeedometerView(context: Context) : View(context) {

    companion object {
        const val MIN_SPEED = 0.25f
        const val MAX_SPEED = 3.00f
        private const val ICON_BULLET = "\u2022"
        private const val ICON_ARROW_RIGHT = "\u2192"
        private const val ICON_ARROW_LEFT = "\u2190"
        private const val ICON_ARROW_UP = "\u2191"
        private const val ICON_ARROW_DOWN = "\u2193"
    }

    private var displayedSpeed = 1.0f
    private var targetSpeed = 1.0f
    private var isLocked = false
    private var isAdjusting = false
    private var animator: ValueAnimator? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xDD121212.toInt()
        style = Paint.Style.FILL
    }
    private val bgStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x44FFFFFF
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val trackBasePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33FFFFFF
        style = Paint.Style.STROKE
        strokeWidth = dp(5f)
        strokeCap = Paint.Cap.ROUND
    }
    private val trackActivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(5f)
        strokeCap = Paint.Cap.ROUND
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x88FFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
    }
    private val tickMajorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
    }
    private val needlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val needleLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = dp(2.2f)
        strokeCap = Paint.Cap.ROUND
    }
    private val textPrimaryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(22f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val textLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF9E9E9E.toInt()
        textSize = dp(10f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val textTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAAFFFFFF.toInt()
        textSize = dp(9f)
        textAlign = Paint.Align.CENTER
    }
    private val textHintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFCCCCCC.toInt()
        textSize = dp(9.5f)
        textAlign = Paint.Align.CENTER
    }
    private val bgRect = RectF()
    private val needlePath = Path()

    fun setSpeed(speed: Float, locked: Boolean, adjusting: Boolean, animate: Boolean) {
        targetSpeed = speed.coerceIn(MIN_SPEED, MAX_SPEED)
        isLocked = locked
        isAdjusting = adjusting
        animator?.cancel()
        if (animate) {
            animator = ValueAnimator.ofFloat(displayedSpeed, targetSpeed).apply {
                duration = 110L
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    displayedSpeed = anim.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            displayedSpeed = targetSpeed
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        bgRect.set(dp(1f), dp(1f), w - dp(1f), h - dp(1f))
        canvas.drawRoundRect(bgRect, dp(14f), dp(14f), bgPaint)
        canvas.drawRoundRect(bgRect, dp(14f), dp(14f), bgStrokePaint)

        canvas.drawText("SPEED", dp(16f), dp(22f), textLabelPaint)
        val speedStr = String.format(Locale.US, "%.2fx", displayedSpeed)
        textPrimaryPaint.textAlign = Paint.Align.RIGHT
        textPrimaryPaint.color = when {
            isLocked -> 0xFFFFD54F.toInt()
            displayedSpeed < 0.99f -> 0xFF64B5F6.toInt()
            displayedSpeed > 1.01f -> 0xFFFFD54F.toInt()
            else -> Color.WHITE
        }
        canvas.drawText(speedStr, w - dp(16f), dp(25f), textPrimaryPaint)

        val trackLeft = dp(18f)
        val trackRight = w - dp(18f)
        val trackY = h * 0.58f
        val trackWidth = trackRight - trackLeft

        canvas.drawLine(trackLeft, trackY, trackRight, trackY, trackBasePaint)

        val fraction = ((displayedSpeed - MIN_SPEED) / (MAX_SPEED - MIN_SPEED)).coerceIn(0f, 1f)
        val activeX = trackLeft + fraction * trackWidth

        trackActivePaint.color = when {
            isLocked -> 0xFFFFB74D.toInt()
            displayedSpeed < 0.99f -> 0xFF42A5F5.toInt()
            displayedSpeed > 1.01f -> 0xFFFFCA28.toInt()
            else -> Color.WHITE
        }
        if (activeX > trackLeft) {
            canvas.drawLine(trackLeft, trackY, activeX, trackY, trackActivePaint)
        }

        val tickSteps = ((MAX_SPEED - MIN_SPEED) / 0.25f).roundToInt()
        for (i in 0..tickSteps) {
            val value = MIN_SPEED + i * 0.25f
            val f = ((value - MIN_SPEED) / (MAX_SPEED - MIN_SPEED)).coerceIn(0f, 1f)
            val x = trackLeft + f * trackWidth
            val isMajor = (i % 2 == 0)
            val tickLen = if (isMajor) dp(7f) else dp(4f)
            val paint = if (isMajor) tickMajorPaint else tickPaint
            canvas.drawLine(x, trackY - tickLen, x, trackY + tickLen, paint)

            if (value == 1.0f || value == 2.0f || value == 3.0f || i == 0) {
                val label = when (value) {
                    0.25f -> "0.25"
                    1.0f -> "1x"
                    2.0f -> "2x"
                    3.0f -> "3x"
                    else -> String.format(Locale.US, "%.2fx", value)
                }
                canvas.drawText(label, x, trackY + dp(19f), textTickPaint)
            }
        }

        needleLinePaint.color = trackActivePaint.color
        needlePaint.color = trackActivePaint.color
        canvas.drawLine(activeX, trackY - dp(13f), activeX, trackY + dp(13f), needleLinePaint)
        canvas.drawCircle(activeX, trackY, dp(5.5f), needlePaint)
        needlePath.reset()
        needlePath.moveTo(activeX, trackY - dp(8f))
        needlePath.lineTo(activeX - dp(6f), trackY - dp(17f))
        needlePath.lineTo(activeX + dp(6f), trackY - dp(17f))
        needlePath.close()
        canvas.drawPath(needlePath, needlePaint)

        textHintPaint.color = if (isLocked) 0xFFFFD54F.toInt() else 0xFFCCCCCC.toInt()
        val hintText = when {
            isLocked -> "LOCKED $ICON_BULLET Swipe $ICON_ARROW_RIGHT to unlock"
            isAdjusting -> "Swipe $ICON_ARROW_UP/$ICON_ARROW_DOWN adjust $ICON_BULLET Swipe $ICON_ARROW_LEFT lock"
            else -> "Hold + Swipe $ICON_ARROW_UP/$ICON_ARROW_DOWN speed"
        }
        canvas.drawText(hintText, w / 2f, h - dp(9f), textHintPaint)
    }
}