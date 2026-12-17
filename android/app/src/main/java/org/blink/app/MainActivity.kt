package org.blink.app

import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import android.app.AlertDialog
import android.Manifest
import android.content.pm.PackageManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import org.blink.app.capture.CaptureService
import org.blink.app.capture.VideoQualityProfile
import org.blink.app.capture.AudioStreamProfile
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.net.Inet4Address
import java.util.ArrayDeque
import java.util.LinkedHashMap

/** B-Link Nova home screen: guided sender setup, capture quality and explicit remote-control consent. */
class MainActivity : ComponentActivity() {
    private lateinit var status: TextView
    private lateinit var stopButton: Button
    private lateinit var projectionManager: MediaProjectionManager
    private lateinit var receiverHost: EditText
    private lateinit var receiverPort: EditText
    private lateinit var pairingCode: EditText
    private lateinit var qualitySpinner: Spinner
    private lateinit var remoteControlSwitch: Switch
    private lateinit var soundSwitch: Switch
    private lateinit var systemAudioSwitch: Switch
    private lateinit var audioQualitySpinner: Spinner
    private lateinit var audioEnhancementSwitch: Switch
    private lateinit var recordSwitch: Switch
    private lateinit var discoveryStatus: TextView
    private lateinit var discoveredDevices: LinearLayout
    private var discoveryButton: Button? = null
    private var discoveryGeneration = 0
    private val resolvingServiceNames = HashSet<String>()
    private val activeNsdServiceNames = HashSet<String>()
    private val pendingNsdResolves = ArrayDeque<NsdServiceInfo>()
    private var resolvingNsdServiceName: String? = null
    private var statusReceiverRegistered = false
    private val capturePermissionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        handleCapturePermissionResult(result.resultCode, result.data)
    }
    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        handleQrScanResult(result.contents)
    }
    private val audioPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) requestProjectionPermission()
        else status.text = "لم تمنح إذن الصوت؛ سيبقى بث الفيديو فقط متاحاً."
    }
    private val notificationPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) {
            status.text = "الإشعارات غير مسموحة. سيبقى البث ممكناً، لكن قد لا يظهر إشعار التحكم في درج الإشعارات."
        }
    }
    private var nsdManager: NsdManager? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private data class DiscoveredReceiver(val name: String, val host: String, val port: Int)
    private val discoveredReceivers = LinkedHashMap<String, DiscoveredReceiver>()
    private var updatingRemoteSwitch = false
    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val sounds by lazy { SoundFeedback() }

    private val captureStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != CaptureService.ACTION_STATUS) return
            val message = intent.getStringExtra(CaptureService.EXTRA_STATUS) ?: return
            status.text = message
            val active = intent.getBooleanExtra(CaptureService.EXTRA_IS_ACTIVE, CaptureService.isActive)
            updateCaptureUi(active, message)
            val enabled = prefs.getBoolean(KEY_SOUND, true)
            when {
                message.contains("Secure connection established", true) ||
                    message.contains("CONNECTED", true) || message.contains("تم إنشاء الاتصال المشفّر") -> sounds.connected(enabled)
                message.contains("disconnected", true) || message.contains("failed", true) ||
                    message.contains("stopped", true) || message.contains("انقطع") ||
                    message.contains("فشل") || message.contains("توقفت") -> sounds.disconnected(enabled)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(CaptureService.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(captureStatusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(captureStatusReceiver, filter)
        }
        statusReceiverRegistered = true
        val active = CaptureService.isActive
        val last = CaptureService.lastStatus
        updateCaptureUi(active, last)
    }

    override fun onStop() {
        if (statusReceiverRegistered) {
            unregisterReceiver(captureStatusReceiver)
            statusReceiverRegistered = false
        }
        stopDiscovery()
        super.onStop()
    }


    private fun updateCaptureUi(active: Boolean, message: String) {
        if (!::status.isInitialized || !::stopButton.isInitialized) return
        if (message.isNotBlank()) status.text = message
        stopButton.visibility = if (active) View.VISIBLE else View.GONE
        stopButton.isEnabled = active
    }

    private fun requestNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT < 33) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        if (prefs.getBoolean(KEY_NOTIFICATION_PERMISSION_ASKED, false)) return
        prefs.edit().putBoolean(KEY_NOTIFICATION_PERMISSION_ASKED, true).apply()
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onDestroy() {
        sounds.close()
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        window.statusBarColor = Color.rgb(11, 18, 32)
        window.navigationBarColor = Color.rgb(11, 18, 32)
        buildHomeScreen()
        requestNotificationPermissionOnce()
    }

    private fun buildHomeScreen() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.rgb(11, 18, 32))
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        scroll.addView(root)

        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        val mark = ImageView(this).apply {
            setImageResource(R.drawable.b_link_nova_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "شعار B-Link Nova"
            layoutParams = LinearLayout.LayoutParams(dp(58), dp(58))
        }
        val brandText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        brandText.addView(text("B-LINK NOVA", 21f, Color.WHITE, true))
        brandText.addView(text("اتصال ذكي بين الهاتف والحاسوب", 11f, MUTED))
        brandRow.addView(mark)
        brandRow.addView(brandText)
        brandRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        brandRow.addView(actionButton("دليل الاستخدام", Color.rgb(37, 53, 75)) {
            showQuickGuide()
        }.apply {
            textSize = 12f
            minHeight = dp(42)
            contentDescription = "فتح دليل استخدام B-Link Nova"
        })
        root.addView(brandRow)
        root.addView(text("اعرض شاشتك أو تحكم بجهازك عبر اتصال محلي مشفّر، دون حساب أو خادم وسيط.", 13f, MUTED).apply {
            setPadding(0, dp(10), 0, dp(16))
        })

        val statusCard = card()
        statusCard.addView(text("حالة الاتصال", 11f, ACCENT, true))
        status = text("جاهز. اختر طريقة الاستخدام للبدء.", 14f, Color.WHITE)
        status.setPadding(0, dp(8), 0, 0)
        statusCard.addView(status)
        root.addView(statusCard, matchWrap())

        // Put the two primary tasks above configuration so first-time users do not
        // need to scroll through advanced settings to start using B-Link Nova.
        val primaryActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        primaryActions.addView(actionButton("إرسال شاشة هذا الهاتف", ACCENT) { requestCapture() },
            LinearLayout.LayoutParams(0, dp(54), 1f).apply { marginEnd = dp(6) })
        primaryActions.addView(actionButton("استقبال شاشة على هذا الهاتف", Color.rgb(37, 53, 75)) {
            startActivity(Intent(this@MainActivity, ReceiverActivity::class.java))
        }, LinearLayout.LayoutParams(0, dp(54), 1f).apply { marginStart = dp(6) })
        root.addView(primaryActions, matchWrap(12))
        stopButton = actionButton("إيقاف البث الحالي", Color.rgb(94, 43, 54)) {
            startService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
            status.text = "جارٍ إيقاف البث والتسجيل…"
        }
        stopButton.visibility = View.GONE
        root.addView(stopButton, matchWrap(8))

        val quickConnectCard = card()
        quickConnectCard.addView(text("الاتصال السريع", 13f, Color.WHITE, true))
        quickConnectCard.addView(text("امسح رمز QR المعروض على الهاتف المستقبل. سيملأ B-Link عنوان الجهاز والمنفذ والرمز المؤقت، ثم يطلب إذن مشاركة الشاشة من Android.", 12f, MUTED).apply {
            setPadding(0, dp(6), 0, dp(8))
        })
        quickConnectCard.addView(actionButton("مسح QR والاقتران الآن", ACCENT) { startQrScan() }, matchWrap())
        root.addView(quickConnectCard, matchWrap(12))

        val discoveryCard = card()
        discoveryCard.addView(text("الأجهزة المتاحة على الشبكة", 13f, Color.WHITE, true))
        discoveryStatus = text("لم يبدأ البحث بعد.", 12f, MUTED).apply { setPadding(0, dp(5), 0, dp(7)) }
        discoveryCard.addView(discoveryStatus)
        val searchDevicesButton = actionButton("البحث عن أجهزة B-Link Nova", Color.rgb(37, 53, 75)) { startDiscovery() }
        discoveryButton = searchDevicesButton
        discoveryCard.addView(searchDevicesButton, matchWrap())
        discoveredDevices = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        discoveryCard.addView(discoveredDevices, matchWrap(6))
        discoveryCard.addView(text("الاكتشاف لا يرسل رمز الاقتران؛ امسح QR من الجهاز المطلوب لإثبات امتلاك رمز الاتصال المؤقت.", 11f, MUTED))
        root.addView(discoveryCard, matchWrap(12))

        val connectCard = card()
        connectCard.addView(text("الاتصال اليدوي · عند تعذر مسح QR", 13f, Color.WHITE, true))
        connectCard.addView(text("الاتصال اليدوي متاح كخيار احتياطي. للاستخدام المعتاد امسح QR أعلاه.", 13f, MUTED).apply {
            setPadding(0, dp(7), 0, dp(10))
        })
        receiverHost = input("عنوان IP للهاتف المستقبل · مثال 192.168.1.20", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI).apply {
            textDirection = View.TEXT_DIRECTION_LTR
            setText(prefs.getString(KEY_RECEIVER_HOST, ""))
        }
        receiverPort = input("منفذ UDP · الافتراضي 47000", InputType.TYPE_CLASS_NUMBER).apply {
            textDirection = View.TEXT_DIRECTION_LTR
            setText(prefs.getString(KEY_RECEIVER_PORT, ""))
        }
        pairingCode = input("رمز الاقتران المكوّن من 20 خانة", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD).apply {
            filters = arrayOf(InputFilter.LengthFilter(24))
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        connectCard.addView(receiverHost, matchWrap(8))
        connectCard.addView(receiverPort, matchWrap(8))
        connectCard.addView(pairingCode, matchWrap(8))
        makeCollapsible(connectCard, initiallyExpanded = false)
        root.addView(connectCard, matchWrap(14))

        val qualityCard = card()
        qualityCard.addView(text("جودة الصورة والفيديو", 13f, Color.WHITE, true))
        qualityCard.addView(text("اختر إعداداً مناسباً. يحافظ B-Link على أبعاد الشاشة ويعدّل معدل البت حسب ضغط الشبكة.", 13f, MUTED).apply {
            setPadding(0, dp(7), 0, dp(8))
        })
        qualitySpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                VideoQualityProfile.values().map { it.title })
            val saved = VideoQualityProfile.fromName(prefs.getString(KEY_QUALITY, VideoQualityProfile.BALANCED.name))
            setSelection(VideoQualityProfile.values().indexOf(saved))
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                    VideoQualityProfile.values().getOrNull(position)?.let { profile ->
                        prefs.edit().putString(KEY_QUALITY, profile.name).apply()
                    }
                }
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            }
        }
        qualityCard.addView(qualitySpinner, matchWrap())
        soundSwitch = Switch(this).apply {
            text = "أصوات تنبيه الاتصال والانقطاع"
            setTextColor(Color.WHITE)
            isChecked = prefs.getBoolean(KEY_SOUND, true)
            setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean(KEY_SOUND, checked).apply() }
        }
        qualityCard.addView(soundSwitch, matchWrap(8))
        recordSwitch = Switch(this).apply {
            text = "تسجيل البث محلياً بصيغة MP4"
            setTextColor(Color.WHITE)
            isChecked = prefs.getBoolean(KEY_RECORD, false)
            setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean(KEY_RECORD, checked).apply() }
        }
        qualityCard.addView(recordSwitch, matchWrap(8))
        qualityCard.addView(text("يمكن التسجيل أثناء البث دون إعادة ترميز الفيديو. تُحفظ الملفات داخل مجلد Movies الخاص بالتطبيق.", 11f, MUTED))
        root.addView(qualityCard, matchWrap(14))

        val audioCard = card()
        audioCard.addView(text("الصوت وجودته", 13f, Color.WHITE, true))
        audioCard.addView(text("ينقل B-Link صوت الوسائط والألعاب المسموح بالتقاطها من Android إلى الهاتف المستقبل باستخدام AAC-LC ستيريو 48 kHz. بعض التطبيقات المحمية أو التي تمنع الالتقاط لن ترسل صوتها.", 13f, MUTED).apply {
            setPadding(0, dp(7), 0, dp(8))
        })
        systemAudioSwitch = Switch(this).apply {
            text = "نقل صوت الهاتف إلى الجهاز المستقبل"
            setTextColor(Color.WHITE)
            isChecked = prefs.getBoolean(KEY_AUDIO_STREAM, false)
            setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean(KEY_AUDIO_STREAM, checked).apply() }
        }
        audioCard.addView(systemAudioSwitch, matchWrap())
        audioCard.addView(text("جودة الصوت", 12f, ACCENT, true).apply { setPadding(0, dp(8), 0, dp(4)) })
        audioQualitySpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                AudioStreamProfile.values().map { it.title })
            val saved = AudioStreamProfile.fromName(prefs.getString(KEY_AUDIO_PROFILE, AudioStreamProfile.BALANCED.name))
            setSelection(AudioStreamProfile.values().indexOf(saved))
        }
        audioCard.addView(audioQualitySpinner, matchWrap())
        audioEnhancementSwitch = Switch(this).apply {
            text = "تحسين وضوح الصوت تلقائياً وحماية الذروة"
            setTextColor(Color.WHITE)
            isChecked = prefs.getBoolean(KEY_AUDIO_ENHANCEMENT, true)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(KEY_AUDIO_ENHANCEMENT, checked).apply()
            }
        }
        audioCard.addView(audioEnhancementSwitch, matchWrap(8))
        audioCard.addView(text("يرفع مستوى المقاطع الهادئة تدريجياً، ويضغط الذروات العالية لتقليل التشويه. قد يختلف الصوت حسب التطبيق الذي يسمح Android بالتقاطه.", 12f, MUTED).apply {
            setPadding(0, dp(5), 0, 0)
        })
        makeCollapsible(audioCard, initiallyExpanded = false)
        root.addView(audioCard, matchWrap(14))

        val remoteCard = card()
        remoteCard.addView(text("التحكم عن بُعد", 13f, Color.WHITE, true))
        remoteCard.addView(text("اسمح للحاسوب المقترن بالنقر والسحب وإرسال المفاتيح إلى هذا الهاتف أثناء جلسة بث آمنة. يتطلب ذلك تفعيل خدمة إمكانية الوصول يدوياً من إعدادات Android.", 13f, MUTED).apply {
            setPadding(0, dp(7), 0, dp(6))
        })
        remoteControlSwitch = Switch(this).apply {
            text = "السماح بالتحكم بهذا الهاتف"
            setTextColor(Color.WHITE)
            isChecked = prefs.getBoolean(KEY_REMOTE, false)
            setOnCheckedChangeListener { _, checked ->
                if (updatingRemoteSwitch) return@setOnCheckedChangeListener
                if (checked) {
                    // Do not persist permission until the owner explicitly accepts the dialog.
                    updatingRemoteSwitch = true
                    remoteControlSwitch.isChecked = false
                    updatingRemoteSwitch = false
                    showRemoteControlConsent()
                } else {
                    prefs.edit().putBoolean(KEY_REMOTE, false).apply()
                }
            }
        }
        remoteCard.addView(remoteControlSwitch, matchWrap(4))
        remoteCard.addView(text("التحكم متوقف افتراضياً. فعّله فقط لجهاز وشخص تثق بهما.", 12f, WARNING).apply {
            setPadding(0, dp(5), 0, 0)
        })
        remoteCard.addView(text("دعم لوحة المفاتيح: فعّل لوحة B-Link Nova من إعدادات لوحات المفاتيح ثم اخترها. لا تجمع اللوحة أي نص؛ تستقبل فقط المفاتيح التي ترسلها من الحاسوب أثناء جلسة مقترنة.", 12f, MUTED).apply {
            setPadding(0, dp(7), 0, dp(4))
        })
        remoteCard.addView(actionButton("إعداد لوحة مفاتيح B-Link Nova", Color.rgb(42, 91, 145)) {
            runCatching { startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) }
        }, matchWrap(5))
        remoteCard.addView(actionButton("اختيار لوحة المفاتيح", Color.rgb(35, 72, 110)) {
            val manager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            runCatching { manager.showInputMethodPicker() }
        }, matchWrap(5))
        makeCollapsible(remoteCard, initiallyExpanded = false)
        root.addView(remoteCard, matchWrap(14))

        root.addView(text("ملاحظة: يجب أن يكون الهاتفان على شبكة Wi-Fi أو نقطة اتصال واحدة. لا يحتاج B-Link Nova إلى بيانات الهاتف أو الإنترنت.", 12f, MUTED).apply {
            setPadding(dp(2), dp(16), dp(2), 0)
        })
        setContentView(scroll)
        UiKit.applyInsets(this, root)
    }

    private fun showQuickGuide() {
        AlertDialog.Builder(this)
            .setTitle("مرحباً بك في B-Link Nova")
            .setMessage(
                "1) إرسال شاشة الهاتف: اختر الجهاز المستقبل أو امسح رمز QR، ثم وافق على مشاركة الشاشة من Android.\n\n" +
                "2) استقبال شاشة: افتح وضع الاستقبال على هذا الهاتف، ثم امسح QR من الجهاز المرسل.\n\n" +
                "3) التحكم من الحاسوب: فعّل التحكم عن بُعد هنا، ثم فعّل خدمة B-Link Nova في إعدادات إمكانية الوصول.\n\n" +
                "4) الصوت والتسجيل إعدادات اختيارية؛ اتركها مغلقة إن كنت تريد أقل استهلاك للطاقة والبيانات.\n\n" +
                "ملاحظة: يجب أن يكون الجهازان على الشبكة المحلية نفسها. لا تشارك رمز QR مع جهاز لا تثق به."
            )
            .setPositiveButton("فهمت", null)
            .setNeutralButton("إعدادات التحكم") { _, _ ->
                runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            }
            .show()
    }

    private fun showRemoteControlConsent() {
        AlertDialog.Builder(this)
            .setTitle("تفعيل التحكم عن بُعد؟")
            .setMessage("يتطلب Android تفعيل B-Link يدوياً في إعدادات إمكانية الوصول. تنفذ الخدمة إيماءات اللمس وأوامر النظام، ولا تقرأ محتوى الشاشة. الكتابة والمفاتيح القياسية تتطلب اختيار لوحة B-Link Nova الاختيارية، التي لا تجمع النص بل تمرر ما ترسله من الحاسوب فقط. يعمل التحكم أثناء جلسة مقترنة فقط ويمكنك تعطيله من هنا في أي وقت.")
            .setNegativeButton("لاحقاً", null)
            .setPositiveButton("موافقة وفتح الإعدادات") { _, _ ->
                prefs.edit().putBoolean(KEY_REMOTE, true).apply()
                updatingRemoteSwitch = true
                remoteControlSwitch.isChecked = true
                updatingRemoteSwitch = false
                runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            }
            .show()
    }

    private fun requestCapture() {
        if (CaptureService.isActive) {
            status.text = "هناك جلسة بث أو تسجيل نشطة بالفعل. أوقفها أولاً قبل بدء جلسة جديدة."
            updateCaptureUi(true, status.text.toString())
            return
        }
        val host = receiverHost.text.toString().trim()
        val rawPort = receiverPort.text.toString().trim()
        val rawCode = pairingCode.text.toString().trim()
        val allBlank = host.isEmpty() && rawPort.isEmpty() && rawCode.isEmpty()
        val anySet = host.isNotEmpty() || rawPort.isNotEmpty() || rawCode.isNotEmpty()
        val port = if (rawPort.isEmpty() && host.isNotEmpty() && rawCode.isNotEmpty()) DEFAULT_PORT else rawPort.toIntOrNull()
        val code = normalizePairingCode(rawCode)
        if (allBlank && !recordSwitch.isChecked) {
            status.text = "اختر التسجيل المحلي بصيغة MP4 أو أدخل بيانات الهاتف المستقبل لبدء البث."
            return
        }
        if (anySet && (!host.isNotEmpty() || port == null || port !in 1..65535 || code == null || !isIpv4Address(host))) {
            status.text = "تحقق من عنوان IP والمنفذ ورمز الاقتران. اترك الحقول كلها فارغة للتسجيل المحلي."
            return
        }
        prefs.edit().putString(KEY_QUALITY, selectedProfile().name)
            .putString(KEY_AUDIO_PROFILE, selectedAudioProfile().name)
            .putBoolean(KEY_AUDIO_ENHANCEMENT, audioEnhancementSwitch.isChecked)
            .apply()
        if (!allBlank) {
            prefs.edit()
                .putString(KEY_RECEIVER_HOST, host)
                .putString(KEY_RECEIVER_PORT, if (rawPort.isEmpty()) DEFAULT_PORT.toString() else port.toString())
                .apply()
        }
        if (systemAudioSwitch.isChecked) {
            if (allBlank) {
                status.text = "نقل الصوت يحتاج اتصالاً بهاتف مستقبل. أدخل IP ورمز الاقتران أولاً."
                return
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                status.text = "التقاط صوت التطبيقات يحتاج Android 10 أو أحدث."
                return
            }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                status.text = "اسمح بإذن الصوت حتى يتمكن Android من التقاط صوت التطبيقات المسموح به."
                audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                return
            }
        }
        requestProjectionPermission()
    }

    private fun requestProjectionPermission() {
        status.text = "في انتظار إذن مشاركة الشاشة من Android…"
        capturePermissionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun handleQrScanResult(contents: String?) {
        if (contents.isNullOrBlank()) {
            status.text = "تم إلغاء مسح QR. لم يبدأ أي اتصال."
            return
        }
        val pairing = runCatching { PairingQrCodec.decode(contents) }
        pairing.onSuccess { parsed ->
            receiverHost.setText(parsed.host)
            receiverPort.setText(parsed.port.toString())
            pairingCode.setText(parsed.code)
            status.text = "تم التحقق من QR. في انتظار موافقتك على مشاركة الشاشة…"
            requestCapture()
        }.onFailure { error ->
            status.text = "QR غير صالح: ${error.message ?: "تعذر قراءة بيانات الاقتران"}"
        }
    }

    private fun handleCapturePermissionResult(resultCode: Int, data: Intent?) {
        if (resultCode != RESULT_OK || data == null) {
            status.text = "تم رفض إذن مشاركة الشاشة. لم يبدأ التسجيل أو البث."
            return
        }
        val host = receiverHost.text.toString().trim()
        val rawPort = receiverPort.text.toString().trim()
        val rawCode = pairingCode.text.toString().trim()
        val allBlank = host.isEmpty() && rawPort.isEmpty() && rawCode.isEmpty()
        val port = if (rawPort.isEmpty() && host.isNotEmpty() && rawCode.isNotEmpty()) DEFAULT_PORT else rawPort.toIntOrNull()
        val code = normalizePairingCode(rawCode)
        if (!allBlank && (host.isEmpty() || port == null || port !in 1..65535 || code == null || !isIpv4Address(host))) {
            status.text = "تغيّرت إعدادات المستقبل أثناء طلب الإذن. تحقق من بيانات الاتصال وأعد المحاولة."
            return
        }
        val remoteEnabled = prefs.getBoolean(KEY_REMOTE, false)
        val service = Intent(this, CaptureService::class.java).apply {
            action = CaptureService.ACTION_START
            putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(CaptureService.EXTRA_RESULT_DATA, data)
            putExtra(CaptureService.EXTRA_QUALITY_PROFILE, selectedProfile().name)
            putExtra(CaptureService.EXTRA_REMOTE_CONTROL_ENABLED, remoteEnabled && !allBlank)
            val sendAudio = systemAudioSwitch.isChecked && !allBlank && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            putExtra(CaptureService.EXTRA_AUDIO_STREAM_ENABLED, sendAudio)
            putExtra(CaptureService.EXTRA_AUDIO_STREAM_BITRATE, selectedAudioProfile().bitrate)
            putExtra(CaptureService.EXTRA_AUDIO_ENHANCEMENT_ENABLED, audioEnhancementSwitch.isChecked)
            putExtra(CaptureService.EXTRA_RECORD_ENABLED, recordSwitch.isChecked)
            if (!allBlank && code != null && port != null) {
                putExtra(CaptureService.EXTRA_RECEIVER_HOST, host)
                putExtra(CaptureService.EXTRA_RECEIVER_PORT, port)
                putExtra(CaptureService.EXTRA_PAIRING_CODE, code)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(service) else startService(service)
        pairingCode.text.clear()
        status.text = if (allBlank) "بدأ تجهيز تسجيل MP4 محلياً. لا يتم إرسال أي شيء عبر الشبكة."
        else if (recordSwitch.isChecked) "جارٍ الاتصال بالمستقبل وبدء تسجيل MP4 محلي…"
        else "جارٍ الاتصال بالمستقبل عبر قناة مشفّرة…"
    }

    private fun startQrScan() {
        runCatching {
            val options = ScanOptions().apply {
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("وجّه الكاميرا نحو رمز B-Link Nova الظاهر على الهاتف المستقبل")
                setBeepEnabled(false)
                setOrientationLocked(false)
            }
            qrScanLauncher.launch(options)
        }.onFailure { error ->
            status.text = "تعذر تشغيل ماسح QR: ${error.message ?: "خطأ في الكاميرا"}"
        }
    }

    @Suppress("DEPRECATION")
    private fun startDiscovery() {
        if (discoveryListener != null) {
            stopDiscovery()
            // Do not label cached discoveries as currently available after the
            // scanner has been stopped; a device may already have left the LAN.
            discoveryStatus.text = "توقف البحث. أعد البحث للتحقق من الأجهزة المتاحة أو استخدم QR."
            return
        }
        val manager = getSystemService(NSD_SERVICE) as? NsdManager
        if (manager == null) {
            discoveryStatus.text = "خدمة اكتشاف الأجهزة غير متاحة على هذا الهاتف. استخدم QR بدلاً منها."
            return
        }
        nsdManager = manager
        clearDiscoveredReceivers()
        resolvingServiceNames.clear()
        activeNsdServiceNames.clear()
        pendingNsdResolves.clear()
        resolvingNsdServiceName = null
        discoveryStatus.text = "جارٍ البحث عن مستقبلات B-Link Nova على الشبكة المحلية…"
        discoveryButton?.text = "إيقاف البحث"
        val generation = ++discoveryGeneration
        runCatching {
            val wifi = getSystemService(WIFI_SERVICE) as? WifiManager
            multicastLock = wifi?.createMulticastLock("BLink-Nsd-Discovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onFailure {
            discoveryStatus.text = "تعذر تفعيل استقبال multicast؛ قد لا تظهر الأجهزة. جرّب QR."
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                runOnUiThread {
                    if (generation == discoveryGeneration && discoveryListener === this) {
                        discoveryStatus.text = "البحث نشط. تأكد أن الهاتفين على الشبكة نفسها."
                    }
                }
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (generation != discoveryGeneration || discoveryListener !== this) return
                val foundType = serviceInfo.serviceType?.trim()?.trimEnd('.') ?: return
                if (!foundType.equals(NSD_SERVICE_TYPE.trimEnd('.'), ignoreCase = true)) return
                // Service names originate on the LAN; strip control characters and
                // cap their display size before they reach dynamic Android views.
                val name = safeNsdServiceName(serviceInfo.serviceName)
                if (name.isBlank()) return
                runOnUiThread {
                    if (generation != discoveryGeneration || discoveryListener !== this) return@runOnUiThread
                    activeNsdServiceNames.add(name)
                    if (resolvingNsdServiceName == name) {
                        // If a service disappears and reappears while its old
                        // resolve is in flight, retain a fresh resolve request.
                        if (pendingNsdResolves.none { it.serviceName == name }) {
                            pendingNsdResolves.addLast(serviceInfo)
                        }
                    } else if (resolvingServiceNames.add(name)) {
                        pendingNsdResolves.addLast(serviceInfo)
                        resolveNextDiscoveredService(manager, generation)
                    }
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                if (generation != discoveryGeneration) return
                val lostName = safeNsdServiceName(serviceInfo.serviceName)
                runOnUiThread {
                    if (generation != discoveryGeneration || discoveryListener !== this) return@runOnUiThread
                    activeNsdServiceNames.remove(lostName)
                    pendingNsdResolves.removeAll { it.serviceName == lostName }
                    if (resolvingNsdServiceName != lostName) resolvingServiceNames.remove(lostName)
                    val expired = discoveredReceivers.filterValues { it.name == lostName }.keys.toList()
                    expired.forEach(discoveredReceivers::remove)
                    renderDiscoveredDevices()
                }
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                runOnUiThread {
                    if (generation == discoveryGeneration) {
                        discoveryStatus.text = "فشل بدء البحث (رمز $errorCode). تحقق من Wi-Fi ثم أعد المحاولة."
                        stopDiscovery()
                    }
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                runOnUiThread {
                    if (generation == discoveryGeneration) {
                        discoveryStatus.text = "تعذر إيقاف البحث (رمز $errorCode). أعد فتح الشاشة لإعادة ضبط الخدمة."
                        discoveryListener = null
                        nsdManager = null
                        discoveryGeneration++
                        resolvingServiceNames.clear()
                        activeNsdServiceNames.clear()
                        pendingNsdResolves.clear()
                        resolvingNsdServiceName = null
                        clearDiscoveredReceivers()
                        releaseMulticastLock()
                        discoveryButton?.text = "البحث عن أجهزة B-Link Nova"
                    }
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                runOnUiThread {
                    if (generation == discoveryGeneration && discoveryListener === this) {
                        // A platform-initiated stop is terminal for this listener.
                        // Reset it so the button really starts a new discovery session.
                        discoveryListener = null
                        nsdManager = null
                        discoveryGeneration++
                        resolvingServiceNames.clear()
                        activeNsdServiceNames.clear()
                        pendingNsdResolves.clear()
                        resolvingNsdServiceName = null
                        clearDiscoveredReceivers()
                        releaseMulticastLock()
                        discoveryStatus.text = "انتهى البحث. اضغط لإعادة البحث أو استخدم QR."
                        discoveryButton?.text = "إعادة البحث عن أجهزة B-Link Nova"
                    }
                }
            }
        }
        discoveryListener = listener
        runCatching { manager.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { error ->
                discoveryStatus.text = "تعذر بدء اكتشاف الأجهزة: ${error.message ?: "خطأ شبكة"}"
                stopDiscovery()
            }
    }

    /** Android NSD resolution is serialized to avoid overlapping resolver requests. */
    @Suppress("DEPRECATION")
    private fun resolveNextDiscoveredService(manager: NsdManager, generation: Int) {
        if (generation != discoveryGeneration || resolvingNsdServiceName != null) return
        val service = pendingNsdResolves.pollFirst() ?: return
        val name = safeNsdServiceName(service.serviceName)
        if (name.isBlank()) {
            resolveNextDiscoveredService(manager, generation)
            return
        }
        resolvingNsdServiceName = name
        val listener = object : NsdManager.ResolveListener {
            private fun complete() {
                runOnUiThread {
                    if (generation != discoveryGeneration || resolvingNsdServiceName != name) return@runOnUiThread
                    resolvingNsdServiceName = null
                    resolvingServiceNames.remove(name)
                    resolveNextDiscoveredService(manager, generation)
                }
            }

            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                runOnUiThread {
                    if (generation == discoveryGeneration && activeNsdServiceNames.contains(name)) {
                        discoveryStatus.text = "تعذر حل عنوان $name (رمز $errorCode)."
                    }
                }
                complete()
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
                val ip = (info.host as? Inet4Address)?.hostAddress
                val resolvedPort = info.port
                runOnUiThread {
                    if (generation != discoveryGeneration || resolvingNsdServiceName != name) return@runOnUiThread
                    val reappearedWhileResolving = pendingNsdResolves.any { it.serviceName == name }
                    if (activeNsdServiceNames.contains(name) && !reappearedWhileResolving &&
                        !ip.isNullOrBlank() && isPrivateIpv4Address(ip) && resolvedPort in 1..65535) {
                        // One row per advertised service. Replace its endpoint if
                        // DHCP/network routing changed instead of showing duplicates.
                        discoveredReceivers[name] = DiscoveredReceiver(name, ip, resolvedPort)
                        renderDiscoveredDevices()
                    }
                    resolvingNsdServiceName = null
                    resolvingServiceNames.remove(name)
                    resolveNextDiscoveredService(manager, generation)
                }
            }
        }
        runCatching { manager.resolveService(service, listener) }.onFailure {
            if (generation == discoveryGeneration && resolvingNsdServiceName == name) {
                resolvingNsdServiceName = null
                resolvingServiceNames.remove(name)
                discoveryStatus.text = "تعذر الاستعلام عن جهاز مكتشف. ما زال الاقتران عبر QR متاحاً."
                resolveNextDiscoveredService(manager, generation)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun stopDiscovery() {
        // Invalidate pending resolve callbacks before stopping the platform listener.
        discoveryGeneration++
        val manager = nsdManager
        val listener = discoveryListener
        discoveryListener = null
        nsdManager = null
        resolvingServiceNames.clear()
        activeNsdServiceNames.clear()
        pendingNsdResolves.clear()
        resolvingNsdServiceName = null
        clearDiscoveredReceivers()
        if (manager != null && listener != null) runCatching { manager.stopServiceDiscovery(listener) }
        releaseMulticastLock()
        discoveryButton?.text = "البحث عن أجهزة B-Link Nova"
    }

    private fun clearDiscoveredReceivers() {
        discoveredReceivers.clear()
        if (::discoveredDevices.isInitialized) discoveredDevices.removeAllViews()
    }

    private fun safeNsdServiceName(value: String?): String =
        value?.filterNot { it.isISOControl() }?.trim()?.take(64).orEmpty()

    private fun releaseMulticastLock() {
        runCatching { multicastLock?.let { if (it.isHeld) it.release() } }
        multicastLock = null
    }

    private fun addDiscoveredDevice(device: DiscoveredReceiver) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = rounded(Color.rgb(25, 42, 62), 12)
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(text(device.name, 13f, Color.WHITE, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        titleRow.addView(text(if (device.name.startsWith("B-Link-PC-", true)) "COMPUTER" else "ANDROID", 9f, ACCENT, true))
        row.addView(titleRow)
        row.addView(text("${device.host}:${device.port}", 11f, MUTED).apply {
            textDirection = View.TEXT_DIRECTION_LTR
            setPadding(0, dp(3), 0, dp(2))
        })
        row.addView(actionButton("اختيار الجهاز ثم مسح QR", ACCENT) {
            receiverHost.setText(device.host)
            receiverPort.setText(device.port.toString())
            status.text = "تم اختيار ${device.name}. امسح QR الظاهر على هذا المستقبل لإثبات رمز الاقتران."
            startQrScan()
        }, matchWrap(5))
        discoveredDevices.addView(row, matchWrap(7))
    }

    private fun renderDiscoveredDevices() {
        discoveredDevices.removeAllViews()
        if (discoveredReceivers.isEmpty()) {
            discoveryStatus.text = "لا توجد أجهزة B-Link ظاهرة حالياً. يمكن استخدام QR أو الاتصال اليدوي."
            return
        }
        discoveryStatus.text = "تم العثور على ${discoveredReceivers.size} جهاز (هاتف أو حاسوب). اختر المستقبل ثم امسح QR الخاص به."
        discoveredReceivers.values.sortedBy { it.name.lowercase() }.forEach(::addDiscoveredDevice)
    }

    private fun isPrivateIpv4Address(value: String): Boolean {
        if (!isIpv4Address(value)) return false
        val octets = value.split('.').map { it.toInt() }
        return octets[0] == 10 ||
            (octets[0] == 172 && octets[1] in 16..31) ||
            (octets[0] == 192 && octets[1] == 168)
    }

    private fun selectedProfile(): VideoQualityProfile =
        VideoQualityProfile.values().getOrElse(qualitySpinner.selectedItemPosition) { VideoQualityProfile.BALANCED }

    private fun selectedAudioProfile(): AudioStreamProfile =
        AudioStreamProfile.values().getOrElse(audioQualitySpinner.selectedItemPosition) { AudioStreamProfile.BALANCED }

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

    /** Make optional settings cards expandable so the first-run screen stays compact. */
    private fun makeCollapsible(card: LinearLayout, initiallyExpanded: Boolean) {
        val header = card.getChildAt(0) as? TextView ?: return
        val title = header.text.toString()
        val body = (1 until card.childCount).map { card.getChildAt(it) }
        var expanded = initiallyExpanded
        fun render() {
            header.text = "$title   ${if (expanded) "⌃" else "⌄"}"
            header.contentDescription = if (expanded) "$title، إخفاء الإعدادات" else "$title، إظهار الإعدادات"
            body.forEach { it.visibility = if (expanded) View.VISIBLE else View.GONE }
        }
        header.isClickable = true
        header.isFocusable = true
        header.setPadding(dp(2), dp(4), dp(2), dp(8))
        header.setOnClickListener {
            expanded = !expanded
            render()
        }
        render()
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(15), dp(16), dp(15))
        background = rounded(CARD, 18)
    }

    private fun input(hintText: String, type: Int): EditText = EditText(this).apply {
        hint = hintText
        setHintTextColor(MUTED)
        setTextColor(Color.WHITE)
        textSize = 14f
        inputType = type
        setSingleLine(true)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = rounded(Color.rgb(24, 36, 54), 10)
    }

    private fun text(value: String, size: Float, color: Int, bold: Boolean = false): TextView = TextView(this).apply {
        text = value
        textSize = maxOf(size, 12f)
        setTextColor(if (color == MUTED) 0xFFB8C7D9.toInt() else color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun actionButton(label: String, color: Int, action: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 15f
        setTextColor(Color.WHITE)
        background = rounded(color, 14)
        minHeight = dp(52)
        setPadding(dp(14), dp(9), dp(14), dp(9))
        setOnClickListener { action() }
    }

    private fun rounded(color: Int, radius: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun matchWrap(top: Int = 0) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { if (top > 0) topMargin = dp(top) }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val REQUEST_CAPTURE = 4107
        private const val DEFAULT_PORT = 47000
        private const val NSD_SERVICE_TYPE = "_blink._udp."
        private const val PREFS = "blink_settings"
        private const val KEY_QUALITY = "quality_profile"
        private const val KEY_NOTIFICATION_PERMISSION_ASKED = "notification_permission_asked"
        private const val KEY_REMOTE = "remote_control_enabled"
        private const val KEY_SOUND = "sound_alerts_enabled"
        private const val KEY_AUDIO_STREAM = "system_audio_stream_enabled"
        private const val KEY_AUDIO_PROFILE = "system_audio_stream_profile"
        private const val KEY_AUDIO_ENHANCEMENT = "system_audio_enhancement_enabled"
        private const val KEY_RECORD = "record_mp4_enabled"
        private const val KEY_RECEIVER_HOST = "last_receiver_host"
        private const val KEY_RECEIVER_PORT = "last_receiver_port"
        private const val CARD = 0xFF142236.toInt()
        private const val MUTED = 0xFFB8C7D9.toInt()
        private const val ACCENT = 0xFF20BFD8.toInt()
        private const val WARNING = 0xFFFFC16B.toInt()
    }
}
