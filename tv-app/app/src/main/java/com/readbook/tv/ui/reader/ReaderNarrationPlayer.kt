package com.readbook.tv.ui.reader

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** A book owns one worker/player. Turning pages never waits on native teardown. */
class ReaderNarrationPlayer(context: Context, private val onState: (State) -> Unit) {
    enum class State { LOADING, PLAYING, COMPLETE, PAUSED, ERROR }
    private data class Request(val epoch: Long, val file: File, val range: NarrationRange)
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("BookNarration").apply { start() }
    private val worker = Handler(thread.looper)
    private val desired = AtomicReference<Request?>()
    private val generation = AtomicLong()
    private val closed = AtomicBoolean()
    private val position = AtomicLong(-1)
    val positionMs: Long get() = position.get()
    // Everything below is touched on the player worker only.
    private var player: MediaPlayer? = null
    private var path: String? = null
    private var prepared = false
    private var seekEpoch: Long? = null
    private var hasFocus = false
    private var focusSuspended = false
    private var playingEpoch: Long? = null
    private val focus = AudioManager.OnAudioFocusChangeListener { change ->
        if (change < 0) worker.post {
            hasFocus = false
            focusSuspended = true; playingEpoch = null
            runCatching { if (prepared && player?.isPlaying == true) player?.pause() }
            worker.removeCallbacks(tick)
            desired.get()?.let { emit(State.PAUSED, it) }
        }
    }
    private val tick = object : Runnable {
        override fun run() {
            val request = desired.get() ?: return
            if (playingEpoch != request.epoch) return
            val media = player ?: return
            try {
                val now = media.currentPosition.toLong(); position.set(now)
                if (now >= request.range.endMs) {
                    Log.d("ReaderNarration", "complete position=$now end=${request.range.endMs}")
                    media.pause(); abandonFocus(); emit(State.COMPLETE, request)
                } else worker.postDelayed(this, 35)
            } catch (_: Exception) { fail(request) }
        }
    }

    fun play(file: File, range: NarrationRange) {
        if (closed.get()) return
        val request = Request(generation.incrementAndGet(), file, range)
        desired.set(request); position.set(range.startMs)
        worker.post {
            if (!current(request)) return@post
            focusSuspended = false
            worker.removeCallbacks(tick)
            emit(State.LOADING, request)
            try {
                if (player == null || path != file.absolutePath) {
                    releasePlayer()
                    val media = MediaPlayer(); player = media; path = file.absolutePath
                    media.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    media.setDataSource(file.absolutePath)
                    media.setOnPreparedListener { prepared = true; seekLatest() }
                    media.setOnSeekCompleteListener {
                        val completed = seekEpoch; seekEpoch = null
                        val latest = desired.get()
                        if (latest == null || closed.get() || focusSuspended) return@setOnSeekCompleteListener
                        if (latest.epoch != completed) { seekLatest(); return@setOnSeekCompleteListener }
                        try {
                            if (!requestFocus()) { emit(State.PAUSED, latest); return@setOnSeekCompleteListener }
                            if (current(latest)) {
                                playingEpoch = latest.epoch; media.start()
                                Log.d("ReaderNarration", "play start=${latest.range.startMs} end=${latest.range.endMs} epoch=${latest.epoch}")
                                emit(State.PLAYING, latest); worker.post(tick)
                            }
                        } catch (_: Exception) { fail(latest) }
                    }
                    media.setOnCompletionListener { desired.get()?.takeIf { it.epoch == playingEpoch }?.let { worker.removeCallbacks(tick); playingEpoch = null; abandonFocus(); emit(State.COMPLETE, it) } }
                    media.setOnErrorListener { _, _, _ -> desired.get()?.let { fail(it) }; true }
                    media.prepareAsync()
                } else if (prepared) seekLatest()
            } catch (_: Exception) { fail(request) }
        }
    }

    private fun seekLatest() {
        val request = desired.get() ?: return
        val media = player ?: return
        if (!prepared || seekEpoch != null || !current(request)) return
        try {
            if (media.isPlaying) media.pause()
            playingEpoch = null; seekEpoch = request.epoch
            if (Build.VERSION.SDK_INT >= 26) media.seekTo(request.range.startMs, MediaPlayer.SEEK_CLOSEST)
            else @Suppress("DEPRECATION") media.seekTo(request.range.startMs.toInt())
        } catch (_: Exception) { seekEpoch = null; fail(request) }
    }

    fun stop() {
        generation.incrementAndGet(); desired.set(null)
        worker.post {
            worker.removeCallbacks(tick)
            playingEpoch = null
            runCatching { if (prepared && player?.isPlaying == true) player?.pause() }
            abandonFocus()
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        desired.set(null); generation.incrementAndGet()
        worker.post { worker.removeCallbacks(tick); releasePlayer(); thread.quitSafely() }
    }

    private fun current(request: Request) = !closed.get() && desired.get()?.epoch == request.epoch
    private fun emit(state: State, request: Request) { main.post { if (current(request)) onState(state) } }
    private fun fail(request: Request) {
        worker.removeCallbacks(tick); emit(State.ERROR, request); releasePlayer()
    }
    @Suppress("DEPRECATION") private fun requestFocus(): Boolean {
        if (!hasFocus) hasFocus = audio.requestAudioFocus(focus, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return hasFocus
    }
    @Suppress("DEPRECATION") private fun abandonFocus() {
        if (hasFocus) { hasFocus = false; runCatching { audio.abandonAudioFocus(focus) } }
    }
    private fun releasePlayer() {
        prepared = false; seekEpoch = null; playingEpoch = null; path = null
        val old = player; player = null
        runCatching { old?.setOnPreparedListener(null); old?.setOnSeekCompleteListener(null); old?.setOnErrorListener(null); old?.setOnCompletionListener(null) }
        runCatching { old?.pause() }; abandonFocus(); runCatching { old?.release() }
    }
}
