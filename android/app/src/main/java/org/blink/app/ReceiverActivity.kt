package org.blink.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.SeekBar
import android.widget.ScrollView
import android.widget.TextView
import org.blink.app.capture.H264SurfaceDecoder
import org.blink.app.capture.AacAudioDecoder
import org.blink.app.capture.NativeVideoReceiver
import org.blink.app.capture.RemoteTouchProtocol
import org.blink.app.capture.RemoteTouchCoordinates
import java.net.Inet4Address
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.Collections
import java.util.Locale

/** Receive mode: short-lived pairing code, low-latency preview and opt-in remote touch. */
class ReceiverActivity : Activity(), SurfaceHolder.Callback, NativeVideoReceiver.Listener {
    private lateinit var codeView: TextView
    private lateinit var stateView: TextView
    private lateinit var expiryView: TextView
    private lateinit var addressView: TextView
    private lateinit var qrImageView: ImageView
    private lateinit var surfaceView: SurfaceView
    private lateinit var remoteTouchSwitch: Switch
    private lateinit var audioOutputSwitch: Switch
    private lateinit var audioVolumeSeek: SeekBar
    private lateinit var audioVolumeLabel: TextView
    private lateinit var keepScreenAwakeSwitch: Switch
    private val pairingHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val sounds by lazy { SoundFeedback() }
    private var pairingExpiresAt = 0L
    private var pairingQrExpiresAtEpochMs = 0L
    private var lastMoveSentAt = 0L
    private var controlEnabled = false
    private var receiverConnected = false
    private var touchGestureStartedAt = 0L
    private var touchGestureActive = false
    private var touchSequence = 0
    private val pairingExpiryTask = object : Runnable {
        override fun run() {
            val remaining = pairingExpiresAt - SystemClock.elapsedRealtime()
            if (remaining <= 0L) rotatePairingCode(automatic = true)
            else {
                updateExpiryText(remaining)
                pairingHandler.postDelayed(this, 1000L)
            }
        }
    }
    private var receiver: NativeVideoReceiver? = null
    @Volatile private var decoder: H264SurfaceDecoder? = null
    @Volatile private var audioDecoder: AacAudioDecoder? = null
    private val audioDecoderLock = Any()
    @Volatile private var audioOutputEnabled = true
    @Volatile private var audioOutputVolume = 0.85f
    private var pairingCode = ""
    private var nsdManager: NsdManager? = null
    private var nsdRegistered = false
    private var networkCallbackRegistered = false
    private var currentQrPayload = ""
    private val connectivity by lazy { getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager }
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) = refreshNetworkPresentation()
        override fun onLost(network: android.net.Network) = refreshNetworkPresentation()
        override fun onLinkPropertiesChanged(network: android.net.Network, linkProperties: android.net.LinkProperties) =
            refreshNetworkPresentation()
    }
    private val nsdRegistrationListener = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
            nsdRegistered = true
            runOnUiThread {
                if (::stateView.isInitialized) stateView.text = "المستقبل جاهز. يمكن للهاتف الآخر اكتشاف هذا الجهاز تلقائياً أو مسح رمز QR."
            }
        }
        override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
            nsdRegistered = false
            runOnUiThread {
                if (::stateView.isInitialized) stateView.text = "المستقبل يعمل، لكن الإعلان التلقائي غير متاح حالياً (رمز $errorCode). يمكنك استخدام QR."
            }
        }
        override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) { nsdRegistered = false }
        override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) { nsdRegistered = false }
    }
    private val codecConfigLock = Any()
    private var lastWidth = 0
    private var lastHeight = 0
    private var lastCodecConfig: ByteArray? = null
    private var port = 47000


    override fun onStart() {
        super.onStart()
        runCatching {
            connectivity.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        }
        refreshNetworkPresentation()
    }

    override fun onStop() {
        if (networkCallbackRegistered) {
            runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
            networkCallbackRegistered = false
        }
        super.onStop()
    }

    private fun refreshNetworkPresentation() {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (::addressView.isInitialized) {
                addressView.text = "عنوان هذا الهاتف: ${localIpv4Addresses().ifEmpty { "تحقق من إعدادات Wi-Fi" }}\nمنفذ UDP: $port"
            }
            if (::qrImageView.isInitialized) refreshPairingQr()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(11, 18, 32)
        window.navigationBarColor = Color.rgb(11, 18, 32)
        pairingCode = createPairingCode()
        buildReceiverScreen()
        port = runCatching { findAvailableUdpPort() }.getOrElse { error ->
            stateView.text = "تعذر اختيار منفذ استقبال متاح: ${error.message ?: "خطأ شبكة"}"
            return
        }
        refreshNetworkPresentation()
        startReceiver()
    }

    private fun buildReceiverScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(12), dp(10), dp(12), dp(8))
            setBackgroundColor(BACKGROUND)
        }

        // Keep pairing and advanced controls scrollable so the video preview
        // remains visible on smaller phones and in landscape orientation.
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(4), dp(4), dp(4), dp(8))
        }
        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        brandRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.b_link_nova_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "شعار B-Link Nova"
        }, LinearLayout.LayoutParams(dp(46), dp(46)))
        val brandCopy = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, 0, 0)
        }
        brandCopy.addView(text("B-LINK NOVA", 18f, Color.WHITE, true))
        brandCopy.addView(text("استقبال الشاشة والتحكم الآمن", 11f, MUTED))
        brandRow.addView(brandCopy)
        panel.addView(brandRow)
        panel.addView(text("اتصال محلي مشفّر · صوت وصورة · تحكم اختياري متعدد اللمس", 11f, MUTED).apply {
            setPadding(0, dp(4), 0, dp(10))
        })

        val addressCard = card()
        addressCard.addView(text("الشبكة المحلية", 11f, ACCENT, true))
        addressView = text("عنوان هذا الهاتف: ${localIpv4Addresses().ifEmpty { "تحقق من إعدادات Wi-Fi" }}\nمنفذ UDP: $port", 13f, Color.WHITE).apply {
            textDirection = View.TEXT_DIRECTION_LTR
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(4))
        }
        addressCard.addView(addressView)
        addressCard.addView(button("نسخ عنوان IP", SECONDARY) {
            val firstAddress = preferredLocalIpv4Address()
            if (firstAddress.isNotEmpty()) {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("B-Link Nova receiver IP", firstAddress))
                stateView.text = "تم نسخ عنوان الاستقبال."
            }
        }, matchWrap(5))
        panel.addView(addressCard, matchWrap())

        val pairCard = card()
        pairCard.addView(text("رمز الاقتران المؤقت", 11f, ACCENT, true))
        codeView = text("جارٍ إنشاء رمز آمن…", 20f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(4))
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        expiryView = text("", 12f, MUTED).apply { gravity = Gravity.CENTER }
        pairCard.addView(codeView)
        pairCard.addView(expiryView)
        qrImageView = ImageView(this).apply {
            contentDescription = "رمز QR مؤقت لاقتران B-Link Nova"
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.WHITE)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        pairCard.addView(qrImageView, LinearLayout.LayoutParams(dp(208), dp(208)).apply {
            gravity = Gravity.CENTER
            topMargin = dp(8)
            bottomMargin = dp(4)
        })
        pairCard.addView(text("امسح الرمز من الهاتف المرسل لملء بيانات الاتصال وبدء الاقتران.", 11f, MUTED).apply {
            gravity = Gravity.CENTER
        })
        val pairActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        pairActions.addView(button("نسخ الرمز", ACCENT) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("B-Link Nova pairing code", pairingCode))
            stateView.text = "نُسخ رمز الاقتران. شاركه فقط مع الجهاز الذي تثق به."
        }, LinearLayout.LayoutParams(0, dp(44), 1f))
        pairActions.addView(button("رمز جديد", SECONDARY) { rotatePairingCode(automatic = false) },
            LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(8) })
        pairCard.addView(pairActions, matchWrap(6))
        panel.addView(pairCard, matchWrap(8))

        stateView = text("جارٍ تشغيل المستقبل المشفّر…", 13f, Color.WHITE).apply {
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        panel.addView(stateView, matchWrap())

        val touchCard = card()
        touchCard.addView(text("التحكم عن بُعد", 12f, ACCENT, true))
        touchCard.addView(text("يمكن التحكم بخمسة أصابع: النقر، السحب، التكبير والتصغير بإصبعين. يجب تفعيل الموافقة وخدمة B-Link Nova في الهاتف المصدر أيضاً.", 12f, MUTED).apply {
            setPadding(0, dp(5), 0, dp(4))
        })
        remoteTouchSwitch = Switch(this).apply {
            text = "تفعيل التحكم المتعدد باللمس"
            setTextColor(Color.WHITE)
            isChecked = false
            setOnCheckedChangeListener { _, checked ->
                if (!checked) cancelRemoteGesture()
                controlEnabled = checked
                stateView.text = if (checked) {
                    "التحكم مفعّل في هذا الهاتف. تأكد من موافقة صاحب هاتف المصدر."
                } else "التحكم متوقف. يبقى عرض الشاشة والصوت متاحاً."
            }
        }
        touchCard.addView(remoteTouchSwitch, matchWrap())
        panel.addView(touchCard, matchWrap(8))

        val audioCard = card()
        audioCard.addView(text("الصوت المستلم", 12f, ACCENT, true))
        audioOutputSwitch = Switch(this).apply {
            text = "تشغيل صوت الهاتف المرسل"
            setTextColor(Color.WHITE)
            isChecked = true
            setOnCheckedChangeListener { _, enabled ->
                audioOutputEnabled = enabled
                audioDecoder?.setMuted(!enabled)
            }
        }
        audioCard.addView(audioOutputSwitch, matchWrap(2))
        audioVolumeLabel = text("مستوى الصوت: 85%", 12f, MUTED)
        audioCard.addView(audioVolumeLabel, matchWrap(4))
        audioVolumeSeek = SeekBar(this).apply {
            max = 100
            progress = 85
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    audioOutputVolume = progress / 100f
                    audioVolumeLabel.text = "مستوى الصوت: $progress%"
                    audioDecoder?.setVolume(audioOutputVolume)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        audioCard.addView(audioVolumeSeek, matchWrap())
        panel.addView(audioCard, matchWrap(8))

        val displayCard = card()
        displayCard.addView(text("الشاشة والطاقة", 12f, ACCENT, true))
        keepScreenAwakeSwitch = Switch(this).apply {
            text = "إبقاء الشاشة مضاءة أثناء الاستقبال"
            setTextColor(Color.WHITE)
            isChecked = prefs.getBoolean(KEY_KEEP_SCREEN_AWAKE, true)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(KEY_KEEP_SCREEN_AWAKE, checked).apply()
                applyKeepScreenAwake()
            }
        }
        displayCard.addView(keepScreenAwakeSwitch, matchWrap(4))
        displayCard.addView(text("يُفعّل هذا الخيار عند اتصال هاتف مرسل فقط، ويمكن إيقافه لتوفير البطارية.", 11f, MUTED))
        panel.addView(displayCard, matchWrap(8))

        val settingsScroll = ScrollView(this).apply {
            isFillViewport = false
            clipToPadding = false
            addView(panel)
        }
        val panelHeight = (resources.displayMetrics.heightPixels * 0.38f).toInt().coerceIn(dp(140), dp(320))
        root.addView(settingsScroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, panelHeight
        ))
        root.addView(text("معاينة الشاشة", 12f, MUTED, true).apply {
            setPadding(dp(4), dp(6), dp(4), dp(4))
        }, matchWrap())
        surfaceView = SurfaceView(this).apply {
            setBackgroundColor(Color.BLACK)
            holder.addCallback(this@ReceiverActivity)
            setOnTouchListener { _, event -> handleRemoteTouch(event) }
        }
        root.addView(surfaceView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ).apply { topMargin = dp(2) })
        root.addView(text("الفيديو والصوت عبر جلسة مشفّرة. اللمس متعدد الأصابع اختياري ومتوقف افتراضياً.", 10f, MUTED).apply {
            setPadding(dp(3), dp(5), dp(3), 0)
        }, matchWrap())
        setContentView(root)
        UiKit.applyInsets(this, root)
    }

    private fun handleRemoteTouch(event: MotionEvent): Boolean {
        if (!controlEnabled) return false
        val action = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> RemoteTouchProtocol.ACTION_DOWN
            MotionEvent.ACTION_POINTER_DOWN -> RemoteTouchProtocol.ACTION_POINTER_DOWN
            MotionEvent.ACTION_MOVE -> RemoteTouchProtocol.ACTION_MOVE
            MotionEvent.ACTION_POINTER_UP -> RemoteTouchProtocol.ACTION_POINTER_UP
            MotionEvent.ACTION_UP -> RemoteTouchProtocol.ACTION_UP
            MotionEvent.ACTION_CANCEL -> RemoteTouchProtocol.ACTION_CANCEL
            else -> return true
        }
        val now = SystemClock.elapsedRealtime()
        if (action == RemoteTouchProtocol.ACTION_DOWN) {
            touchGestureStartedAt = now
            touchGestureActive = true
            lastMoveSentAt = 0L
        }
        if (!touchGestureActive && action != RemoteTouchProtocol.ACTION_CANCEL) {
            // Recover if the first DOWN was lost by the best-effort UDP path.
            touchGestureStartedAt = now
            touchGestureActive = true
        }
        val elapsed = (now - touchGestureStartedAt).coerceIn(0L, RemoteTouchProtocol.MAX_GESTURE_DURATION_MS.toLong()).toInt()
        if (now - touchGestureStartedAt > RemoteTouchProtocol.MAX_GESTURE_DURATION_MS) {
            cancelRemoteGesture()
            touchGestureActive = false
            return true
        }
        if (action == RemoteTouchProtocol.ACTION_MOVE && now - lastMoveSentAt < MOVE_INTERVAL_MS) return true
        if (action == RemoteTouchProtocol.ACTION_MOVE) lastMoveSentAt = now

        val actionPointerId = when (action) {
            RemoteTouchProtocol.ACTION_DOWN, RemoteTouchProtocol.ACTION_POINTER_DOWN,
            RemoteTouchProtocol.ACTION_POINTER_UP, RemoteTouchProtocol.ACTION_UP ->
                if (event.pointerCount > 0) event.getPointerId(event.actionIndex) else RemoteTouchProtocol.ACTION_POINTER_NONE
            else -> RemoteTouchProtocol.ACTION_POINTER_NONE
        }

        val pointers = if (action == RemoteTouchProtocol.ACTION_CANCEL) emptyList() else {
            if (event.pointerCount !in 1..RemoteTouchProtocol.MAX_POINTERS) {
                cancelRemoteGesture()
                touchGestureActive = false
                return true
            }
            val mapped = ArrayList<RemoteTouchProtocol.Pointer>(event.pointerCount)
            for (index in 0 until event.pointerCount) {
                val pointerId = event.getPointerId(index)
                val clamp = action == RemoteTouchProtocol.ACTION_MOVE ||
                    action == RemoteTouchProtocol.ACTION_UP || action == RemoteTouchProtocol.ACTION_POINTER_UP ||
                    (action == RemoteTouchProtocol.ACTION_POINTER_DOWN && pointerId != actionPointerId)
                val point = mapTouchToVideo(event.getX(index), event.getY(index), clamp = clamp)
                if (point == null) {
                    cancelRemoteGesture()
                    touchGestureActive = false
                    return true
                }
                mapped += RemoteTouchProtocol.Pointer(pointerId, point.first, point.second)
            }
            mapped
        }

        val sequence = nextTouchSequence()
        val payload = runCatching {
            RemoteTouchProtocol.encode(
                RemoteTouchProtocol.TouchEvent(action, actionPointerId, sequence, elapsed, pointers)
            )
        }.getOrNull() ?: return true
        try {
            val sent = receiver?.sendControl(payload) == true
            if (action != RemoteTouchProtocol.ACTION_MOVE && !sent) {
                stateView.text = "لا توجد شاشة مقترنة حالياً. اربط هاتف المصدر أولاً."
            }
        } finally {
            payload.fill(0)
            if (action == RemoteTouchProtocol.ACTION_UP || action == RemoteTouchProtocol.ACTION_CANCEL) {
                lastMoveSentAt = 0L
                touchGestureStartedAt = 0L
                touchGestureActive = false
            }
        }
        return true
    }

    private fun nextTouchSequence(): Int {
        touchSequence++
        if (touchSequence == 0) touchSequence++
        return touchSequence
    }

    private fun cancelRemoteGesture() {
        val now = SystemClock.elapsedRealtime()
        val elapsed = if (touchGestureStartedAt == 0L) 0 else
            (now - touchGestureStartedAt).coerceIn(0L, RemoteTouchProtocol.MAX_GESTURE_DURATION_MS.toLong()).toInt()
        val payload = runCatching {
            RemoteTouchProtocol.encode(RemoteTouchProtocol.TouchEvent(
                RemoteTouchProtocol.ACTION_CANCEL,
                RemoteTouchProtocol.ACTION_POINTER_NONE,
                nextTouchSequence(), elapsed, emptyList()
            ))
        }.getOrNull() ?: return
        try { receiver?.sendControl(payload) } finally { payload.fill(0) }
        lastMoveSentAt = 0L
        touchGestureStartedAt = 0L
        touchGestureActive = false
    }

    /** Remove letterboxing; terminal UP events clamp to the image edge to close a swipe. */
    private fun mapTouchToVideo(touchX: Float, touchY: Float, clamp: Boolean = false): Pair<Float, Float>? {
        val point = RemoteTouchCoordinates.map(
            touchX = touchX,
            touchY = touchY,
            viewWidth = surfaceView.width.toFloat(),
            viewHeight = surfaceView.height.toFloat(),
            videoWidth = lastWidth.toFloat(),
            videoHeight = lastHeight.toFloat(),
            clampToImage = clamp
        ) ?: return null
        return point.x to point.y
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

    override fun onState(state: String) {
        // Tear down the previous audio session synchronously on the native callback
        // thread before a following CONNECTED/AAC-config callback can reuse it.
        // Only UI state is deferred to the main thread.
        if (state == "DISCONNECTED" || state == "STOPPED") stopAudioDecoder()
        runOnUiThread {
            receiverConnected = state == "CONNECTED" || state == "RECONNECTING"
            applyKeepScreenAwake()
            stateView.text = when (state) {
                "LISTENING" -> "في انتظار هاتف مرسل موثوق…"
                "CONNECTED" -> "تم الاتصال المشفّر. في انتظار الفيديو…"
                "RECONNECTING" -> "انقطع تدفق البيانات مؤقتاً. جارٍ إعادة الاتصال المشفّر تلقائياً…"
                "DISCONNECTED" -> "انقطع اتصال المرسل. في انتظار إعادة الاتصال…"
                else -> state
            }
            val enabled = prefs.getBoolean(KEY_SOUND, true)
            when (state) {
                "CONNECTED" -> sounds.connected(enabled)
                "DISCONNECTED" -> sounds.disconnected(enabled)
            }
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
        decoder?.configure(width, height, copy)
        copy.fill(0)
    }

    override fun onVideoFrame(ptsUs: Long, keyFrame: Boolean, data: ByteArray) {
        try { decoder?.queueFrame(ptsUs, keyFrame, data) }
        finally { data.fill(0) }
    }

    override fun onAudioConfig(sampleRate: Int, channels: Int, codecSpecificData: ByteArray) {
        val configCopy = codecSpecificData.copyOf()
        codecSpecificData.fill(0)
        try {
            // JNI invokes this callback on its native worker, never read Android Views here.
            val active = synchronized(audioDecoderLock) {
                audioDecoder ?: AacAudioDecoder { message ->
                    runOnUiThread { stateView.text = message }
                }.also { audioDecoder = it }
            }
            active.configure(sampleRate, channels, configCopy)
            active.setMuted(!audioOutputEnabled)
            active.setVolume(audioOutputVolume)
        } finally { configCopy.fill(0) }
    }

    private fun stopAudioDecoder() {
        val active = synchronized(audioDecoderLock) {
            audioDecoder.also { audioDecoder = null }
        }
        active?.close()
    }

    private fun applyKeepScreenAwake() {
        val keepAwake = receiverConnected &&
            ::keepScreenAwakeSwitch.isInitialized && keepScreenAwakeSwitch.isChecked
        if (keepAwake) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onAudioFrame(ptsUs: Long, data: ByteArray) {
        try { audioDecoder?.queueFrame(ptsUs, data) }
        finally { data.fill(0) }
    }

    override fun onDestroy() {
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        pairingHandler.removeCallbacks(pairingExpiryTask)
        stopNsdAdvertisement()
        receiver?.close()
        receiver = null
        decoder?.close()
        decoder = null
        stopAudioDecoder()
        sounds.close()
        pairingCode = ""
        synchronized(codecConfigLock) {
            lastCodecConfig?.fill(0)
            lastCodecConfig = null
            lastWidth = 0
            lastHeight = 0
        }
        super.onDestroy()
    }

    private fun findAvailableUdpPort(): Int {
        // Prefer the documented default, but recover automatically when another
        // process already occupies it. The QR and mDNS advertisement carry the
        // selected port, so no manual configuration is needed on the sender.
        val candidates = sequenceOf(47000) + (47001..47100).asSequence()
        for (candidate in candidates) {
            val available = runCatching {
                DatagramSocket(null).use { socket ->
                    socket.reuseAddress = false
                    socket.bind(InetSocketAddress("0.0.0.0", candidate))
                }
                true
            }.getOrDefault(false)
            if (available) return candidate
        }
        throw IllegalStateException("لم نعثر على منفذ UDP متاح بين 47000 و47100")
    }

    private fun startReceiver() {
        try {
            receiver = NativeVideoReceiver(this, port, pairingCode)
            pairingExpiresAt = SystemClock.elapsedRealtime() + PAIRING_LIFETIME_MS
            pairingQrExpiresAtEpochMs = System.currentTimeMillis() + PAIRING_LIFETIME_MS
            codeView.text = pairingCode
            updateExpiryText(PAIRING_LIFETIME_MS)
            refreshPairingQr()
            startNsdAdvertisement()
            pairingHandler.removeCallbacks(pairingExpiryTask)
            pairingHandler.post(pairingExpiryTask)
        } catch (error: Exception) {
            stateView.text = "تعذر تشغيل المستقبل: ${error.message}"
            expiryView.text = "الاقتران غير متاح"
        }
    }

    private fun rotatePairingCode(automatic: Boolean) {
        val newCode = createPairingCode()
        val activeReceiver = receiver
        val rotated = if (activeReceiver == null) false else activeReceiver.rotatePairingCode(newCode)
        if (!rotated) {
            if (activeReceiver != null) {
                activeReceiver.close()
                receiver = null
            }
            pairingCode = newCode
            codeView.text = "Refreshing…"
            startReceiver()
            return
        }
        pairingCode = newCode
        pairingExpiresAt = SystemClock.elapsedRealtime() + PAIRING_LIFETIME_MS
        pairingQrExpiresAtEpochMs = System.currentTimeMillis() + PAIRING_LIFETIME_MS
        codeView.text = pairingCode
        updateExpiryText(PAIRING_LIFETIME_MS)
        refreshPairingQr()
        pairingHandler.removeCallbacks(pairingExpiryTask)
        pairingHandler.post(pairingExpiryTask)
        stateView.text = if (automatic) "تم تجديد رمز الاقتران تلقائياً. الجلسة المشفّرة الحالية مستمرة."
        else "تم إنشاء رمز جديد. الجلسة المشفّرة الحالية مستمرة."
    }

    private fun refreshPairingQr() {
        if (!::qrImageView.isInitialized) return
        val host = preferredLocalIpv4Address()
        if (host.isEmpty()) {
            currentQrPayload = ""
            qrImageView.setImageDrawable(null)
            qrImageView.contentDescription = "لا يوجد عنوان IPv4 خاص على شبكة Wi-Fi لإنشاء رمز QR"
            return
        }
        val payload = runCatching { PairingQrCodec.encode(host, port, pairingCode, pairingQrExpiresAtEpochMs) }.getOrNull()
        if (payload == null) {
            qrImageView.setImageDrawable(null)
            stateView.text = "تعذر إنشاء QR. استخدم عنوان IP ورمز الاقتران يدوياً."
            return
        }
        if (payload == currentQrPayload && qrImageView.drawable != null) return
        val bitmap = runCatching { PairingQrCodec.createBitmap(payload, 480) }.getOrNull()
        if (bitmap != null) {
            qrImageView.setImageBitmap(bitmap)
            currentQrPayload = payload
        }
        else stateView.text = "تعذر إنشاء صورة QR. يمكنك استخدام الرمز المؤقت يدوياً."
    }

    @Suppress("DEPRECATION")
    private fun startNsdAdvertisement() {
        if (nsdRegistered || nsdManager != null) return
        val manager = getSystemService(NSD_SERVICE) as? NsdManager ?: return
        nsdManager = manager
        val model = Build.MODEL.replace(Regex("[^A-Za-z0-9_-]"), "-").take(18).ifBlank { "Android" }
        val info = NsdServiceInfo().apply {
            serviceName = "B-Link-Android-$model"
            serviceType = NSD_SERVICE_TYPE
            port = this@ReceiverActivity.port
        }
        runCatching {
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, nsdRegistrationListener)
        }.onFailure {
            nsdManager = null
            stateView.text = "تعذر بدء اكتشاف الأجهزة: ${it.message ?: "خطأ شبكة"}. ما زال QR متاحاً."
        }
    }

    private fun stopNsdAdvertisement() {
        val manager = nsdManager ?: return
        runCatching { manager.unregisterService(nsdRegistrationListener) }
        nsdRegistered = false
        nsdManager = null
    }

    private fun updateExpiryText(remainingMs: Long) {
        val totalSeconds = (remainingMs + 999L) / 1000L
        expiryView.text = String.format(Locale.ROOT, "ينتهي الرمز خلال %02d:%02d", totalSeconds / 60L, totalSeconds % 60L)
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

    /**
     * Prefer the active Wi-Fi/Ethernet route from ConnectivityManager. Interface
     * name ordering remains a fallback for older/vendor hotspot implementations.
     * This avoids creating a QR that points at a VPN, cellular or stale adapter.
     */
    private fun preferredLocalIpv4Address(): String {
        return activeLocalIpv4Address() ?: localIpv4Addresses().split(',').firstOrNull()?.trim().orEmpty()
    }

    private fun activeLocalIpv4Address(): String? = runCatching {
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = connectivity.activeNetwork ?: return@runCatching null
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return@runCatching null
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@runCatching null
        val localTransport = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        if (!localTransport) return@runCatching null
        connectivity.getLinkProperties(network)?.linkAddresses
            ?.mapNotNull { it.address as? Inet4Address }
            ?.firstOrNull { isPrivateLanAddress(it) }
            ?.hostAddress
    }.getOrNull()

    private fun localIpv4Addresses(): String = try {
        val interfaceAddresses = Collections.list(NetworkInterface.getNetworkInterfaces())
            .filter { it.isUp && !it.isLoopback }
            .sortedBy { network ->
                val name = network.name.lowercase(Locale.ROOT)
                when {
                    name.startsWith("wlan") || name.startsWith("wifi") -> 0
                    name.startsWith("ap") || name.startsWith("swlan") -> 1
                    name.startsWith("p2p") -> 2
                    name.startsWith("tun") || name.startsWith("tap") -> 4
                    else -> 3
                }
            }
            .flatMap { Collections.list(it.inetAddresses) }
            .filterIsInstance<Inet4Address>()
            .filter { isPrivateLanAddress(it) }
            .mapNotNull { it.hostAddress }
            .filter { it.isNotBlank() }
            .distinct()
        val preferred = activeLocalIpv4Address()
        (if (preferred != null) listOf(preferred) + interfaceAddresses.filterNot { it == preferred }
            else interfaceAddresses).distinct().joinToString(", ")
    } catch (_: Exception) { "" }

    private fun isPrivateLanAddress(address: Inet4Address): Boolean {
        val octets = address.address.map { it.toInt() and 0xff }
        return octets.size == 4 && !address.isLoopbackAddress && !address.isLinkLocalAddress &&
            (octets[0] == 10 || (octets[0] == 172 && octets[1] in 16..31) ||
                (octets[0] == 192 && octets[1] == 168))
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(13), dp(14), dp(13))
        background = rounded(CARD, 16)
    }

    private fun text(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = maxOf(size, 12f)
        setTextColor(if (color == MUTED) 0xFFB8C7D9.toInt() else color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun button(label: String, color: Int, action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        minHeight = dp(44)
        setTextColor(Color.WHITE)
        background = rounded(color, 11)
        setOnClickListener { action() }
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun matchWrap(top: Int = 0) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { if (top > 0) topMargin = dp(top) }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val PAIRING_LIFETIME_MS = 10 * 60 * 1000L
        private const val NSD_SERVICE_TYPE = "_blink._udp."
        private const val MOVE_INTERVAL_MS = 20L
        private const val PREFS = "blink_settings"
        private const val KEY_SOUND = "sound_alerts_enabled"
        private const val KEY_KEEP_SCREEN_AWAKE = "keep_screen_awake_during_receive"
        private const val BACKGROUND = 0xFF0B1220.toInt()
        private const val CARD = 0xFF142236.toInt()
        private const val MUTED = 0xFFB8C7D9.toInt()
        private const val ACCENT = 0xFF20BFD8.toInt()
        private const val SECONDARY = 0xFF2A3D54.toInt()
    }
}
