package com.click160.diag

import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.view.Gravity
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        private const val ACTION_USB_PERMISSION = "com.click160.diag.USB_PERMISSION"
    }

    private lateinit var usbManager: UsbManager
    private var serialPort: UsbSerialPort? = null
    private var protocol: HondaKlineProtocol? = null
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private lateinit var tvStatus: TextView
    private lateinit var tvEcmId: TextView
    private lateinit var tvDtcResult: TextView
    private lateinit var tvLog: TextView
    private lateinit var btnConnect: Button
    private lateinit var btnReadDtc: Button
    private lateinit var btnResetEcm: Button

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_USB_PERMISSION) {
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                }
                if (granted && device != null) {
                    openAndInitDevice(device)
                } else {
                    appendLog("❌ ผู้ใช้ปฏิเสธสิทธิ์ USB OTG")
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        buildUi()

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        ContextCompat.registerReceiver(this, usbReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        closePort()
        ioExecutor.shutdownNow()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#121212"))
            setPadding(36, 64, 36, 36)
        }

        val title = TextView(this).apply {
            text = "CLICK 160 K-LINE DIAG"
            textSize = 22f
            setTextColor(Color.parseColor("#FF5252"))
            typeface = Typeface.DEFAULT_BOLD
        }
        root.addView(title)

        tvStatus = TextView(this).apply {
            text = "สถานะ: ยังไม่เชื่อมต่อสาย FTDI K-Line"
            textSize = 15f
            setTextColor(Color.parseColor("#FFD740"))
            setPadding(0, 12, 0, 4)
        }
        root.addView(tvStatus)

        tvEcmId = TextView(this).apply {
            text = "ECM ID: -"
            textSize = 14f
            setTextColor(Color.parseColor("#B0BEC5"))
            setPadding(0, 0, 0, 24)
        }
        root.addView(tvEcmId)

        btnConnect = makeButton("1. เชื่อมต่อกล่อง (Init K-Line)", "#1976D2") {
            connectUsb()
        }
        root.addView(btnConnect)

        btnReadDtc = makeButton("2. เช็คโค้ด (Read DTC)", "#00897B") {
            runReadDtc()
        }.apply { isEnabled = false }
        root.addView(btnReadDtc)

        btnResetEcm = makeButton("3. ลบโค้ด & Reset ECM", "#D32F2F") {
            confirmResetEcm()
        }.apply { isEnabled = false }
        root.addView(btnResetEcm)

        val lblDtc = TextView(this).apply {
            text = "ผลการเช็คโค้ด (DTC):"
            textSize = 15f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 24, 0, 8)
        }
        root.addView(lblDtc)

        tvDtcResult = TextView(this).apply {
            text = "กด \"เช็คโค้ด\" หลังเชื่อมต่อสำเร็จ"
            textSize = 14f
            setTextColor(Color.parseColor("#E0E0E0"))
            setBackgroundColor(Color.parseColor("#1E1E1E"))
            setPadding(24, 24, 24, 24)
            minLines = 5
            maxLines = 8
            movementMethod = ScrollingMovementMethod()
        }
        root.addView(tvDtcResult)

        val lblLog = TextView(this).apply {
            text = "Raw K-Line Log (TX / RX):"
            textSize = 13f
            setTextColor(Color.parseColor("#90A4AE"))
            setPadding(0, 20, 0, 6)
        }
        root.addView(lblLog)

        tvLog = TextView(this).apply {
            text = ""
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#80CBC4"))
            setBackgroundColor(Color.parseColor("#0A0A0A"))
            setPadding(20, 16, 20, 16)
            movementMethod = ScrollingMovementMethod()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        root.addView(tvLog)

        setContentView(root)
    }

    private fun makeButton(label: String, colorHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 16f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor(colorHex))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 18
            }
            setOnClickListener { onClick() }
        }
    }

    private fun connectUsb() {
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        if (drivers.isEmpty()) {
            appendLog("❌ ไม่พบสาย USB FTDI OTG (เช็คเปิด OTG ในมือถือ)")
            tvStatus.text = "สถานะ: ไม่พบสาย USB OTG"
            return
        }
        val device = drivers[0].device
        if (!usbManager.hasPermission(device)) {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else 0
            val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION), flags)
            usbManager.requestPermission(device, pi)
            appendLog("กำลังขอสิทธิ์เข้าถึง USB...")
        } else {
            openAndInitDevice(device)
        }
    }

    private fun openAndInitDevice(device: UsbDevice) {
        setButtonsBusy(true)
        ioExecutor.execute {
            try {
                closePort()
                val driver = UsbSerialProber.getDefaultProber().probeDevice(device)
                    ?: throw IllegalStateException("ไม่พบไดรเวอร์สำหรับชิป USB นี้")
                val conn = usbManager.openDevice(driver.device)
                    ?: throw IllegalStateException("เปิดพอร์ต USB ไม่สำเร็จ")

                val port = driver.ports[0]
                port.open(conn)
                serialPort = port

                val proto = HondaKlineProtocol(port) { msg -> appendLog(msg) }
                protocol = proto

                val ok = proto.initSession()
                val ecmId = if (ok) proto.readEcmId() else null

                runOnUiThread {
                    if (ok) {
                        tvStatus.text = "สถานะ: เชื่อมต่อ K-Line สำเร็จ (10400 bps)"
                        tvStatus.setTextColor(Color.parseColor("#69F0AE"))
                        tvEcmId.text = "ECM ID: ${ecmId ?: "ไม่ระบุ"}"
                        btnReadDtc.isEnabled = true
                        btnResetEcm.isEnabled = true
                    } else {
                        tvStatus.text = "สถานะ: ปลุกกล่องไม่สำเร็จ"
                        tvStatus.setTextColor(Color.parseColor("#FF5252"))
                    }
                    btnConnect.isEnabled = true
                }
            } catch (e: Exception) {
                appendLog("❌ Error: ${e.message}")
                runOnUiThread {
                    tvStatus.text = "สถานะ: เกิดข้อผิดพลาดในการเชื่อมต่อ"
                    btnConnect.isEnabled = true
                }
            }
        }
    }

    private fun runReadDtc() {
        val proto = protocol ?: return
        setButtonsBusy(true)
        ioExecutor.execute {
            // ปลุกซ้ำอัตโนมัติเผื่อเกิน 2 วินาทีแล้วกล่องหลับ
            proto.initSession()
            val list = proto.readAllDtc()
            runOnUiThread {
                if (list.isEmpty()) {
                    tvDtcResult.text = "✅ ไม่พบโค้ดผิดปกติ (0 DTC)\nทั้งโค้ดปัจจุบันและโค้ดประวัติสะอาดปกติ"
                    tvDtcResult.setTextColor(Color.parseColor("#69F0AE"))
                } else {
                    val sb = StringBuilder()
                    list.forEach { dtc ->
                        sb.append("• [${dtc.code}] (${dtc.type})\n  ${dtc.description}\n\n")
                    }
                    tvDtcResult.text = sb.toString().trim()
                    tvDtcResult.setTextColor(Color.parseColor("#FF8A80"))
                }
                setButtonsBusy(false)
            }
        }
    }

    private fun confirmResetEcm() {
        AlertDialog.Builder(this)
            .setTitle("ยืนยันการลบโค้ด & Reset ECM")
            .setMessage(
                "ก่อนกดยืนยัน กรุณาตรวจสอบ:\n" +
                "1. ดับเครื่องยนต์สนิท\n" +
                "2. บิดสวิตช์กุญแจไปที่ ON\n" +
                "3. ห้ามบิดคันเร่ง\n\n" +
                "ระบบจะลบโค้ดค้างและล้างค่าเรียนรู้กล่อง (Learned Values) ทั้งหมด"
            )
            .setPositiveButton("ดำเนินการ Reset") { _, _ -> runResetEcm() }
            .setNegativeButton("ยกเลิก", null)
            .show()
    }

    private fun runResetEcm() {
        val proto = protocol ?: return
        setButtonsBusy(true)
        ioExecutor.execute {
            proto.initSession()
            val ok = proto.resetEcmAndClearDtc()
            runOnUiThread {
                if (ok) {
                    tvDtcResult.text =
                        "✅ ลบโค้ดและ Reset ECM สำเร็จ!\n\n" +
                        "ขั้นตอนถัดไป:\n" +
                        "1. บิดกุญแจ OFF รอ 10 วินาที\n" +
                        "2. บิดกุญแจ ON แล้วสตาร์ทเดินเบา 5–10 นาที (ห้ามเบิ้ล) เพื่อให้กล่องเรียนรู้รอบเดินเบาใหม่"
                    tvDtcResult.setTextColor(Color.parseColor("#69F0AE"))
                } else {
                    tvDtcResult.text = "❌ Reset ไม่สำเร็จ เช็ค Raw Log ด้านล่างและลองเชื่อมต่อใหม่"
                    tvDtcResult.setTextColor(Color.parseColor("#FF5252"))
                }
                setButtonsBusy(false)
            }
        }
    }

    private fun setButtonsBusy(busy: Boolean) {
        btnConnect.isEnabled = !busy
        btnReadDtc.isEnabled = !busy && protocol != null
        btnResetEcm.isEnabled = !busy && protocol != null
    }

    private fun appendLog(msg: String) {
        val line = "[${timeFmt.format(Date())}] $msg\n"
        runOnUiThread {
            tvLog.append(line)
            val scrollAmount = tvLog.layout?.let {
                it.getLineTop(tvLog.lineCount) - tvLog.height
            } ?: 0
            if (scrollAmount > 0) tvLog.scrollTo(0, scrollAmount)
        }
    }

    private fun closePort() {
        try { serialPort?.close() } catch (_: Exception) {}
        serialPort = null
        protocol = null
    }
}
