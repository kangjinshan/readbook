package com.readbook.tv.ui.reader

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max

/** A book owns one worker/player. Turning pages never waits on native teardown. */
class ReaderNarrationPlayer(
    context: Context,
    private val onState: (State) -> Unit,
    private val onPosition: (Long) -> Unit
) {
    constructor(context: Context, onState: (State) -> Unit) : this(context, onState, {})
    enum class State { LOADING, PLAYING, COMPLETE, PAUSED, ERROR }
    private data class Request(val epoch: Long, val file: File, val range: NarrationRange)
    private class PlaybackSession(
        val request: Request,
        val sampleRate: Int,
        val baseMs: Long,
        val track: AudioTrack
    ) {
        val trackLock = Any()
        @Volatile var released: Boolean = false
        @Volatile var startedAudio: Boolean = false
        @Volatile var playStartedNs: Long = 0L
        @Volatile var hasTimestamp: Boolean = false
        @Volatile var writtenFrames: Long = 0L
        @Volatile var endReached: Boolean = false
        @Volatile var lastReportedPosMs: Long = baseMs
        @Volatile var lastHeadFrames: Long = 0L

        fun release() {
            synchronized(trackLock) {
                if (released) return
                released = true
                runCatching { track.pause() }
                runCatching { track.flush() }
                runCatching { track.stop() }
                runCatching { track.release() }
            }
        }
    }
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
    private var hasFocus = false
    private var focusSuspended = false
    private var playingEpoch: Long? = null
    private var decodeThread: Thread? = null
    private val activeSession = AtomicReference<PlaybackSession?>()
    private val focus = AudioManager.OnAudioFocusChangeListener { change ->
        if (change < 0) worker.post {
            hasFocus = false
            focusSuspended = true; playingEpoch = null
            worker.removeCallbacks(tick)
            stopActivePlayback()
            desired.get()?.let { emit(State.PAUSED, it) }
        }
    }
    private val tick = object : Runnable {
        override fun run() {
            val request = desired.get() ?: return
            if (playingEpoch != request.epoch) return
            val session = activeSession.get()
            if (session == null || session.request.epoch != request.epoch || !session.startedAudio) {
                worker.postDelayed(this, 25)
                return
            }
            try {
                val headFrames = audibleHeadFrames(session)
                val playedMs = (headFrames * 1000L) / session.sampleRate
                val rawPos = session.baseMs + playedMs
                val now = max(session.lastReportedPosMs, rawPos).coerceAtLeast(request.range.startMs)
                session.lastReportedPosMs = now
                position.set(now)
                val finishedDrain = session.endReached && headFrames >= session.writtenFrames
                if (now >= request.range.endMs || finishedDrain) {
                    val finalPos = max(now, request.range.endMs)
                    position.set(finalPos)
                    Log.d("ReaderNarration", "complete position=$finalPos end=${request.range.endMs}")
                    playingEpoch = null
                    stopActivePlayback()
                    abandonFocus()
                    emit(State.COMPLETE, request)
                } else {
                    emitPosition(now, request)
                    worker.postDelayed(this, 30)
                }
            } catch (_: Exception) { fail(request) }
        }
    }

    private fun audibleHeadFrames(session: PlaybackSession): Long {
        val written = session.writtenFrames
        val ts = AudioTimestamp()
        val head: Long
        var gotTs = false
        synchronized(session.trackLock) {
            if (session.released || activeSession.get() !== session) return session.lastHeadFrames
            head = session.track.playbackHeadPosition.toLong() and 0xffffffffL
            if (head > 0L) {
                gotTs = session.track.getTimestamp(ts)
            }
        }
        if (head <= 0L) return session.lastHeadFrames
        val cap = max(written, head)
        val nowNs = System.nanoTime()
        val candidate = if (gotTs && ts.framePosition > 0L) {
            session.hasTimestamp = true
            val elapsedNs = nowNs - ts.nanoTime
            if (elapsedNs in 0L..500_000_000L) {
                (ts.framePosition + (elapsedNs * session.sampleRate) / 1_000_000_000L).coerceIn(0L, cap)
            } else if (session.endReached && head >= written) {
                written
            } else {
                session.lastHeadFrames
            }
        } else if (!session.hasTimestamp) {
            // Before the HAL reports its first audible AudioTimestamp, playbackHeadPosition reflects
            // mixer pre-fill rather than speaker output. Hold briefly so word 1 starts on real audio,
            // then fall back gracefully on devices whose HAL never supplies timestamps.
            val sincePlayNs = (nowNs - session.playStartedNs).coerceAtLeast(0L)
            if (sincePlayNs < 160_000_000L) {
                0L
            } else {
                val wallFrames = ((sincePlayNs - 100_000_000L) * session.sampleRate) / 1_000_000_000L
                head.coerceAtMost(wallFrames.coerceAtLeast(0L)).coerceAtMost(cap)
            }
        } else if (session.endReached && head >= written) {
            written
        } else {
            session.lastHeadFrames
        }
        val monotonic = max(session.lastHeadFrames, candidate)
        session.lastHeadFrames = monotonic
        return monotonic
    }

    fun play(file: File, range: NarrationRange) {
        if (closed.get()) return
        val request = Request(generation.incrementAndGet(), file, range)
        desired.set(request); position.set(range.startMs)
        worker.post {
            if (!current(request)) return@post
            focusSuspended = false
            worker.removeCallbacks(tick)
            stopActivePlayback()
            emit(State.LOADING, request)
            if (!requestFocus()) {
                emit(State.PAUSED, request)
                return@post
            }
            if (!current(request)) return@post
            playingEpoch = request.epoch
            val runner = Thread({ decodeAndPlay(request) }, "BookNarrationDecode-${request.epoch}")
            decodeThread = runner
            runner.start()
        }
    }

    private fun decodeAndPlay(request: Request) {
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var session: PlaybackSession? = null
        try {
            extractor = MediaExtractor().apply { setDataSource(request.file.absolutePath) }
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                val mime = candidate.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = candidate
                    break
                }
            }
            if (trackIndex < 0 || format == null) throw IllegalStateException("No audio track")
            extractor.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val targetStartUs = request.range.startMs * 1000L
            val targetEndUs = request.range.endMs * 1000L
            // Seek slightly prior to targetStartUs so MP3 bit-reservoir primes cleanly before trimming.
            val seekUs = (targetStartUs - 200_000L).coerceAtLeast(0L)
            extractor.seekTo(seekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
                val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                    format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                } else AudioFormat.ENCODING_PCM_16BIT
                val bytesPerFrame = channels * if (encoding == AudioFormat.ENCODING_PCM_8BIT) 1 else 2
                val maxInput = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(32768)
                } else 65536
                val buf = java.nio.ByteBuffer.allocateDirect(maxInput)
                var chunk = ByteArray(maxInput)
                while (current(request) && !focusSuspended) {
                    val sampleTimeUs = extractor.sampleTime
                    val read = extractor.readSampleData(buf, 0)
                    if (read < 0 || sampleTimeUs < 0L) break
                    if (sampleTimeUs >= targetEndUs) break
                    buf.position(0)
                    if (chunk.size < read) chunk = ByteArray(read)
                    buf.get(chunk, 0, read)
                    val chunkEndUs = sampleTimeUs + (read / bytesPerFrame) * 1_000_000L / sampleRate
                    if (chunkEndUs > targetStartUs) {
                        var offsetBytes = 0
                        var lengthBytes = read
                        if (sampleTimeUs < targetStartUs) {
                            val skipFrames = ((targetStartUs - sampleTimeUs) * sampleRate) / 1_000_000L
                            offsetBytes = (skipFrames.toInt() * bytesPerFrame).coerceIn(0, read)
                            lengthBytes = read - offsetBytes
                        }
                        if (chunkEndUs > targetEndUs) {
                            val keepFrames = ((targetEndUs - max(sampleTimeUs, targetStartUs)) * sampleRate) / 1_000_000L
                            lengthBytes = lengthBytes.coerceAtMost((keepFrames.toInt() * bytesPerFrame).coerceAtLeast(0))
                        }
                        if (lengthBytes > 0) {
                            if (session == null) {
                                val firstUs = sampleTimeUs + (offsetBytes / bytesPerFrame) * 1_000_000L / sampleRate
                                val created = PlaybackSession(
                                    request,
                                    sampleRate,
                                    firstUs / 1000L,
                                    createAudioTrack(sampleRate, channels, encoding)
                                )
                                if (!attachSession(created)) {
                                    created.release()
                                    return
                                }
                                session = created
                            }
                            writePcm(session, chunk, offsetBytes, lengthBytes, bytesPerFrame)
                        }
                    }
                    extractor.advance()
                }
                val active = session
                if (active != null) {
                    if (!active.startedAudio && current(request) && !focusSuspended) {
                        beginTrackPlayback(active)
                    }
                    active.endReached = true
                } else if (current(request) && !focusSuspended) {
                    completeEmpty(request)
                }
                return
            }

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputEos = false
            var outputEos = false
            var bytesPerFrame = channels * 2
            var pcmBytes = ByteArray(16384)

            while (!outputEos && current(request) && !focusSuspended) {
                if (!inputEos) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        val sampleTimeUs = extractor.sampleTime
                        if (sampleSize < 0 || sampleTimeUs < 0L || sampleTimeUs > targetEndUs + 250_000L) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, sampleTimeUs, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        bytesPerFrame = channels * 2
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0 && current(request) && !focusSuspended) {
                            val ptsUs = info.presentationTimeUs
                            val totalFrames = info.size / bytesPerFrame
                            val bufEndUs = ptsUs + totalFrames * 1_000_000L / sampleRate
                            if (ptsUs >= targetEndUs) {
                                outputEos = true
                            } else if (bufEndUs > targetStartUs) {
                                var startFrame = 0
                                if (ptsUs < targetStartUs) {
                                    startFrame = (((targetStartUs - ptsUs) * sampleRate) / 1_000_000L)
                                        .toInt().coerceIn(0, totalFrames)
                                }
                                var endFrame = totalFrames
                                if (bufEndUs > targetEndUs) {
                                    endFrame = (((targetEndUs - ptsUs) * sampleRate) / 1_000_000L)
                                        .toInt().coerceIn(startFrame, totalFrames)
                                }
                                val keepFrames = endFrame - startFrame
                                if (keepFrames > 0) {
                                    if (session == null) {
                                        val firstFrameUs = ptsUs + startFrame * 1_000_000L / sampleRate
                                        val created = PlaybackSession(
                                            request,
                                            sampleRate,
                                            firstFrameUs / 1000L,
                                            createAudioTrack(sampleRate, channels, AudioFormat.ENCODING_PCM_16BIT)
                                        )
                                        if (!attachSession(created)) {
                                            created.release()
                                            codec.releaseOutputBuffer(outIdx, false)
                                            return
                                        }
                                        session = created
                                    }
                                    val keepBytes = keepFrames * bytesPerFrame
                                    if (pcmBytes.size < keepBytes) pcmBytes = ByteArray(keepBytes)
                                    outBuf.position(info.offset + startFrame * bytesPerFrame)
                                    outBuf.get(pcmBytes, 0, keepBytes)
                                    writePcm(session, pcmBytes, 0, keepBytes, bytesPerFrame)
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputEos = true
                    }
                }
            }
            val active = session
            if (active != null) {
                if (!active.startedAudio && current(request) && !focusSuspended) {
                    beginTrackPlayback(active)
                }
                active.endReached = true
            } else if (current(request) && !focusSuspended) {
                completeEmpty(request)
            }
        } catch (e: Exception) {
            if (current(request) && !closed.get()) {
                Log.w("ReaderNarration", "decode error", e)
                worker.post { if (current(request)) fail(request) }
            }
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor?.release() }
            // Only release track immediately if cancelled; otherwise tick drains and releases it on COMPLETE/stop.
            if (!current(request) || closed.get() || focusSuspended) {
                session?.let { s ->
                    activeSession.compareAndSet(s, null)
                    s.release()
                }
            }
        }
    }

    private fun createAudioTrack(sampleRate: Int, channels: Int, encoding: Int): AudioTrack {
        val channelMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding).coerceAtLeast(4096)
        // Keep the output buffer compact (~150ms) so playback starts fast and audio/highlight latency stays tight.
        val targetBuf = max(minBuf, sampleRate * channels * 2 / 6)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val fmt = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .setEncoding(encoding)
            .build()
        return if (Build.VERSION.SDK_INT >= 23) {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(fmt)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(targetBuf)
                .build()
        } else {
            AudioTrack(attrs, fmt, targetBuf, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE)
        }
    }

    private fun attachSession(session: PlaybackSession): Boolean {
        if (!current(session.request) || closed.get() || focusSuspended) return false
        val previous = activeSession.getAndSet(session)
        if (previous != null && previous !== session) {
            previous.release()
        }
        if (!current(session.request) || closed.get() || focusSuspended) {
            activeSession.compareAndSet(session, null)
            return false
        }
        return true
    }

    private fun beginTrackPlayback(session: PlaybackSession) {
        val request = session.request
        if (!current(request) || closed.get() || focusSuspended) return
        synchronized(session.trackLock) {
            if (session.released || activeSession.get() !== session) return
            session.playStartedNs = System.nanoTime()
            session.track.play()
        }
        session.startedAudio = true
        Log.d("ReaderNarration", "play start=${request.range.startMs} end=${request.range.endMs} epoch=${request.epoch} sr=${session.sampleRate} written=${session.writtenFrames}")
        emit(State.PLAYING, request)
        emitPosition(session.baseMs, request)
        worker.post(tick)
    }

    private fun completeEmpty(request: Request) {
        worker.post {
            if (current(request)) {
                playingEpoch = null
                abandonFocus()
                emit(State.COMPLETE, request)
            }
        }
    }

    private fun writePcm(
        session: PlaybackSession,
        data: ByteArray,
        offset: Int,
        length: Int,
        bytesPerFrame: Int
    ) {
        val request = session.request
        var pos = offset
        var remaining = length
        while (remaining > 0 && current(request) && !focusSuspended) {
            val written = synchronized(session.trackLock) {
                if (session.released || activeSession.get() !== session) -1
                else if (Build.VERSION.SDK_INT >= 23) {
                    session.track.write(data, pos, remaining, AudioTrack.WRITE_NON_BLOCKING)
                } else {
                    session.track.write(data, pos, remaining)
                }
            }
            if (written > 0) {
                pos += written
                remaining -= written
                session.writtenFrames += (written / bytesPerFrame).toLong()
                if (!session.startedAudio && session.writtenFrames >= (session.sampleRate / 20L).coerceAtLeast(1L)) {
                    beginTrackPlayback(session)
                }
            } else if (written == 0) {
                if (!session.startedAudio) {
                    beginTrackPlayback(session)
                }
                try {
                    Thread.sleep(10)
                } catch (_: InterruptedException) {
                    return
                }
            } else {
                return
            }
        }
    }

    fun stop() {
        generation.incrementAndGet(); desired.set(null)
        worker.post {
            worker.removeCallbacks(tick)
            playingEpoch = null
            stopActivePlayback()
            abandonFocus()
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        desired.set(null); generation.incrementAndGet()
        worker.post { worker.removeCallbacks(tick); stopActivePlayback(); abandonFocus(); thread.quitSafely() }
    }

    private fun current(request: Request) = !closed.get() && desired.get()?.epoch == request.epoch
    private fun emit(state: State, request: Request) { main.post { if (current(request)) onState(state) } }
    private fun emitPosition(posMs: Long, request: Request) { main.post { if (current(request)) onPosition(posMs) } }
    private fun fail(request: Request) {
        worker.removeCallbacks(tick); playingEpoch = null; stopActivePlayback(); abandonFocus(); emit(State.ERROR, request)
    }
    @Suppress("DEPRECATION") private fun requestFocus(): Boolean {
        if (!hasFocus) hasFocus = audio.requestAudioFocus(focus, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return hasFocus
    }
    @Suppress("DEPRECATION") private fun abandonFocus() {
        if (hasFocus) { hasFocus = false; runCatching { audio.abandonAudioFocus(focus) } }
    }
    private fun stopActivePlayback() {
        decodeThread?.interrupt()
        decodeThread = null
        val old = activeSession.getAndSet(null)
        old?.release()
    }
}
