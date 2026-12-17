package org.blink.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.LinearLayout
import android.widget.Button
import android.widget.TextView
import org.blink.app.capture.H264SurfaceDecoder
import org.blink.app.capture.NativeVideoReceiver
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.Collections
import java.util.Locale

/** Android H.264 receiver. Pairing is local-network only; the BLP stream is authenticated and encrypted. */
class ReceiverActivity : Activity(), SurfaceHolder.Callback, NativeVideoReceiver.Listener {
    private lateinit var codeView: TextView
    private lateinit var stateView: TextView
    private lateinit var expiryView: TextView
    private val pairingHandler = Handler(Looper.getMainLooper())
    private var pairingExpiresAt = 0L
    private val pairingExpiryTask = object : Runnable {
        override fun run() {
            val remaining = pairingExpiresAt - SystemClock.elapsedRealtime()
            if (remaining <= 0L) {
                rotatePairingCode(automatic = true)
            } else {
                updateExpiryText(remaining)
                pairingHandler.postDelayed(this, 1000L)
            }
        }
    }
    private lateinit var surfaceView: SurfaceView
    private var receiver: NativeVideoReceiver? = null
    @Volatile private var decoder: H264SurfaceDecoder? = null
    private var pairingCode = ""
    private val codecConfigLock = Any()
    private var lastWidth = 0
    private var lastHeight = 0
    private var lastCodecConfig: ByteArray? = null
    private val port = 47000

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pairingCode = createPairingCode()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 18, 16, 12)
        }
        val title = TextView(this).apply {
            text = "B-Link · Receive screen"
            textSize = 21f
            gravity = Gravity.CENTER
        }
        val address = TextView(this).apply {
            text = "Receiver address: ${localIpv4Addresses().ifEmpty { "find this phone's local IP in Wi-Fi settings" }}\nUDP port: $port"
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 8)
        }
        codeView = TextView(this).apply {
            textSize = 18f
            gravity = Gravity.CENTER
            setTextIsSelectable(true)
            setPadding(0, 8, 0, 8)
        }
        expiryView = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 8)
        }
        val pairingActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val copyCode = Button(this).apply {
            text = "Copy code"
            setOnClickListener {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("B-Link pairing code", pairingCode))
                stateView.text = "Pairing code copied. Share it only with the device you trust."
            }
        }
        val renewCode = Button(this).apply {
            text = "Generate new code"
            setOnClickListener { rotatePairingCode(automatic = false) }
        }
        pairingActions.addView(copyCode)
        pairingActions.addView(renewCode)
        stateView = TextView(this).apply {
            text = "Starting encrypted receiver…"
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 8)
        }
        surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(this)
        root.addView(title)
        root.addView(address)
        root.addView(codeView)
        root.addView(expiryView)
        root.addView(pairingActions)
        root.addView(stateView)
        root.addView(surfaceView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(root)

        startReceiver()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        decoder?.close()
        decoder = H264SurfaceDecoder(holder.surface) { message -> runOnUiThread { stateView.text = message } }
        val cached = synchronized(codecConfigLock) {
            val config = lastCodecConfig?.copyOf()
            if (config != null && lastWidth > 0 && lastHeight > 0) Triple(lastWidth, lastHeight, config) else null
        }
        if (cached != null) {
            try { decoder?.configure(cached.first, cached.second, cached.third) }
            finally { cached.third.fill(0) }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        decoder?.close()
        decoder = null
    }

    override fun onState(state: String) = runOnUiThread {
        stateView.text = when (state) {
            "LISTENING" -> "Waiting for an authenticated sender…"
            "CONNECTED" -> "Secure sender connected. Waiting for video…"
            "DISCONNECTED" -> "Sender disconnected. Waiting for another connection…"
            else -> state
        }
    }

    override fun onVideoConfig(width: Int, height: Int, codecSpecificData: ByteArray) {
        val copy = codecSpecificData.copyOf()
        synchronized(codecConfigLock) {
            lastWidth = width
            lastHeight = height
            lastCodecConfig?.fill(0)
            lastCodecConfig = copy.copyOf()
        }
        // Configure and subsequent frame callbacks are posted to the decoder's
        // single HandlerThread in callback order.
        decoder?.configure(width, height, copy)
        copy.fill(0)
    }

    override fun onVideoFrame(ptsUs: Long, keyFrame: Boolean, data: ByteArray) {
        try { decoder?.queueFrame(ptsUs, keyFrame, data) }
        finally { data.fill(0) }
    }

    override fun onDestroy() {
        pairingHandler.removeCallbacks(pairingExpiryTask)
        receiver?.close()
        receiver = null
        decoder?.close()
        decoder = null
        pairingCode = ""
        synchronized(codecConfigLock) {
            lastCodecConfig?.fill(0)
            lastCodecConfig = null
            lastWidth = 0
            lastHeight = 0
        }
        super.onDestroy()
    }

    private fun startReceiver() {
        try {
            receiver = NativeVideoReceiver(this, port, pairingCode)
            pairingExpiresAt = SystemClock.elapsedRealtime() + PAIRING_LIFETIME_MS
            codeView.text = "Pairing code\n$pairingCode"
            updateExpiryText(PAIRING_LIFETIME_MS)
            pairingHandler.removeCallbacks(pairingExpiryTask)
            pairingHandler.post(pairingExpiryTask)
        } catch (error: Exception) {
            stateView.text = "Receiver could not start: ${error.message}"
            expiryView.text = "Pairing unavailable"
        }
    }

    private fun rotatePairingCode(automatic: Boolean) {
        val newCode = createPairingCode()
        val activeReceiver = receiver
        val rotated = if (activeReceiver == null) false else activeReceiver.rotatePairingCode(newCode)
        if (!rotated) {
            // A failed native rotation must never display a code the receiver does not accept.
            if (activeReceiver != null) {
                // The native receiver may have stopped unexpectedly. Recreate it rather
                // than displaying a code that the stopped responder cannot accept.
                activeReceiver.close()
                receiver = null
            }
            pairingCode = newCode
            codeView.text = "Refreshing pairing code…"
            startReceiver()
            return
        }
        pairingCode = newCode
        pairingExpiresAt = SystemClock.elapsedRealtime() + PAIRING_LIFETIME_MS
        codeView.text = "Pairing code\n$pairingCode"
        updateExpiryText(PAIRING_LIFETIME_MS)
        pairingHandler.removeCallbacks(pairingExpiryTask)
        pairingHandler.post(pairingExpiryTask)
        stateView.text = if (automatic) {
            "Pairing code expired and was renewed. Existing secure video session remains connected."
        } else {
            "New pairing code generated. Existing secure video session remains connected."
        }
    }

    private fun updateExpiryText(remainingMs: Long) {
        val totalSeconds = (remainingMs + 999L) / 1000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        expiryView.text = String.format(Locale.ROOT, "Code expires in %02d:%02d", minutes, seconds)
    }

    private fun createPairingCode(): String {
        val bytes = ByteArray(10)
        SecureRandom().nextBytes(bytes)
        val alphabet = "0123456789abcdef"
        return buildString(20) {
            for (byte in bytes) {
                val value = byte.toInt() and 0xff
                append(alphabet[value ushr 4])
                append(alphabet[value and 0x0f])
            }
        }.also { bytes.fill(0) }
    }

    private fun localIpv4Addresses(): String = try {
        Collections.list(NetworkInterface.getNetworkInterfaces())
            .filter { it.isUp && !it.isLoopback }
            .flatMap { Collections.list(it.inetAddresses) }
            .filterIsInstance<Inet4Address>()
            .map { it.hostAddress }
            .filter { !it.isNullOrBlank() }
            .distinct()
            .joinToString(", ")
    } catch (_: Exception) { "" }

    companion object { private const val PAIRING_LIFETIME_MS = 10 * 60 * 1000L }
}
