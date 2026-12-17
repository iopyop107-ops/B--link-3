package org.blink.app

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.blink.app.capture.CaptureService

/** Screen capture consent, local preview, and encrypted sender setup. */
class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var projectionManager: MediaProjectionManager
    private lateinit var receiverHost: EditText
    private lateinit var receiverPort: EditText
    private lateinit var pairingCode: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(24, 28, 24, 28)
        }
        val heading = TextView(this).apply {
            text = "B-Link · Encrypted screen sender"
            textSize = 22f
            gravity = Gravity.CENTER
        }
        val explanation = TextView(this).apply {
            text = "Leave receiver fields empty to save an H.264 capture locally. To stream to another B-Link Android phone, open “Receive a screen on this phone” there first, then enter its displayed local IP, port and pairing code. A desktop receiver can also use the blink video-receive command."
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 16, 0, 16)
        }
        receiverHost = EditText(this).apply {
            hint = "Receiver IP address (blank = local file)"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        receiverPort = EditText(this).apply {
            hint = "Receiver UDP port"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        pairingCode = EditText(this).apply {
            hint = "20-character pairing code"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(24))
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        status = TextView(this).apply {
            text = "Capture is stopped. Streaming is disabled until all receiver fields are supplied."
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 20, 0, 20)
        }
        val start = Button(this).apply {
            text = "Start screen capture"
            setOnClickListener {
                val host = receiverHost.text.toString().trim()
                val portText = receiverPort.text.toString().trim()
                val code = pairingCode.text.toString().trim()
                val allBlank = host.isEmpty() && portText.isEmpty() && code.isEmpty()
                val allSet = host.isNotEmpty() && portText.isNotEmpty() && code.isNotEmpty()
                if (!allBlank && !allSet) {
                    status.text = "Enter all three receiver fields, or leave all three empty for local recording."
                    return@setOnClickListener
                }
                if (allSet) {
                    val port = portText.toIntOrNull()
                    val normalizedCode = normalizePairingCode(code)
                    if (port == null || port !in 1..65535 || normalizedCode == null || !isIpv4Address(host)) {
                        status.text = "Enter a valid IPv4 address, UDP port and 20 hexadecimal pairing characters."
                        return@setOnClickListener
                    }
                }
                status.text = "Waiting for Android screen-sharing permission…"
                startActivityForResult(projectionManager.createScreenCaptureIntent(), REQUEST_CAPTURE)
            }
        }
        val receive = Button(this).apply {
            text = "Receive a screen on this phone"
            setOnClickListener {
                startActivity(Intent(this@MainActivity, ReceiverActivity::class.java))
            }
        }
        val stop = Button(this).apply {
            text = "Stop capture / streaming"
            setOnClickListener {
                startService(Intent(this@MainActivity, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
                status.text = "Stop requested."
            }
        }
        root.addView(heading)
        root.addView(explanation)
        root.addView(receiverHost, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(receiverPort, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(pairingCode, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(status)
        root.addView(start)
        root.addView(receive)
        root.addView(stop)
        setContentView(root)
    }

    @Deprecated("Uses the platform screen-capture result contract for API 26 compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            status.text = "Screen capture permission was denied. Nothing was recorded or streamed."
            return
        }
        val host = receiverHost.text.toString().trim()
        val portText = receiverPort.text.toString().trim()
        val rawCode = pairingCode.text.toString().trim()
        val allBlank = host.isEmpty() && portText.isEmpty() && rawCode.isEmpty()
        val allSet = host.isNotEmpty() && portText.isNotEmpty() && rawCode.isNotEmpty()
        val code = normalizePairingCode(rawCode)
        val port = portText.toIntOrNull()
        if (!allBlank && (!allSet || code == null || port == null || port !in 1..65535 || !isIpv4Address(host))) {
            status.text = "Receiver settings changed while permission was open. Check IPv4, port and pairing code, then start again."
            return
        }
        val service = Intent(this, CaptureService::class.java).apply {
            action = CaptureService.ACTION_START
            putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(CaptureService.EXTRA_RESULT_DATA, data)
            if (allSet && code != null && port != null) {
                putExtra(CaptureService.EXTRA_RECEIVER_HOST, host)
                putExtra(CaptureService.EXTRA_RECEIVER_PORT, port)
                putExtra(CaptureService.EXTRA_PAIRING_CODE, code)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(service) else startService(service)
        pairingCode.text.clear() // Do not leave the one-time receiver secret visible in the sender form.
        status.text = if (host.isNotEmpty()) {
            "Connecting to receiver with authenticated encryption. The stream starts only after pairing succeeds."
        } else {
            "Local H.264 capture started. No network transmission is active."
        }
    }

    private fun normalizePairingCode(value: String): String? {
        val normalized = value.filterNot { it == ' ' || it == '-' }.lowercase()
        return normalized.takeIf { it.length == 20 && it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' } }
    }

    private fun isIpv4Address(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            if (part.isEmpty() || part.length > 3 || (part.length > 1 && part[0] == '0') || !part.all { it in '0'..'9' }) false
            else part.toIntOrNull()?.let { it in 0..255 } == true
        }
    }

    companion object { private const val REQUEST_CAPTURE = 4107 }
}
