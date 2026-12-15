package com.example.drmstreamer

import android.app.Dialog
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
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
import android.text.InputType
import android.text.TextUtils
import android.util.Rational
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.TimeBar
import com.example.drmstreamer.databinding.ActivityMainBinding
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var player: ExoPlayer? = null

    private var loadedChannels: List<M3uChannel> = emptyList()
    private var currentChannel: M3uChannel? = null
    private var externalSubtitleUri: Uri? = null
    private var externalSubtitleMime: String = MimeTypes.APPLICATION_SUBRIP
    private var subtitleDisabledByUser = false

    private var isPlaylistDrawerOpen = false
    private var isScreenLocked = false
    private var isFullscreen = false
    private var isFastForwarding2x = false
    private var isScrubbingByLongPress = false
    private var scrubStartX = 0f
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

    private val hudHandler = Handler(Looper.getMainLooper())
    private val hideHudRunnable = Runnable { binding.tvGestureHud.visibility = View.GONE }
    private val suppressControllerRunnable = Runnable {
        if (isFastForwarding2x || isScrubbingByLongPress) {
            binding.playerView.hideController()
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        val target = currentChannel ?: loadedChannels.firstOrNull() ?: defaultChannel
        playChannel(target)
    }

    override fun onStop() {
        super.onStop()
        resetLongPressState()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || !isInPictureInPictureMode) {
            releasePlayer()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (isPlaylistDrawerOpen) {
            closePlaylistDrawer()
        } else {
            super.onBackPressed()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            closePlaylistDrawer()
        }
        binding.playerView.useController = !isInPictureInPictureMode && !isScreenLocked
        binding.tvGestureHud.visibility = View.GONE
        binding.loadingSpinner.visibility = View.GONE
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
                setColor(0x24FFFFFF)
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

    // ============================================================
    // Right-Side Playlist Drawer
    // ============================================================
    private fun openPlaylistDrawer() {
        if (loadedChannels.size <= 1) return
        isPlaylistDrawerOpen = true
        rebuildPlaylistDrawerItems()
        binding.playlistDrawer.visibility = View.VISIBLE
        binding.btnDrawerHandle.visibility = View.GONE
        binding.playerView.hideController()
    }

    private fun closePlaylistDrawer() {
        isPlaylistDrawerOpen = false
        binding.playlistDrawer.visibility = View.GONE
        binding.btnDrawerHandle.visibility =
            if (loadedChannels.size > 1 && !isScreenLocked) View.VISIBLE else View.GONE
    }

    private fun togglePlaylistDrawer() {
        if (isPlaylistDrawerOpen) closePlaylistDrawer() else openPlaylistDrawer()
    }

    private fun rebuildPlaylistDrawerItems() {
        val container = binding.drawerListContainer
        container.removeAllViews()
        binding.tvDrawerCount.text = "${loadedChannels.size} ch"

        val currentIdx = loadedChannels.indexOf(currentChannel)

        loadedChannels.forEachIndexed { index, ch ->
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
                    setColor(if (isSelected) 0xFF2A3B4C.toInt() else 0xFF242424.toInt())
                    setStroke(dp(1), if (isSelected) 0xFF66B2FF.toInt() else 0xFF3A3A3A.toInt())
                }
            }
            val playIcon = TextView(this).apply {
                text = "▶"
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
            thumb.addView(playIcon)
            thumb.addView(idxBadge)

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
            val groupStr = ch.groupTitle?.takeIf { it.isNotBlank() } ?: "Channel"
            val drmTag = ch.drmScheme?.takeIf { it.isNotBlank() }?.uppercase()?.let { " • $it" } ?: ""
            val hostStr = runCatching { Uri.parse(ch.streamUrl).host }.getOrNull() ?: "Stream"
            val tvMeta = TextView(this).apply {
                text = if (isSelected) "Sedang diputar • $groupStr$drmTag" else "$groupStr$drmTag • 24m"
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

            container.addView(itemRoot)
        }
    }

    // ============================================================
    // Center controls visibility saat loading/buffering
    // ============================================================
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

    private fun resetLongPressState() {
        if (isFastForwarding2x || isScrubbingByLongPress) {
            isFastForwarding2x = false
            isScrubbingByLongPress = false
            lastLiveSeekElapsedMs = 0L
            player?.playbackParameters = PlaybackParameters(1.0f, 1.0f)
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
            if (isPlaylistDrawerOpen) closePlaylistDrawer() else finish()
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
                if (isScreenLocked) return
                val exoPlayer = player ?: return
                isFastForwarding2x = true
                isScrubbingByLongPress = false
                lastLiveSeekElapsedMs = 0L
                scrubStartX = e.x
                scrubOriginPositionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
                scrubTargetPositionMs = scrubOriginPositionMs

                exoPlayer.playbackParameters = PlaybackParameters(2.0f, 1.0f)
                suppressPlayerControllerDuringGesture()
                binding.tvGestureHud.text = "2x >>  |  Swipe left/right to seek"
                binding.tvGestureHud.visibility = View.VISIBLE
                hudHandler.removeCallbacks(hideHudRunnable)
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (isScreenLocked) return true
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
                if (isFastForwarding2x || isScrubbingByLongPress) {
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
                    if (isFastForwarding2x) {
                        suppressPlayerControllerDuringGesture()
                        val dxFromLongPress = event.x - scrubStartX
                        val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 2f
                        val dpMoved = dxFromLongPress / density

                        if (!isScrubbingByLongPress && abs(dpMoved) >= 8f) {
                            isScrubbingByLongPress = true
                            lastLiveSeekElapsedMs = 0L
                            player?.playbackParameters = PlaybackParameters(1.0f, 1.0f)
                        }

                        if (isScrubbingByLongPress) {
                            val exoPlayer = player
                            val deltaMs = (dpMoved * (1000f / 10f)).toLong()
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
                            val targetVol = (initialVolume + (deltaRatio * maxVol).toInt()).coerceIn(0, maxVol)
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
                    if (isFastForwarding2x) {
                        val shouldSeek = isScrubbingByLongPress
                        val targetMs = scrubTargetPositionMs
                        isFastForwarding2x = false
                        isScrubbingByLongPress = false
                        lastLiveSeekElapsedMs = 0L
                        player?.playbackParameters = PlaybackParameters(1.0f, 1.0f)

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
            String.format("%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format("%02d:%02d", mins, secs)
        }
    }

    private fun showGestureHud(text: String) {
        binding.tvGestureHud.text = text
        binding.tvGestureHud.visibility = View.VISIBLE
        hudHandler.removeCallbacks(hideHudRunnable)
        hudHandler.postDelayed(hideHudRunnable, 900L)
    }

    // ============================================================
    // Compact Aspect Ratio Dialog (2 kolom x 3 baris)
    // ============================================================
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
                    text = if (selected) "✓  $label" else label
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

    // ============================================================
    // Compact Media Track Dialog (2 kolom VIDEO/AUDIO)
    // ============================================================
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
            text = if (selected) "✓" else ""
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
        val exoPlayer = player ?: return

        data class TrackEntry(
            val groupIdx: Int,
            val trackIdx: Int,
            val label: String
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
                        val entry = TrackEntry(gIdx, tIdx, desc)
                        if (group.type == C.TRACK_TYPE_VIDEO) v.add(entry) else a.add(entry)
                    }
                }
            }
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
            text = "✕"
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
                    text = "—"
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
    // Compact Subtitle Dialog
    // ============================================================
    private fun showSubtitleOptionsDialog() {
        val items = listOf(
            "Embedded Subtitles",
            "Local File (.srt / .vtt)",
            "Online URL (.srt / .vtt)",
            "Turn Off Subtitles"
        )
        val currentChecked = when {
            subtitleDisabledByUser -> 3
            externalSubtitleUri != null -> 2
            else -> 0
        }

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

        items.forEachIndexed { index, label ->
            val selected = index == currentChecked
            val row = TextView(this).apply {
                text = if (selected) "✓  $label" else "      $label"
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
                            player?.trackSelectionParameters = player?.trackSelectionParameters
                                ?.buildUpon()
                                ?.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                ?.build() ?: return@setOnClickListener
                            currentChannel?.let { playChannel(it) }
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
            val dialogW = minOf(dp(290), (baseW * 0.68f).toInt()).coerceAtLeast(dp(210))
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
            text = "✕"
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
                text = if (selected) "✓  $label" else "      $label"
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
            hint = "https://.../subtitle.srt"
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
        val uriStr = uri.toString().lowercase()
        externalSubtitleMime = if (uriStr.contains(".vtt")) {
            MimeTypes.TEXT_VTT
        } else {
            MimeTypes.APPLICATION_SUBRIP
        }
        externalSubtitleUri = uri
        currentChannel?.let { playChannel(it) }
        showGestureHud("Sub ON")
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
                if (!isPlaylistDrawerOpen && !isScreenLocked) View.VISIBLE else View.GONE
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val uri = extractUriFromIntent(intent)
        if (uri == null) {
            loadedChannels = listOf(defaultChannel)
            updatePlaylistActionVisibility(1)
            playChannel(defaultChannel)
            return
        }

        val unwrappedStream = extractStreamParamIfPresent(uri)
        val uriStr = uri.toString().lowercase()
        val isPlaylist = uriStr.contains(".m3u") || uriStr.contains("playlist")

        if (isPlaylist) {
            loadM3uFromUri(uri)
        } else if (unwrappedStream != null) {
            val ch = M3uChannel(title = "Stream Intent", streamUrl = unwrappedStream)
            loadedChannels = listOf(ch)
            updatePlaylistActionVisibility(1)
            playChannel(ch)
        } else {
            loadM3uOrDirectStream(uri)
        }
    }

    private fun extractStreamParamIfPresent(uri: Uri): String? {
        val streamVal = uri.getQueryParameter("stream")?.trim()
        if (!streamVal.isNullOrEmpty() &&
            (streamVal.startsWith("http://", true) || streamVal.startsWith("https://", true)) &&
            !streamVal.contains(".m3u", true)
        ) {
            return streamVal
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
        binding.loadingSpinner.visibility = View.VISIBLE
        setCenterControlsVisible(false)
        thread {
            try {
                val rawText = readTextFromUri(uri)
                val channels = M3uParser.parse(rawText)
                runOnUiThread {
                    binding.loadingSpinner.visibility = View.GONE
                    if (channels.isNotEmpty()) {
                        loadedChannels = channels
                        updatePlaylistActionVisibility(channels.size)
                        playChannel(channels.first())
                    } else {
                        val direct = M3uChannel(title = "Stream", streamUrl = uri.toString())
                        loadedChannels = listOf(direct)
                        updatePlaylistActionVisibility(1)
                        playChannel(direct)
                    }
                }
            } catch (_: Exception) {
                runOnUiThread {
                    binding.loadingSpinner.visibility = View.GONE
                    val direct = M3uChannel(title = "Stream", streamUrl = uri.toString())
                    loadedChannels = listOf(direct)
                    updatePlaylistActionVisibility(1)
                    playChannel(direct)
                }
            }
        }
    }

    private fun loadM3uFromUri(uri: Uri) {
        binding.loadingSpinner.visibility = View.VISIBLE
        setCenterControlsVisible(false)
        thread {
            try {
                val rawText = readTextFromUri(uri)
                val channels = M3uParser.parse(rawText)
                runOnUiThread {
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
                runOnUiThread {
                    binding.loadingSpinner.visibility = View.GONE
                    Toast.makeText(this, "Failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun readTextFromUri(uri: Uri): String {
        return when (uri.scheme?.lowercase()) {
            "content", "file" -> {
                contentResolver.openInputStream(uri)?.use { input ->
                    BufferedReader(InputStreamReader(input)).readText()
                } ?: error("Failed to read file")
            }

            "http", "https" -> {
                val conn = (URL(uri.toString()).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 15000
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                }
                conn.inputStream.use { input ->
                    BufferedReader(InputStreamReader(input)).readText()
                }
            }

            else -> error("Unsupported scheme")
        }
    }

    private fun showChannelPicker() {
        togglePlaylistDrawer()
    }

    private fun playChannel(channel: M3uChannel) {
        currentChannel = channel
        currentProgramTitle = null
        updateHeaderLabels()
        ensurePlayerInitialized()
        val exoPlayer = player ?: return
        binding.loadingSpinner.visibility = View.VISIBLE
        setCenterControlsVisible(false)

        val httpFactory = DefaultHttpDataSource.Factory().apply {
            val nonUaHeaders = channel.headers.filterKeys { !it.equals("User-Agent", ignoreCase = true) }
            if (nonUaHeaders.isNotEmpty()) {
                setDefaultRequestProperties(nonUaHeaders)
            }
            channel.headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.let {
                setUserAgent(it.value)
            }
        }

        val mimeType = when {
            channel.streamUrl.contains(".m3u8", ignoreCase = true) -> MimeTypes.APPLICATION_M3U8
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

        val mediaItemBuilder = MediaItem.Builder().setUri(Uri.parse(channel.streamUrl))
        if (mimeType != null) {
            mediaItemBuilder.setMimeType(mimeType)
        }
        if (drmConfig != null) {
            mediaItemBuilder.setDrmConfiguration(drmConfig)
        }

        val mediaSourceFactory = DefaultMediaSourceFactory(this)
            .setDataSourceFactory(httpFactory)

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
        val finalSource = if (!subtitleDisabledByUser) {
            externalSubtitleUri?.let { subUri ->
                val subConfig = MediaItem.SubtitleConfiguration.Builder(subUri)
                    .setMimeType(externalSubtitleMime)
                    .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                    .build()
                val subSource = SingleSampleMediaSource.Factory(httpFactory)
                    .createMediaSource(subConfig, C.TIME_UNSET)
                MergingMediaSource(baseSource, subSource)
            } ?: baseSource
        } else {
            baseSource
        }

        exoPlayer.setMediaSource(finalSource)
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
    }

    private fun releasePlayer() {
        binding.playerView.player = null
        player?.release()
        player = null
    }
}