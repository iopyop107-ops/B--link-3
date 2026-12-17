package org.blink.app.capture

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Encrypted, best-effort H.264 sender. A single bounded worker keeps UDP/JNI work
 * off MediaCodec's callback thread. On queue overflow it drops dependent frames
 * until the next keyframe and resends the cached codec configuration first.
 */
internal class NativeBLinkVideoSink(
    host: String,
    port: Int,
    pairingCode: String
) : EncodedFrameSink {
    private val transport = NativeVideoTransport()
    private val queue = ArrayBlockingQueue<Runnable>(12)
    private val executor = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, queue) { runnable ->
        Thread(runnable, "B-Link-secure-video").apply { isDaemon = true }
    }
    private val connected = CountDownLatch(1)
    private val connectionError = AtomicReference<Throwable?>(null)
    @Volatile private var handle = 0L
    private val nativeStateLock = Any()
    private var width = 0
    private var height = 0
    private var codecConfig: ByteArray? = null
    private var waitForKeyFrame = false
    private var frameCount = 0L
    @Volatile private var closed = false

    private class WipingByteArrayOutputStream : ByteArrayOutputStream() {
        fun wipe() { buf.fill(0); reset() }
    }

    /** Owns short-lived encoded buffers and wipes them whether run or discarded. */
    private class SensitiveTask(
        private val buffers: List<ByteArray>,
        private val action: () -> Unit
    ) : Runnable {
        private val consumed = java.util.concurrent.atomic.AtomicBoolean(false)

        override fun run() {
            if (!consumed.compareAndSet(false, true)) return
            try { action() } finally { wipeBuffers() }
        }

        fun cancel() {
            if (consumed.compareAndSet(false, true)) wipeBuffers()
        }

        private fun wipeBuffers() {
            buffers.forEach { it.fill(0) }
        }
    }

    init {
        executor.execute {
            try {
                val newHandle = transport.nativeConnect(host, port, pairingCode)
                check(newHandle != 0L) { "Native secure connection returned an invalid handle" }
                // close() may be requested while nativeConnect() is waiting for the
                // receiver's handshake response. Never publish a late handle after
                // shutdown; close it on this same serialized worker instead.
                synchronized(nativeStateLock) {
                    if (closed) {
                        transport.nativeClose(newHandle)
                    } else {
                        handle = newHandle
                    }
                }
            } catch (error: Throwable) {
                connectionError.set(error)
            } finally {
                connected.countDown()
            }
        }
    }

    fun awaitConnected(timeout: Long, unit: TimeUnit) {
        check(connected.await(timeout, unit)) { "Timed out while pairing with the B-Link receiver" }
        connectionError.get()?.let { throw IllegalStateException("Could not establish encrypted B-Link session", it) }
        check(handle != 0L) { "Encrypted B-Link session is unavailable" }
    }

    @Synchronized
    override fun onFormat(format: MediaFormat) {
        if (closed || handle == 0L) return
        width = format.getInteger(MediaFormat.KEY_WIDTH)
        height = format.getInteger(MediaFormat.KEY_HEIGHT)
        val config = WipingByteArrayOutputStream()
        try {
            appendCsd(config, format.getByteBuffer("csd-0"))
            appendCsd(config, format.getByteBuffer("csd-1"))
            if (config.size() == 0) {
                Log.e(TAG, "Encoder supplied no AVC codec-specific data; stream cannot be decoded yet")
                return
            }
            val configBytes = config.toByteArray()
            try {
                codecConfig?.fill(0)
                codecConfig = configBytes.copyOf()
                val formatWidth = width
                val formatHeight = height
                val formatConfig = configBytes.copyOf()
                queueOrRecover(SensitiveTask(listOf(formatConfig)) {
                    if (!transport.nativeSetFormat(handle, formatWidth, formatHeight, formatConfig)) {
                        Log.e(TAG, "Failed to send encrypted H.264 codec configuration")
                        synchronized(this) { waitForKeyFrame = true }
                    }
                }, isKeyFrame = false, includeConfig = false)
            } finally { configBytes.fill(0) }
        } finally { config.wipe() }
    }

    @Synchronized
    override fun onFrame(data: ByteArray, presentationTimeUs: Long, flags: Int) {
        if (closed || handle == 0L || data.isEmpty()) return
        if ((flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
            // The encoder may repeat codec configuration in-band. Keep it as config,
            // not as a timed picture, and normalize it through the format callback.
            val copy = data.copyOf()
            codecConfig?.fill(0)
            codecConfig = copy.copyOf()
            val formatWidth = width
            val formatHeight = height
            queueOrRecover(SensitiveTask(listOf(copy)) {
                if (!transport.nativeSetFormat(handle, formatWidth, formatHeight, copy)) {
                    Log.e(TAG, "Failed to send in-band AVC codec configuration")
                    synchronized(this) { waitForKeyFrame = true }
                }
            }, isKeyFrame = false, includeConfig = false)
            return
        }
        if (codecConfig == null) {
            Log.e(TAG, "Dropping H.264 picture because encoder codec configuration is not available")
            return
        }
        val keyFrame = (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
        if (waitForKeyFrame && !keyFrame) return
        val frame = data.copyOf()
        queueOrRecover(SensitiveTask(listOf(frame)) {
            if (!transport.nativeSendFrame(handle, frame, presentationTimeUs, keyFrame)) {
                Log.w(TAG, "Encrypted video datagram send failed at frame $frameCount")
                synchronized(this) { waitForKeyFrame = true }
            } else {
                frameCount++
            }
        }, isKeyFrame = keyFrame, includeConfig = true)
    }

    /** Call after MediaCodec has stopped, so no more callbacks can arrive. */
    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        clearQueuedTasks() // discard stale queued pictures and wipe their owned buffers
        codecConfig?.fill(0)
        codecConfig = null
        synchronized(nativeStateLock) {
            // Keep nativeClose on the same single worker as connect/send. Calling it
            // concurrently could delete a NativeSender while another JNI call uses it.
            runCatching {
                executor.execute {
                    val current = handle
                    handle = 0L
                    if (current != 0L) transport.nativeClose(current)
                }
            }.onFailure { error ->
                Log.e(TAG, "Could not queue native sender shutdown", error)
            }
            closed = true
        }
        executor.shutdown()
        // Do not use shutdownNow(): it can remove the queued nativeClose task if a
        // connect/send call is still in progress, leaking the native session handle.
        val terminated = runCatching { executor.awaitTermination(8, TimeUnit.SECONDS) }.getOrDefault(false)
        if (!terminated) {
            Log.w(TAG, "Native sender is still completing orderly shutdown; cleanup remains queued")
        }
        Log.i(TAG, "Encrypted video sink closed; sent frames=$frameCount")
    }

    private fun queueOrRecover(task: SensitiveTask, isKeyFrame: Boolean, includeConfig: Boolean) {
        if (closed) { task.cancel(); return }
        if (waitForKeyFrame && !isKeyFrame) { task.cancel(); return }

        val recovering = waitForKeyFrame && isKeyFrame && includeConfig
        if (recovering && !queueCodecConfig("before keyframe")) {
            // The queue may still contain stale dependent pictures. Wipe them and
            // retry configuration once before giving up on this IDR.
            clearQueuedTasks()
            waitForKeyFrame = true
            if (closed || !queueCodecConfig("after clearing stale frames")) {
                task.cancel()
                return
            }
        }

        if (executeSensitive(task)) {
            if (isKeyFrame) waitForKeyFrame = false
            return
        }

        // The bounded queue is full. Drop queued dependent pictures, wiping their
        // buffers, then retry only a keyframe with codec configuration.
        clearQueuedTasks()
        waitForKeyFrame = true
        if (!isKeyFrame || !includeConfig || closed) {
            task.cancel()
            return
        }
        if (!queueCodecConfig("after queue overflow") || !executeSensitive(task)) {
            task.cancel()
            clearQueuedTasks()
            waitForKeyFrame = true
            return
        }
        waitForKeyFrame = false
    }

    private fun queueCodecConfig(context: String): Boolean {
        val config = codecConfig?.copyOf() ?: return false
        val formatWidth = width
        val formatHeight = height
        if (formatWidth <= 0 || formatHeight <= 0) {
            config.fill(0)
            return false
        }
        val restore = SensitiveTask(listOf(config)) {
            if (!transport.nativeSetFormat(handle, formatWidth, formatHeight, config))
                Log.e(TAG, "Could not restore codec configuration $context")
        }
        return executeSensitive(restore)
    }

    private fun executeSensitive(task: SensitiveTask): Boolean {
        return try {
            executor.execute(task)
            true
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            task.cancel()
            false
        }
    }

    private fun clearQueuedTasks() {
        while (true) {
            val queued = queue.poll() ?: break
            (queued as? SensitiveTask)?.cancel()
        }
    }

    private fun appendCsd(out: WipingByteArrayOutputStream, source: ByteBuffer?) {
        if (source == null) return
        val buffer = source.duplicate()
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        if (bytes.isEmpty()) return
        try {
            val hasStartCode = bytes.size >= 3 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() &&
                (bytes[2] == 1.toByte() || (bytes.size >= 4 && bytes[2] == 0.toByte() && bytes[3] == 1.toByte()))
            if (!hasStartCode) out.write(byteArrayOf(0, 0, 0, 1))
            out.write(bytes)
        } finally { bytes.fill(0) }
    }

    companion object { private const val TAG = "B-Link" }
}
