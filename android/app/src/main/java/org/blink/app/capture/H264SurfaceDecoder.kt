package org.blink.app.capture

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Single-threaded low-latency H.264 decoder feeding a Surface. Frames that arrive
 * while the decoder is overloaded are dropped; dependent pictures are ignored
 * until a new IDR frame arrives.
 */
internal class H264SurfaceDecoder(
    private val surface: Surface,
    private val onStatus: (String) -> Unit
) : AutoCloseable {
    private val thread = HandlerThread("B-Link-H264-decoder").apply { start() }
    private val handler = Handler(thread.looper)
    private val closed = AtomicBoolean(false)
    private val pendingFrames = AtomicInteger(0)
    private val droppedFrames = AtomicLong(0)
    private val requireKeyFrame = AtomicBoolean(true)
    private val maxQueuedFrames = 2
    private var decoder: MediaCodec? = null
    private var width = 0
    private var height = 0
    private var waitingForKeyFrame = true
    private var decodedFrames = 0L
    private var statsWindowStartMs = 0L
    private var statsWindowFrames = 0L

    fun configure(newWidth: Int, newHeight: Int, codecData: ByteArray) {
        val configurationCopy = codecData.copyOf()
        val posted = handler.post {
            var sps: ByteArray? = null
            var pps: ByteArray? = null
            try {
                if (closed.get()) return@post
                require(newWidth in 2..8192 && newHeight in 2..8192)
                val foundSps = findNal(configurationCopy, 7)
                val foundPps = findNal(configurationCopy, 8)
                require(foundSps != null && foundPps != null) { "H.264 configuration is missing SPS or PPS" }
                sps = foundSps
                pps = foundPps
                releaseDecoder()
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, newWidth, newHeight)
                format.setByteBuffer("csd-0", ByteBuffer.wrap(foundSps))
                format.setByteBuffer("csd-1", ByteBuffer.wrap(foundPps))
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024)
                if (android.os.Build.VERSION.SDK_INT >= 30) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                format.setInteger(MediaFormat.KEY_PRIORITY, 0)
                val createdDecoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                decoder = createdDecoder
                createdDecoder.configure(format, surface, null, 0)
                createdDecoder.start()
                createdDecoder.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT)
                width = newWidth
                height = newHeight
                waitingForKeyFrame = true
                requireKeyFrame.set(true)
                onStatus("Decoder ready: ${width}×${height}; low-latency queue active; waiting for keyframe")
            } catch (error: Exception) {
                releaseDecoder()
                onStatus("H.264 decoder setup failed: ${error.message}")
                Log.e(TAG, "Could not configure H.264 decoder", error)
            } finally {
                sps?.fill(0)
                pps?.fill(0)
                configurationCopy.fill(0)
            }
        }
        if (!posted) configurationCopy.fill(0)
    }

    fun queueFrame(ptsUs: Long, keyFrame: Boolean, data: ByteArray) {
        if (data.isEmpty() || closed.get()) return
        // MediaCodec owns its input buffer only during queueInputBuffer; copy so the
        // JNI callback can return immediately and release its Java byte array.
        if (requireKeyFrame.get() && !keyFrame) {
            droppedFrames.incrementAndGet()
            return
        }
        val queued = pendingFrames.incrementAndGet()
        if (queued > maxQueuedFrames) {
            pendingFrames.decrementAndGet()
            droppedFrames.incrementAndGet()
            requireKeyFrame.set(true)
            return
        }
        val copy = data.copyOf()
        if (!handler.post {
            try {
                if (closed.get()) return@post
                val codec = decoder ?: return@post
                if ((waitingForKeyFrame || requireKeyFrame.get()) && !keyFrame) {
                    droppedFrames.incrementAndGet()
                    return@post
                }
                val inputIndex = codec.dequeueInputBuffer(0)
                if (inputIndex < 0) {
                    droppedFrames.incrementAndGet()
                    waitingForKeyFrame = true
                    requireKeyFrame.set(true)
                    return@post
                }
                val input = codec.getInputBuffer(inputIndex) ?: run {
                    droppedFrames.incrementAndGet()
                    waitingForKeyFrame = true
                    requireKeyFrame.set(true)
                    return@post
                }
                input.clear()
                if (copy.size > input.remaining()) {
                    droppedFrames.incrementAndGet()
                    codec.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0)
                    waitingForKeyFrame = true
                    requireKeyFrame.set(true)
                    return@post
                }
                input.put(copy)
                codec.queueInputBuffer(inputIndex, 0, copy.size, ptsUs, 0)
                if (keyFrame) {
                    waitingForKeyFrame = false
                    requireKeyFrame.set(false)
                }
                drainOutput(codec)
            } catch (error: Exception) {
                droppedFrames.incrementAndGet()
                waitingForKeyFrame = true
                requireKeyFrame.set(true)
                onStatus("Video decode error; waiting for a new keyframe")
                Log.w(TAG, "Dropping H.264 frame after decoder error", error)
            } finally {
                copy.fill(0)
                pendingFrames.decrementAndGet()
            }
        }) {
            copy.fill(0)
            pendingFrames.decrementAndGet()
            droppedFrames.incrementAndGet()
        }
    }

    private fun drainOutput(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index < 0) break
            codec.releaseOutputBuffer(index, true)
            decodedFrames++
            val now = SystemClock.elapsedRealtime()
            if (statsWindowStartMs == 0L) {
                statsWindowStartMs = now
                statsWindowFrames = decodedFrames
            } else if (now - statsWindowStartMs >= 2000L) {
                val elapsedMs = now - statsWindowStartMs
                val fps = (decodedFrames - statsWindowFrames) * 1000.0 / elapsedMs
                onStatus(String.format(Locale.US, "Receiving video · %.1f decoded FPS · %d drops", fps, droppedFrames.get()))
                statsWindowStartMs = now
                statsWindowFrames = decodedFrames
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        handler.post { releaseDecoder() }
        thread.quitSafely()
    }

    private fun releaseDecoder() {
        runCatching { decoder?.stop() }
        runCatching { decoder?.release() }
        decoder = null
        width = 0
        height = 0
        waitingForKeyFrame = true
        requireKeyFrame.set(true)
    }

    private fun findNal(data: ByteArray, nalType: Int): ByteArray? {
        val starts = ArrayList<Pair<Int, Int>>()
        var i = 0
        while (i + 3 < data.size) {
            val prefix = when {
                data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                    data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> 4
                data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                    data[i + 2] == 1.toByte() -> 3
                else -> 0
            }
            if (prefix != 0) {
                starts.add(i to prefix)
                i += prefix
            } else i++
        }
        for (index in starts.indices) {
            val (start, prefix) = starts[index]
            val nalStart = start + prefix
            val end = if (index + 1 < starts.size) starts[index + 1].first else data.size
            if (nalStart < end && (data[nalStart].toInt() and 0x1f) == nalType) {
                return data.copyOfRange(start, end)
            }
        }
        return null
    }

    companion object { private const val TAG = "B-Link" }
}
