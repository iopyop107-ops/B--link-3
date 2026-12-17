package org.blink.app.capture

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.graphics.drawable.Icon
import android.util.Log
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.os.PowerManager
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import org.blink.app.MainActivity
import org.blink.app.RemoteControlAccessibilityService
import java.nio.ByteBuffer
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Captures Android display frames, encodes H.264, and optionally streams over authenticated BLP. */
class CaptureService : Service() {
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var codecThread: HandlerThread? = null
    @Volatile private var codecHandler: Handler? = null
    private var sink: EncodedFrameSink? = null
    private var setupThread: HandlerThread? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val starting = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private val finalized = AtomicBoolean(false)
    private var encodedFrames = 0L
    private var encodeWindowStartMs = 0L
    private var encodeWindowFrames = 0L
    private var encodeWindowBytes = 0L
    private var adaptiveBitrateController: AdaptiveBitrateController? = null
    private var currentEncoderBitrate = 0
    @Volatile private var pendingStartIntent: Intent? = null
    private val lifecycleLock = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var displayManager: DisplayManager? = null
    private var displayListenerRegistered = false
    private var lastDisplayWidth = 0
    private var lastDisplayHeight = 0
    private var lastDisplayDensity = 0
    private var captureWidth = 0
    private var captureHeight = 0
    private val displayResizeTask = Runnable { resizeCaptureForCurrentDisplay() }
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == android.view.Display.DEFAULT_DISPLAY) {
                mainHandler.removeCallbacks(displayResizeTask)
                mainHandler.postDelayed(displayResizeTask, 300L)
            }
        }
    }
    private var qualityProfile = VideoQualityProfile.BALANCED
    private var audioStreamEnabled = false
    private var audioStreamBitrate = AudioStreamProfile.BALANCED.bitrate
    private var audioEnhancementEnabled = true
    private var recordingEnabled = false
    @Volatile private var audioStreamer: AudioPlaybackStreamer? = null
    @Volatile private var remoteControlEnabled = false
    private var remoteControlThread: HandlerThread? = null
    private var remoteControlHandler: Handler? = null
    @Volatile private var controlWarningShown = false
    private var controlWasAllowed = false
    private val pollRemoteControl = object : Runnable {
        override fun run() {
            val remoteStillAllowed = getSharedPreferences(REMOTE_PREFS, MODE_PRIVATE)
                .getBoolean(REMOTE_PREF_KEY, false)
            val allowed = remoteControlEnabled && remoteStillAllowed
            if (!allowed && controlWasAllowed) {
                RemoteControlAccessibilityService.cancelPendingGesture()
            }
            controlWasAllowed = allowed

            val streaming = sink as? NativeBLinkVideoSink
            // Drain a small bounded batch each tick. This preserves order while
            // allowing 60 Hz mouse movement and keyboard down/up pairs without
            // leaving stale pointer movement queued behind a burst of key events.
            var drained = 0
            while (drained < 8) {
                val command = streaming?.pollControl() ?: break
                drained++
                try {
                    if (allowed && RemoteControlAccessibilityService.isAvailable()) {
                        val touch = RemoteTouchProtocol.decode(command)
                        if (touch != null) {
                            RemoteControlAccessibilityService.dispatchNormalizedTouch(touch)
                        } else {
                            val keyboard = RemoteKeyboardProtocol.decode(command)
                            if (keyboard != null) RemoteControlAccessibilityService.dispatchKeyboard(keyboard)
                        }
                    } else if (allowed && !controlWarningShown) {
                        controlWarningShown = true
                        RemoteControlAccessibilityService.cancelPendingGesture()
                        publishStatus("وصل طلب تحكم، لكن خدمة إمكانية الوصول في B-Link غير مفعّلة على هذا الهاتف.")
                    }
                } finally { command.fill(0) }
            }
            remoteControlHandler?.postDelayed(this, 20L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                synchronized(lifecycleLock) { pendingStartIntent = null }
                stopCapture()
                return START_NOT_STICKY
            }
            ACTION_START -> startCapture(intent)
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startCapture(intent: Intent) {
        synchronized(lifecycleLock) {
            if (stopping.get() || finalized.get()) {
                // Do not silently drop a fresh user request while the previous
                // encoder is draining its final access unit.
                pendingStartIntent = Intent(intent)
                return
            }
            if (encoder != null || !starting.compareAndSet(false, true)) return
        }
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        @Suppress("DEPRECATION")
        val resultData = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultCode != Activity.RESULT_OK || resultData == null) {
            starting.set(false)
            isActive = false
            publishStatus("رفض B-Link بدء الجلسة لأن تصريح مشاركة الشاشة غير صالح أو مفقود. أعد طلب الإذن من التطبيق.")
            stopSelf()
            return
        }

        try {
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isActive = true
            acquireCaptureWakeLock()
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, resultData)
            val activeProjection = projection ?: throw IllegalStateException("تعذر تهيئة جلسة مشاركة الشاشة")
            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    mainHandler.post {
                        if (!stopping.get() && !finalized.get()) {
                            publishStatus("أوقف Android مشاركة الشاشة. جارٍ إنهاء جلسة B-Link بأمان…")
                            stopCapture()
                        }
                    }
                }
            }
            projectionCallback = callback
            activeProjection.registerCallback(callback, mainHandler)
            val metrics = currentDisplayMetrics()
            lastDisplayWidth = metrics.widthPixels
            lastDisplayHeight = metrics.heightPixels
            lastDisplayDensity = metrics.densityDpi
            registerDisplayListener()
            qualityProfile = VideoQualityProfile.fromName(intent.getStringExtra(EXTRA_QUALITY_PROFILE))
            remoteControlEnabled = intent.getBooleanExtra(EXTRA_REMOTE_CONTROL_ENABLED, false)
            audioStreamEnabled = intent.getBooleanExtra(EXTRA_AUDIO_STREAM_ENABLED, false)
            audioStreamBitrate = intent.getIntExtra(EXTRA_AUDIO_STREAM_BITRATE, AudioStreamProfile.BALANCED.bitrate)
                .coerceIn(48_000, 256_000)
            audioEnhancementEnabled = intent.getBooleanExtra(EXTRA_AUDIO_ENHANCEMENT_ENABLED, true)
            recordingEnabled = intent.getBooleanExtra(EXTRA_RECORD_ENABLED, false)
            val dimensions = qualityProfile.dimensions(metrics.widthPixels, metrics.heightPixels)
            val width = dimensions.width
            val height = dimensions.height
            val density = metrics.densityDpi

            val receiverHost = intent.getStringExtra(EXTRA_RECEIVER_HOST)?.trim().orEmpty()
            val receiverPort = intent.getIntExtra(EXTRA_RECEIVER_PORT, 0)
            val pairingCode = intent.getStringExtra(EXTRA_PAIRING_CODE).orEmpty()
            intent.removeExtra(EXTRA_PAIRING_CODE)
            if (receiverHost.isEmpty() && receiverPort == 0 && pairingCode.isEmpty()) {
                require(recordingEnabled) { "فعّل تسجيل MP4 أو أدخل بيانات الهاتف المستقبل لبدء البث." }
                val recorder = RecordingMuxerSink(this)
                sink = CompositeEncodedFrameSink(null, recorder)
                publishStatus("جارٍ بدء تسجيل MP4 محلياً.")
                startEncoder(width, height, density)
            } else {
                require(receiverHost.isNotEmpty() && receiverPort in 1..65535 && pairingCode.isNotEmpty()) {
                    "To stream, scan a valid B-Link QR code or enter receiver IP, UDP port and the 20-character pairing code; otherwise leave all three blank."
                }
                val streamingSink = NativeBLinkVideoSink(receiverHost, receiverPort, pairingCode) {
                    requestSyncFrame("transport recovery")
                }
                val recorder = if (recordingEnabled) RecordingMuxerSink(this) else null
                sink = CompositeEncodedFrameSink(streamingSink, recorder)
                publishStatus(if (recordingEnabled) "جارٍ إنشاء الاتصال المشفّر وتهيئة تسجيل MP4…" else "جارٍ إنشاء اتصال مشفّر مع مستقبل B-Link…")

                // Pairing waits on a worker, never on the Android service/main thread.
                val worker = HandlerThread("BLink-Connection-Setup").also { it.start() }
                setupThread = worker
                val setupHandler = Handler(worker.looper)
                val posted = setupHandler.post {
                    val connection = runCatching {
                        streamingSink.awaitConnected(55, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    mainHandler.post mainThread@{
                        setupThread?.quitSafely()
                        setupThread = null
                        if (stopping.get() || finalized.get()) return@mainThread
                        connection.onSuccess {
                            publishStatus("تم إنشاء الاتصال المشفّر. جارٍ بدء الفيديو والصوت…")
                            if (remoteControlEnabled) startRemoteControlPolling()
                            if (audioStreamEnabled && projection != null) {
                                audioStreamer = AudioPlaybackStreamer(projection!!, streamingSink, audioStreamBitrate, audioEnhancementEnabled) { message ->
                                    publishStatus(message)
                                }
                            }
                            startEncoder(width, height, density)
                        }.onFailure { error ->
                            publishStatus("فشل الاتصال الآمن: ${error.message ?: "خطأ غير معروف"}")
                            stopCapture()
                        }
                    }
                }
                if (!posted) throw IllegalStateException("Could not start the B-Link connection worker")
            }
        } catch (error: Exception) {
            publishStatus("تعذر بدء مشاركة الشاشة: ${error.message ?: "خطأ غير معروف"}")
            Log.e("B-Link", "Could not start screen capture", error)
            stopCapture()
        }
    }

    private data class EncoderSelection(
        val width: Int,
        val height: Int,
        val fps: Int,
        val codec: MediaCodecInfo
    )

    private fun selectEncoder(width: Int, height: Int): EncoderSelection? {
        // Query each device codec's alignment. Some hardware accepts only 16x16
        // aligned dimensions; checking only even sizes caused avoidable fallbacks.
        val encoders = avcEncoders()
        for (fps in qualityProfile.frameRateCandidates()) {
            for (candidate in qualityProfile.resolutionCandidates(width, height)) {
                val supported = encoders.mapNotNull { info -> runCatching {
                    val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities
                    val wa = caps.widthAlignment.coerceAtLeast(1)
                    val ha = caps.heightAlignment.coerceAtLeast(1)
                    val alignedWidth = (candidate.width / wa) * wa
                    val alignedHeight = (candidate.height / ha) * ha
                    if (alignedWidth < 2 || alignedHeight < 2 ||
                        !caps.areSizeAndRateSupported(alignedWidth, alignedHeight, fps.toDouble())) null
                    else EncoderSelection(alignedWidth, alignedHeight, fps, info)
                }.getOrNull() }
                val hardware = if (Build.VERSION.SDK_INT >= 29) {
                    supported.firstOrNull { runCatching { it.codec.isHardwareAccelerated }.getOrDefault(false) }
                } else null
                (hardware ?: supported.firstOrNull())?.let { return it }
            }
        }
        return null
    }

    private fun startEncoder(width: Int, height: Int, density: Int) {
        if (stopping.get() || finalized.get()) return
        try {
            codecThread = HandlerThread("BLink-H264-encoder").also { it.start() }
            val callbackHandler = Handler(codecThread!!.looper)
            codecHandler = callbackHandler
            val selection = selectEncoder(width, height)
                ?: throw IllegalStateException("No compatible AVC encoder mode found, even after reducing resolution and frame rate")
            val (createdEncoder, createdSurface) = createConfiguredEncoder(selection, callbackHandler)
            encoder = createdEncoder
            inputSurface = createdSurface
            captureWidth = selection.width
            captureHeight = selection.height
            currentEncoderBitrate = qualityProfile.initialBitrate(selection.width, selection.height, selection.fps)
            adaptiveBitrateController = if (sink is NativeBLinkVideoSink) {
                AdaptiveBitrateController(currentEncoderBitrate, qualityProfile.bitrateCeiling, qualityProfile.bitrateFloor)
            } else null
            virtualDisplay = projection?.createVirtualDisplay(
                "B-Link screen capture", selection.width, selection.height, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                createdSurface, null, null
            )
            if (virtualDisplay == null) throw IllegalStateException("Could not create virtual display")
            val encoderKind = if (Build.VERSION.SDK_INT >= 29 && selection.codec.isHardwareAccelerated) "عتاد" else "برمجي/متوافق"
            publishStatus("بدأ التقاط الشاشة · ${selection.width}×${selection.height} · ${selection.fps} إطار/ث · ترميز $encoderKind · ${qualityProfile.title}")
        } catch (error: Exception) {
            publishStatus("فشل إعداد الفيديو: ${error.message ?: "خطأ غير معروف"}")
            Log.e("B-Link", "Could not start H.264 encoder", error)
            stopCapture()
        }
    }

    private fun createConfiguredEncoder(
        selection: EncoderSelection,
        callbackHandler: Handler
    ): Pair<MediaCodec, Surface> {
        val targetBitrate = qualityProfile.initialBitrate(selection.width, selection.height, selection.fps)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, selection.width, selection.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, selection.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_LATENCY, 1)
            if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        val createdEncoder = MediaCodec.createByCodecName(selection.codec.name)
        try {
            createdEncoder.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

                override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    try {
                        val buffer: ByteBuffer? = codec.getOutputBuffer(index)
                        if (buffer != null && info.size > 0) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val bytes = ByteArray(info.size)
                            buffer.get(bytes)
                            try {
                                sink?.onFrame(bytes, info.presentationTimeUs, info.flags)
                                encodedFrames++
                                recordEncodedFrame(bytes.size)
                            } finally { bytes.fill(0) }
                        }
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            callbackHandler.post { finalizeCapture() }
                        }
                    } catch (error: Exception) {
                        Log.e("B-Link", "Failed to consume H.264 output", error)
                        stopCapture()
                    } finally {
                        runCatching { codec.releaseOutputBuffer(index, false) }
                    }
                }

                override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                    sink?.onFormat(format)
                }

                override fun onError(codec: MediaCodec, error: MediaCodec.CodecException) {
                    Log.e("B-Link", "H.264 encoder failed", error)
                    stopCapture()
                }
            }, callbackHandler)
            createdEncoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = createdEncoder.createInputSurface()
            createdEncoder.start()
            return createdEncoder to surface
        } catch (error: Exception) {
            runCatching { createdEncoder.stop() }
            runCatching { createdEncoder.release() }
            throw error
        }
    }

    private fun currentDisplayMetrics(): DisplayMetrics {
        val metrics = DisplayMetrics()
        val manager = getSystemService(WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = manager.maximumWindowMetrics.bounds
            metrics.widthPixels = bounds.width()
            metrics.heightPixels = bounds.height()
            metrics.densityDpi = resources.displayMetrics.densityDpi
        } else {
            @Suppress("DEPRECATION")
            manager.defaultDisplay.getRealMetrics(metrics)
        }
        return metrics
    }

    private fun registerDisplayListener() {
        if (displayListenerRegistered) return
        displayManager = getSystemService(DISPLAY_SERVICE) as DisplayManager
        displayManager?.registerDisplayListener(displayListener, mainHandler)
        displayListenerRegistered = true
    }

    private fun unregisterDisplayListener() {
        if (!displayListenerRegistered) return
        runCatching { displayManager?.unregisterDisplayListener(displayListener) }
        displayListenerRegistered = false
        displayManager = null
        mainHandler.removeCallbacks(displayResizeTask)
    }

    private fun resizeCaptureForCurrentDisplay() {
        if (!isActive || stopping.get() || finalized.get()) return
        val metrics = runCatching { currentDisplayMetrics() }.getOrNull() ?: return
        if (metrics.widthPixels < 2 || metrics.heightPixels < 2) return
        if (metrics.widthPixels == lastDisplayWidth && metrics.heightPixels == lastDisplayHeight &&
            metrics.densityDpi == lastDisplayDensity) return

        val target = qualityProfile.dimensions(metrics.widthPixels, metrics.heightPixels)
        val handler = codecHandler ?: return
        if (!handler.post {
                if (stopping.get() || finalized.get()) return@post
                val oldEncoder = encoder ?: return@post
                val oldSurface = inputSurface ?: return@post
                var replacementEncoder: MediaCodec? = null
                var replacementSurface: Surface? = null
                try {
                    val selection = selectEncoder(target.width, target.height)
                        ?: throw IllegalStateException("لا يوجد نمط ترميز متوافق مع أبعاد الشاشة الجديدة")
                    val replacement = createConfiguredEncoder(selection, handler)
                    replacementEncoder = replacement.first
                    replacementSurface = replacement.second
                    val activeDisplay = virtualDisplay ?: throw IllegalStateException("VirtualDisplay is not active")
                    // Reuse the existing MediaProjection VirtualDisplay. Android 14+
                    // restricts creating additional virtual displays for one token.
                    activeDisplay.resize(selection.width, selection.height, metrics.densityDpi)
                    activeDisplay.surface = replacement.second
                    encoder = replacement.first
                    inputSurface = replacement.second
                    captureWidth = selection.width
                    captureHeight = selection.height
                    lastDisplayWidth = metrics.widthPixels
                    lastDisplayHeight = metrics.heightPixels
                    lastDisplayDensity = metrics.densityDpi
                    currentEncoderBitrate = qualityProfile.initialBitrate(selection.width, selection.height, selection.fps)
                    adaptiveBitrateController = if (sink is NativeBLinkVideoSink) {
                        AdaptiveBitrateController(currentEncoderBitrate, qualityProfile.bitrateCeiling, qualityProfile.bitrateFloor)
                    } else null
                    replacementEncoder = null
                    replacementSurface = null
                    runCatching { oldEncoder.stop() }
                    runCatching { oldEncoder.release() }
                    runCatching { oldSurface.release() }
                    requestSyncFrame("display orientation/size changed")
                    publishStatus("تم تحديث أبعاد البث بعد تغيير اتجاه الشاشة · ${selection.width}×${selection.height}")
                } catch (error: Exception) {
                    runCatching { replacementEncoder?.stop() }
                    runCatching { replacementEncoder?.release() }
                    runCatching { replacementSurface?.release() }
                    Log.w("B-Link", "Could not resize capture encoder; keeping the active stream", error)
                    publishStatus("تغيّر اتجاه الشاشة، لكن تعذر إعادة ضبط الترميز: ${error.message ?: "خطأ غير معروف"}. أعد بدء البث إن استمرت المشكلة.")
                }
            }) {
            Log.w("B-Link", "Could not schedule display resize")
        }
    }

    private fun acquireCaptureWakeLock() {
        if (wakeLock?.isHeld == true) return
        val power = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:BLinkCapture").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseCaptureWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    private fun avcEncoders(): List<MediaCodecInfo> = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { info -> info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } }
    }.getOrDefault(emptyList())

    private fun startRemoteControlPolling() {
        if (!remoteControlEnabled || remoteControlThread != null) return
        RemoteControlAccessibilityService.resetControlSequence()
        controlWarningShown = false
        controlWasAllowed = getSharedPreferences(REMOTE_PREFS, MODE_PRIVATE)
            .getBoolean(REMOTE_PREF_KEY, false) && remoteControlEnabled
        if (!RemoteControlAccessibilityService.isAvailable()) {
            publishStatus("الفيديو جاهز. فعّل B-Link من إعدادات إمكانية الوصول في هاتف المصدر للسماح بالتحكم باللمس.")
        }
        val thread = HandlerThread("B-Link-Remote-Control").also { it.start() }
        remoteControlThread = thread
        remoteControlHandler = Handler(thread.looper).also { it.post(pollRemoteControl) }
    }

    private fun stopRemoteControlPolling() {
        remoteControlHandler?.removeCallbacksAndMessages(null)
        if (controlWasAllowed) RemoteControlAccessibilityService.cancelPendingGesture()
        controlWasAllowed = false
        remoteControlHandler = null
        remoteControlThread?.quitSafely()
        remoteControlThread = null
        remoteControlEnabled = false
    }

    /** Ask MediaCodec for an IDR immediately when transport recovery starts. */
    private fun requestSyncFrame(reason: String) {
        val handler = codecHandler ?: return // The sink is created before the encoder.
        if (!handler.post {
                val activeEncoder = encoder ?: return@post
                try {
                    val parameters = Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                    }
                    activeEncoder.setParameters(parameters)
                    Log.i("B-Link", "Requested H.264 keyframe: $reason")
                } catch (error: Exception) {
                    Log.w("B-Link", "Encoder rejected an immediate keyframe request: $reason", error)
                }
            }) {
            Log.w("B-Link", "Could not schedule an immediate keyframe request: $reason")
        }
    }

    private fun recordEncodedFrame(byteCount: Int) {
        val now = SystemClock.elapsedRealtime()
        if (encodeWindowStartMs == 0L) encodeWindowStartMs = now
        encodeWindowFrames++
        encodeWindowBytes += byteCount.toLong()
        val elapsedMs = now - encodeWindowStartMs
        if (elapsedMs < 2000L) return

        val fps = encodeWindowFrames * 1000.0 / elapsedMs
        val mbps = encodeWindowBytes * 8.0 / elapsedMs / 1000.0
        val transport = sink as? NativeBLinkVideoSink
        val snapshot = transport?.snapshot()
        val controller = adaptiveBitrateController
        var adaptation = ""
        if (snapshot != null && controller != null) {
            val decision = controller.update(snapshot, now)
            if (decision.changed || decision.requestKeyFrame) {
                val previousBitrate = currentEncoderBitrate
                try {
                    val parameters = Bundle().apply {
                        if (decision.changed) putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, decision.bitrate)
                        if (decision.requestKeyFrame) putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                    }
                    encoder?.setParameters(parameters)
                    currentEncoderBitrate = decision.bitrate
                } catch (error: Exception) {
                    controller.onApplyFailed(decision.bitrate, previousBitrate)
                    Log.w("B-Link", "Adaptive encoder update rejected; keeping $previousBitrate bps", error)
                }
            }
            adaptation = String.format(
                Locale.US,
                " · target %d kbps · queue %d/%d · sent %d · dropped %d · errors %d",
                currentEncoderBitrate / 1000,
                snapshot.queueDepth,
                snapshot.queueCapacity,
                snapshot.sentFrames,
                snapshot.droppedFrames,
                snapshot.sendFailures
            ) + if (snapshot.reconnectCount > 0) " · إعادات اتصال ناجحة ${snapshot.reconnectCount}" else ""
            if (decision.reason != "stable") Log.i("B-Link", "Adaptive bitrate: ${decision.reason}; target=${decision.bitrate}")
        } else if (currentEncoderBitrate > 0) {
            adaptation = " · ${currentEncoderBitrate / 1000} kbps · local capture"
        }
        publishStatus(String.format(Locale.US, "الترميز: %.1f إطار/ث · %.2f ميغابت/ث%s", fps, mbps, adaptation))
        encodeWindowStartMs = now
        encodeWindowFrames = 0L
        encodeWindowBytes = 0L
    }

    private fun publishStatus(message: String) {
        Log.i("B-Link", message)
        lastStatus = message
        sendBroadcast(
            Intent(ACTION_STATUS)
                .setPackage(packageName)
                .putExtra(EXTRA_STATUS, message)
                .putExtra(EXTRA_IS_ACTIVE, isActive)
        )
    }

    private fun stopCapture() {
        if (!stopping.compareAndSet(false, true)) return
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        if (encoder == null) {
            finalizeCapture()
            return
        }
        // All MediaCodec calls are serialized on the callback looper. In particular,
        // signalEndOfInputStream must not race output callbacks or a concurrent release.
        val handler = codecHandler
        if (handler == null) {
            finalizeCapture()
            return
        }
        val posted = handler.post {
            runCatching { encoder?.signalEndOfInputStream() }
            // Give MediaCodec time to deliver its final access unit and EOS callback.
            handler.postDelayed({ finalizeCapture() }, 1200)
        }
        if (!posted) {
            codecHandler = null
            finalizeCapture()
        }
    }

    private fun finalizeCapture() {
        val handler = codecHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { finalizeCapture() }
            return
        }
        if (!finalized.compareAndSet(false, true)) return
        setupThread?.let { worker ->
            worker.interrupt()
            worker.quitSafely()
        }
        setupThread = null
        stopRemoteControlPolling()
        unregisterDisplayListener()
        releaseCaptureWakeLock()
        runCatching { audioStreamer?.close() }
        audioStreamer = null
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
        encoder = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        projection?.let { activeProjection ->
            projectionCallback?.let { callback ->
                runCatching { activeProjection.unregisterCallback(callback) }
            }
            runCatching { activeProjection.stop() }
        }
        projectionCallback = null
        projection = null
        val closingSink = sink
        closingSink?.close()
        val completedRecording = (closingSink as? CompositeEncodedFrameSink)?.completedRecordingPath()
        sink = null
        adaptiveBitrateController = null
        currentEncoderBitrate = 0
        codecHandler = null
        codecThread?.quitSafely()
        codecThread = null
        Log.i("B-Link", "Capture stopped; encoded frames=$encodedFrames")
        isActive = false
        publishStatus(when {
            completedRecording != null && File(completedRecording).isFile && File(completedRecording).length() > 0L ->
                "توقفت المشاركة. الإطارات: $encodedFrames · اكتمل حفظ MP4: $completedRecording"
            closingSink is CompositeEncodedFrameSink && closingSink.recordingPath() != null ->
                "توقفت المشاركة، لكن تعذر تأكيد اكتمال ملف MP4. راجع سجل التطبيق قبل مشاركة الملف."
            else -> "توقفت المشاركة. الإطارات المرمّزة: $encodedFrames"
        })
        stopForeground(STOP_FOREGROUND_REMOVE)
        // Deliver lifecycle decisions on the main thread so a near-simultaneous
        // ACTION_START cannot race stopSelf() and disappear during teardown.
        mainHandler.post {
            val restart = synchronized(lifecycleLock) {
                val next = pendingStartIntent
                pendingStartIntent = null
                if (next != null) {
                    stopping.set(false)
                    finalized.set(false)
                    starting.set(false)
                }
                next
            }
            if (restart != null) startCapture(restart) else {
                starting.set(false)
                stopSelf()
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "مشاركة الشاشة في B-Link", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID)
        else Notification.Builder(this)
        return builder.setContentTitle("B-Link يشارك الشاشة")
            .setContentText("جلسة مشاركة الشاشة نشطة. اضغط للعودة إلى التطبيق أو أوقفها من هنا.")
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_media_pause), "إيقاف البث", stopIntent).build())
            .build()
    }

    override fun onDestroy() {
        // A rejected/empty start can be stopped before any capture resource exists.
        // Do not overwrite its useful failure status with a synthetic "stopped" event.
        val ownsCaptureResources = projection != null || encoder != null || sink != null || wakeLock != null
        if (!stopping.get() && ownsCaptureResources) stopCapture()
        unregisterDisplayListener()
        releaseCaptureWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "org.blink.app.action.START_CAPTURE"
        const val ACTION_STOP = "org.blink.app.action.STOP_CAPTURE"
        const val ACTION_STATUS = "org.blink.app.action.CAPTURE_STATUS"
        const val EXTRA_STATUS = "status_message"
        const val EXTRA_IS_ACTIVE = "is_active"
        @Volatile var isActive: Boolean = false
            private set
        @Volatile var lastStatus: String = ""
            private set
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_RECEIVER_HOST = "receiver_host"
        const val EXTRA_RECEIVER_PORT = "receiver_port"
        const val EXTRA_PAIRING_CODE = "pairing_code"
        const val EXTRA_QUALITY_PROFILE = "quality_profile"
        const val EXTRA_REMOTE_CONTROL_ENABLED = "remote_control_enabled"
        const val EXTRA_AUDIO_STREAM_ENABLED = "audio_stream_enabled"
        const val EXTRA_AUDIO_STREAM_BITRATE = "audio_stream_bitrate"
        const val EXTRA_AUDIO_ENHANCEMENT_ENABLED = "audio_enhancement_enabled"
        const val EXTRA_RECORD_ENABLED = "record_mp4_enabled"
        private const val REMOTE_PREFS = "blink_settings"
        private const val REMOTE_PREF_KEY = "remote_control_enabled"
        private const val CHANNEL_ID = "blink_capture"
        private const val NOTIFICATION_ID = 4201
    }
}
