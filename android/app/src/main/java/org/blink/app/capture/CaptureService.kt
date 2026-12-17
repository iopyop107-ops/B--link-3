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
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.graphics.drawable.Icon
import android.util.Log
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import org.blink.app.MainActivity
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** Captures Android display frames, encodes H.264, and optionally streams over authenticated BLP. */
class CaptureService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var codecThread: HandlerThread? = null
    @Volatile private var codecHandler: Handler? = null
    private var sink: EncodedFrameSink? = null
    private val stopping = AtomicBoolean(false)
    private val finalized = AtomicBoolean(false)
    private var encodedFrames = 0L

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCapture()
                return START_NOT_STICKY
            }
            ACTION_START -> startCapture(intent)
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startCapture(intent: Intent) {
        if (encoder != null) return
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        @Suppress("DEPRECATION")
        val resultData = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultCode != Activity.RESULT_OK || resultData == null) {
            stopSelf()
            return
        }

        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, resultData)
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
            val width = (metrics.widthPixels and -2).coerceAtLeast(2)
            val height = (metrics.heightPixels and -2).coerceAtLeast(2)
            val density = metrics.densityDpi

            val receiverHost = intent.getStringExtra(EXTRA_RECEIVER_HOST)?.trim().orEmpty()
            val receiverPort = intent.getIntExtra(EXTRA_RECEIVER_PORT, 0)
            val pairingCode = intent.getStringExtra(EXTRA_PAIRING_CODE).orEmpty()
            intent.removeExtra(EXTRA_PAIRING_CODE)
            if (receiverHost.isEmpty() && receiverPort == 0 && pairingCode.isEmpty()) {
                sink = PrivateH264FileSink(this)
            } else {
                require(receiverHost.isNotEmpty() && receiverPort in 1..65535 && pairingCode.isNotEmpty()) {
                    "To stream, enter receiver IP, UDP port and the 20-character pairing code; otherwise leave all three blank."
                }
                val streamingSink = NativeBLinkVideoSink(receiverHost, receiverPort, pairingCode)
                sink = streamingSink
                streamingSink.awaitConnected(5, java.util.concurrent.TimeUnit.SECONDS)
            }
            codecThread = HandlerThread("BLink-H264-encoder").also { it.start() }
            val callbackHandler = Handler(codecThread!!.looper)
            codecHandler = callbackHandler
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, (width * height * 3).coerceIn(1_000_000, 8_000_000))
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_LATENCY, 1)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                setCallback(object : MediaCodec.Callback() {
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
                                } finally { bytes.fill(0) }
                            }
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                // MediaCodec callbacks and stop/release are serialized on
                                // the same HandlerThread to avoid racing a live callback.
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
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                inputSurface = createInputSurface()
                start()
            }

            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopCapture() }
            }, Handler(mainLooper))
            virtualDisplay = projection?.createVirtualDisplay(
                "B-Link screen capture", width, height, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface, null, null
            )
            if (virtualDisplay == null) throw IllegalStateException("Could not create virtual display")
        } catch (error: Exception) {
            Log.e("B-Link", "Could not start screen capture", error)
            stopCapture()
        }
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
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
        encoder = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        runCatching { projection?.stop() }
        projection = null
        sink?.close()
        sink = null
        codecHandler = null
        codecThread?.quitSafely()
        codecThread = null
        Log.i("B-Link", "Capture stopped; encoded frames=$encodedFrames")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "B-Link screen capture", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID)
        else Notification.Builder(this)
        return builder.setContentTitle("B-Link is capturing the screen")
            .setContentText("B-Link screen capture is active. Stop from this notification.")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_media_pause), "Stop", stopIntent).build())
            .build()
    }

    override fun onDestroy() {
        if (!stopping.get()) stopCapture()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "org.blink.app.action.START_CAPTURE"
        const val ACTION_STOP = "org.blink.app.action.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_RECEIVER_HOST = "receiver_host"
        const val EXTRA_RECEIVER_PORT = "receiver_port"
        const val EXTRA_PAIRING_CODE = "pairing_code"
        private const val CHANNEL_ID = "blink_capture"
        private const val NOTIFICATION_ID = 4201
    }
}
