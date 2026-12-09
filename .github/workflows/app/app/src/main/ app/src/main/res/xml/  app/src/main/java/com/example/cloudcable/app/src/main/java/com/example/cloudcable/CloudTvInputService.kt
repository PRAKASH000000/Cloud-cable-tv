package com.example.cloudcable

import android.content.Context
import android.media.tv.TvContract
import android.media.tv.TvInputManager
import android.media.tv.TvInputService
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class CloudTvInputService : TvInputService() {
    override fun onCreateSession(inputId: String): Session = UniversalCableSession(this)

    private class UniversalCableSession(private val context: Context) : Session(context) {
        private val okHttp = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()

        data class StreamCandidate(val url: String, val headers: Map<String, String>)

        private var player: ExoPlayer? = null
        private var currentSurface: Surface? = null
        private var currentVolume: Float = 1.0f
        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile
        private var tuneToken = 0

        override fun onSetSurface(surface: Surface?): Boolean {
            currentSurface = surface
            player?.setVideoSurface(surface)
            return true
        }

        override fun onTune(channelUri: Uri): Boolean {
            val myToken = ++tuneToken
            notifyVideoUnavailable(TvInputManager.VIDEO_UNAVAILABLE_REASON_TUNING)
            player?.stop()

            var streamApiUrl: String? = null
            val proj = arrayOf(TvContract.Channels.COLUMN_INTERNAL_PROVIDER_DATA)
            context.contentResolver.query(channelUri, proj, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    streamApiUrl = String(c.getBlob(0), Charsets.UTF_8)
                }
            }
            val apiTarget = streamApiUrl ?: run {
                notifyVideoUnavailable(TvInputManager.VIDEO_UNAVAILABLE_REASON_UNKNOWN)
                return false
            }

            Thread {
                try {
                    val req = Request.Builder().url(apiTarget).build()
                    val json = okHttp.newCall(req).execute().use {
                        JSONObject(it.body?.string() ?: "{}")
                    }
                    if (myToken != tuneToken) return@Thread

                    val streams = json.optJSONArray("streams")
                    val candidates = mutableListOf<StreamCandidate>()
                    if (streams != null) {
                        for (i in 0 until streams.length()) {
                            val s = streams.getJSONObject(i)
                            val url = s.optString("url")
                            if (url.isEmpty()) continue

                            val headersMap = mutableMapOf<String, String>()
                            val reqHeaders = s.optJSONObject("behaviorHints")
                                ?.optJSONObject("proxyHeaders")
                                ?.optJSONObject("request")
                            reqHeaders?.keys()?.forEach { key ->
                                headersMap[key] = reqHeaders.getString(key)
                            }
                            candidates.add(StreamCandidate(url, headersMap))
                        }
                    }

                    if (candidates.isEmpty()) {
                        notifyVideoUnavailable(TvInputManager.VIDEO_UNAVAILABLE_REASON_UNKNOWN)
                        return@Thread
                    }

                    mainHandler.post {
                        if (myToken == tuneToken) {
                            playCandidate(candidates, 0, myToken)
                        }
                    }
                } catch (e: Exception) {
                    if (myToken == tuneToken) {
                        notifyVideoUnavailable(TvInputManager.VIDEO_UNAVAILABLE_REASON_UNKNOWN)
                    }
                }
            }.start()

            return true
        }

        private fun playCandidate(candidates: List<StreamCandidate>, index: Int, token: Int) {
            if (token != tuneToken) return
            if (index >= candidates.size) {
                notifyVideoUnavailable(TvInputManager.VIDEO_UNAVAILABLE_REASON_UNKNOWN)
                return
            }

            val candidate = candidates[index]
            player?.release()

            val dataSourceFactory = OkHttpDataSource.Factory(okHttp)
                .setDefaultRequestProperties(candidate.headers)

            player = ExoPlayer.Builder(context)
                .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
                .build().apply {
                    volume = currentVolume
                    setVideoSurface(currentSurface)
                    addListener(object : Player.Listener {
                        override fun onPlaybackStateChanged(playbackState: Int) {
                            if (playbackState == Player.STATE_READY && token == tuneToken) {
                                notifyVideoAvailable()
                            }
                        }

                        override fun onPlayerError(error: PlaybackException) {
                            // Automatic failover to next mirror link if stream 1 fails
                            if (token == tuneToken) {
                                playCandidate(candidates, index + 1, token)
                            }
                        }
                    })
                    setMediaItem(MediaItem.fromUri(candidate.url))
                    prepare()
                    playWhenReady = true
                }
        }

        override fun onSetStreamVolume(volume: Float) {
            currentVolume = volume
            player?.volume = volume
        }

        override fun onRelease() {
            tuneToken++
            player?.release()
            player = null
        }
    }
}
