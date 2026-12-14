package com.example.drmstreamer

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.example.drmstreamer.databinding.ActivityMainBinding
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var player: ExoPlayer? = null

    private var loadedChannels: List<M3uChannel> = emptyList()
    private var currentChannel: M3uChannel? = null

    private val defaultChannel = M3uChannel(
        title = "Default Widevine Test",
        streamUrl = "https://storage.googleapis.com/wvmedia/cenc/h264/tears/tears.mpd",
        drmScheme = "widevine",
        licenseUri = "https://proxy.uat.widevine.com/proxy?video_id=2015_tears&provider=widevine_test"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnPlaylist.setOnClickListener {
            showChannelPicker()
        }

        handleIncomingIntent(intent)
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
        releasePlayer()
    }

    private fun ensurePlayerInitialized() {
        if (player == null) {
            val exoPlayer = ExoPlayer.Builder(this).build()
            binding.playerView.player = exoPlayer
            player = exoPlayer
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val uri = extractUriFromIntent(intent)
        if (uri == null) {
            loadedChannels = listOf(defaultChannel)
            binding.btnPlaylist.visibility = View.GONE
            playChannel(defaultChannel)
            return
        }

        loadM3uFromUri(uri)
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

    private fun loadM3uFromUri(uri: Uri) {
        thread {
            try {
                val rawText = when (uri.scheme?.lowercase()) {
                    "content", "file" -> {
                        contentResolver.openInputStream(uri)?.use { input ->
                            BufferedReader(InputStreamReader(input)).readText()
                        } ?: error("Tidak bisa membaca file M3U")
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

                    else -> error("Scheme tidak didukung: ${uri.scheme}")
                }

                val channels = M3uParser.parse(rawText)
                runOnUiThread {
                    if (channels.isEmpty()) {
                        Toast.makeText(this, "Playlist M3U kosong atau tidak valid", Toast.LENGTH_SHORT).show()
                    } else {
                        loadedChannels = channels
                        binding.btnPlaylist.visibility = if (channels.size > 1) View.VISIBLE else View.GONE
                        Toast.makeText(this, "Memuat ${channels.size} channel M3U", Toast.LENGTH_SHORT).show()
                        playChannel(channels.first())
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Gagal memuat M3U: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showChannelPicker() {
        if (loadedChannels.isEmpty()) return
        val labels = loadedChannels.mapIndexed { index, ch ->
            val groupPrefix = ch.groupTitle?.let { "[$it] " } ?: ""
            "${index + 1}. $groupPrefix${ch.title}"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle(getString(R.string.choose_channel))
            .setItems(labels) { _, which ->
                playChannel(loadedChannels[which])
            }
            .show()
    }

    private fun playChannel(channel: M3uChannel) {
        currentChannel = channel
        ensurePlayerInitialized()
        val exoPlayer = player ?: return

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

        val mediaSource = mediaSourceFactory.createMediaSource(mediaItemBuilder.build())
        exoPlayer.setMediaSource(mediaSource)
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
    }

    private fun releasePlayer() {
        binding.playerView.player = null
        player?.release()
        player = null
    }
}
