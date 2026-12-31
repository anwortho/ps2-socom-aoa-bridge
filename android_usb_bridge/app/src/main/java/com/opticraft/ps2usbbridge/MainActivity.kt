package com.opticraft.ps2usbbridge

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private companion object {
        const val ACTION_USB_PERMISSION = "com.opticraft.ps2usbbridge.USB_PERMISSION"
        val CHUNKS = intArrayOf(384, 512, 1024, 1400)
        val RX_BUFS = intArrayOf(2048, 4096, 8192, 16384)
        val CONN_TOS = intArrayOf(8000, 15000, 25000, 40000)
        val READ_TOS = intArrayOf(20000, 45000, 90000)
        val DNS_PRESETS = arrayOf(
            "67.222.156.250" to "PS Rewired",
            "45.7.228.197" to "PS2 Online",
            "8.8.8.8" to "Google DNS"
        )
    }

    private lateinit var tvStatus: TextView
    private lateinit var tvStats: TextView
    private lateinit var tvLog: TextView
    private lateinit var btnCloseSockets: Button
    private lateinit var btnCycleDns: Button
    private lateinit var btnModeAuto: Button
    private lateinit var btnMode125: Button
    private lateinit var btnMode189: Button
    private lateinit var btnCycleChunk: Button
    private lateinit var btnCycleRxBuf: Button
    private lateinit var btnCycleConnTo: Button
    private lateinit var btnCycleReadTo: Button
    private lateinit var btnToggleEntities: Button
    private lateinit var btnToggleLowRam: Button
    private lateinit var btnClearCache: Button
    private lateinit var btnResetStats: Button
    private lateinit var btnDisconnect: Button
    private lateinit var usbManager: UsbManager
    private val uiHandler = Handler(Looper.getMainLooper())

    private val uiRefresh = object : Runnable {
        override fun run() {
            tvStatus.text = UsbBridgeService.statusText.get()
            val txKb = UsbBridgeService.txBytes.get() / 1024
            val rxKb = UsbBridgeService.rxBytes.get() / 1024
            val am = getSystemService(ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            val freeMb = mi.availMem / (1024 * 1024)
            tvStats.text = "الاتصالات: ${UsbBridgeService.activeSockets.get()}/8 | " +
                "إرسال: ${txKb} KB | استقبال: ${rxKb} KB\n" +
                "SLiRP ETH: RX ${UsbBridgeService.ethRxFrames.get()} / TX ${UsbBridgeService.ethTxFrames.get()} | " +
                "DNS: ${UsbBridgeService.dnsRedirects.get()} | رام: ${freeMb} MB"
            tvLog.text = UsbBridgeService.getLogText()
            uiHandler.postDelayed(this, 600)
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val accessory: UsbAccessory? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
                    }
                    if (granted && accessory != null) {
                        startBridgeService(accessory)
                    } else {
                        UsbBridgeService.statusText.set("تم رفض إذن USB")
                        UsbBridgeService.addLog("تم رفض إذن USB")
                    }
                }
                UsbManager.ACTION_USB_ACCESSORY_DETACHED -> {
                    stopService(Intent(this@MainActivity, UsbBridgeService::class.java).apply {
                        action = UsbBridgeService.ACTION_STOP
                    })
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val pm = getSystemService(PowerManager::class.java)
                if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
                    val battIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(battIntent)
                }
            }
        } catch (_: Exception) {}

        tvStatus = findViewById(R.id.tvStatus)
        tvStats = findViewById(R.id.tvStats)
        tvLog = findViewById(R.id.tvLog)
        btnCloseSockets = findViewById(R.id.btnCloseSockets)
        btnCycleDns = findViewById(R.id.btnCycleDns)
        btnModeAuto = findViewById(R.id.btnModeAuto)
        btnMode125 = findViewById(R.id.btnMode125)
        btnMode189 = findViewById(R.id.btnMode189)
        btnCycleChunk = findViewById(R.id.btnCycleChunk)
        btnCycleRxBuf = findViewById(R.id.btnCycleRxBuf)
        btnCycleConnTo = findViewById(R.id.btnCycleConnTo)
        btnCycleReadTo = findViewById(R.id.btnCycleReadTo)
        btnToggleEntities = findViewById(R.id.btnToggleEntities)
        btnToggleLowRam = findViewById(R.id.btnToggleLowRam)
        btnClearCache = findViewById(R.id.btnClearCache)
        btnResetStats = findViewById(R.id.btnResetStats)
        btnDisconnect = findViewById(R.id.btnDisconnect)
        usbManager = getSystemService(USB_SERVICE) as UsbManager

        btnCloseSockets.setOnClickListener { UsbBridgeService.forceCloseAllSockets() }

        btnCycleDns.setOnClickListener {
            val cur = UsbBridgeService.redirectDnsIp.get()
            val idx = DNS_PRESETS.indexOfFirst { it.first == cur }.let { if (it < 0) 0 else (it + 1) % DNS_PRESETS.size }
            UsbBridgeService.updateRedirectDns(DNS_PRESETS[idx].first)
            updateOptionButtons()
        }

        btnModeAuto.setOnClickListener {
            UsbBridgeService.protocolMode.set(UsbBridgeService.PROTO_AUTO)
            UsbBridgeService.addLog("الوضع: تلقائي")
            updateOptionButtons()
        }
        btnMode125.setOnClickListener {
            UsbBridgeService.protocolMode.set(UsbBridgeService.PROTO_FORCE_125)
            UsbBridgeService.addLog("الوضع: 1.2.5 فقط")
            updateOptionButtons()
        }
        btnMode189.setOnClickListener {
            UsbBridgeService.protocolMode.set(UsbBridgeService.PROTO_FORCE_189)
            UsbBridgeService.addLog("الوضع: 1.8.9 فقط")
            updateOptionButtons()
        }

        btnCycleChunk.setOnClickListener {
            val cur = UsbBridgeService.usbChunkSize.get()
            val idx = CHUNKS.indexOf(cur).let { if (it < 0) 2 else (it + 1) % CHUNKS.size }
            UsbBridgeService.usbChunkSize.set(CHUNKS[idx])
            UsbBridgeService.addLog("حجم دفعة USB → ${CHUNKS[idx]} B")
            updateOptionButtons()
        }

        btnCycleRxBuf.setOnClickListener {
            val cur = UsbBridgeService.tcpRxBufferSize.get()
            val idx = RX_BUFS.indexOf(cur).let { if (it < 0) 2 else (it + 1) % RX_BUFS.size }
            UsbBridgeService.tcpRxBufferSize.set(RX_BUFS[idx])
            UsbBridgeService.addLog("مخزن TCP → ${RX_BUFS[idx] / 1024} KB")
            updateOptionButtons()
        }

        btnCycleConnTo.setOnClickListener {
            val cur = UsbBridgeService.connectTimeoutMs.get()
            val idx = CONN_TOS.indexOf(cur).let { if (it < 0) 1 else (it + 1) % CONN_TOS.size }
            UsbBridgeService.connectTimeoutMs.set(CONN_TOS[idx])
            UsbBridgeService.addLog("مهلة الاتصال → ${CONN_TOS[idx] / 1000}ث")
            updateOptionButtons()
        }

        btnCycleReadTo.setOnClickListener {
            val cur = UsbBridgeService.readTimeoutMs.get()
            val idx = READ_TOS.indexOf(cur).let { if (it < 0) 1 else (it + 1) % READ_TOS.size }
            UsbBridgeService.readTimeoutMs.set(READ_TOS[idx])
            UsbBridgeService.addLog("مهلة القراءة → ${READ_TOS[idx] / 1000}ث")
            updateOptionButtons()
        }

        btnToggleEntities.setOnClickListener {
            val next = !UsbBridgeService.translateEntities.get()
            UsbBridgeService.translateEntities.set(next)
            UsbBridgeService.addLog("الكيانات/اللاعبون: ${if (next) "مفعّل" else "متوقف"}")
            updateOptionButtons()
        }

        btnToggleLowRam.setOnClickListener {
            val next = !UsbBridgeService.lowRamMode.get()
            UsbBridgeService.lowRamMode.set(next)
            UsbBridgeService.addLog("توفير الرام: ${if (next) "مفعّل" else "متوقف"}")
            updateOptionButtons()
        }

        btnClearCache.setOnClickListener { UsbBridgeService.clearServerCache() }
        btnResetStats.setOnClickListener { UsbBridgeService.resetCounters() }

        btnDisconnect.setOnClickListener {
            startService(Intent(this, UsbBridgeService::class.java).apply {
                action = UsbBridgeService.ACTION_STOP
            })
        }

        updateOptionButtons()

        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
        }
        ContextCompat.registerReceiver(this, usbReceiver, filter, ContextCompat.RECEIVER_EXPORTED)

        handleAccessoryIntent(intent)
    }

    private fun updateOptionButtons() {
        val curDns = UsbBridgeService.redirectDnsIp.get()
        val dnsLabel = DNS_PRESETS.firstOrNull { it.first == curDns }?.second ?: "مخصّص"
        btnCycleDns.text = "سيرفر DNS: $dnsLabel ($curDns)"

        val m = UsbBridgeService.protocolMode.get()
        btnModeAuto.alpha = if (m == UsbBridgeService.PROTO_AUTO) 1.0f else 0.5f
        btnMode125.alpha = if (m == UsbBridgeService.PROTO_FORCE_125) 1.0f else 0.5f
        btnMode189.alpha = if (m == UsbBridgeService.PROTO_FORCE_189) 1.0f else 0.5f

        val ch = UsbBridgeService.usbChunkSize.get()
        val chLabel = when (ch) {
            1400 -> "أقصى سرعة"
            1024 -> "سريع"
            512 -> "متوازن"
            else -> "توفير رام"
        }
        btnCycleChunk.text = "حجم دفعة USB: $ch B ($chLabel)"
        btnCycleRxBuf.text = "مخزن القراءة TCP: ${UsbBridgeService.tcpRxBufferSize.get() / 1024} KB"
        btnCycleConnTo.text = "مهلة اتصال: ${UsbBridgeService.connectTimeoutMs.get() / 1000}ث"
        btnCycleReadTo.text = "مهلة قراءة: ${UsbBridgeService.readTimeoutMs.get() / 1000}ث"
        btnToggleEntities.text = "اللاعبون والكيانات (1.8.9): ${if (UsbBridgeService.translateEntities.get()) "مفعّل" else "متوقف"}"
        btnToggleLowRam.text = "وضع توفير الرام (PS2 Slim): ${if (UsbBridgeService.lowRamMode.get()) "مفعّل" else "متوقف"}"
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleAccessoryIntent(intent)
    }

    private fun handleAccessoryIntent(intent: Intent?) {
        val attached: UsbAccessory? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
        }
        val list = usbManager.accessoryList
        val target = attached ?: list?.firstOrNull()
        if (target == null) {
            if (!UsbBridgeService.isConnected.get()) {
                UsbBridgeService.addLog("لم يُكتشف ملحق PS2 USB (تأكد من الكابل/AOA)")
            }
            return
        }

        if (usbManager.hasPermission(target)) {
            startBridgeService(target)
        } else {
            val permFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val permIntent = Intent(ACTION_USB_PERMISSION).apply {
                setPackage(packageName)
            }
            val pi = PendingIntent.getBroadcast(this, 0, permIntent, permFlags)
            UsbBridgeService.statusText.set("جاري طلب إذن USB...")
            UsbBridgeService.addLog("تم اكتشاف PS2 — طلب إذن USB")
            usbManager.requestPermission(target, pi)
        }
    }

    private fun startBridgeService(accessory: UsbAccessory) {
        val svcIntent = Intent(this, UsbBridgeService::class.java).apply {
            action = UsbBridgeService.ACTION_START
            putExtra(UsbBridgeService.EXTRA_ACCESSORY, accessory)
        }
        ContextCompat.startForegroundService(this, svcIntent)
    }

    override fun onResume() {
        super.onResume()
        uiHandler.post(uiRefresh)
        if (!UsbBridgeService.isConnected.get()) handleAccessoryIntent(intent)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(uiRefresh)
        super.onPause()
    }

    override fun onDestroy() {
        unregisterReceiver(usbReceiver)
        super.onDestroy()
    }
}
