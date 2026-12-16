package com.click160.diag

import com.hoho.android.usbserial.driver.UsbSerialPort
import java.io.ByteArrayOutputStream

data class DtcItem(
    val code: String,
    val type: String,
    val description: String
)

class HondaKlineProtocol(
    private val port: UsbSerialPort,
    private val onLog: (String) -> Unit
) {

    companion object {
        private const val BAUD_RATE = 10400

        // ตารางแปลโค้ด DTC ยอดนิยมสำหรับ Honda Click 160 / PGM-FI
        val DTC_MAP = mapOf(
            "1-1" to "MAP Sensor แรงดันต่ำผิดปกติ (สายขาด/หลวม)",
            "1-2" to "MAP Sensor แรงดันสูงผิดปกติ (เซนเซอร์เสีย/ช็อต)",
            "7-1" to "ECT Sensor (ความร้อนน้ำ) แรงดันต่ำ",
            "7-2" to "ECT Sensor (ความร้อนน้ำ) แรงดันสูง (ลืมเสียบปลั๊ก/สายขาด)",
            "8-1" to "TP Sensor (เรือนลิ้นเร่ง) แรงดันต่ำ",
            "8-2" to "TP Sensor (เรือนลิ้นเร่ง) แรงดันสูง",
            "9-1" to "IAT Sensor (อุณหภูมิอากาศ) แรงดันต่ำ",
            "9-2" to "IAT Sensor (อุณหภูมิอากาศ) แรงดันสูง",
            "11-1" to "VS Sensor (เซนเซอร์ความเร็วล้อ) ผิดปกติ",
            "12-1" to "หัวฉีดน้ำมันเชื้อเพลิง (Injector) วงจรผิดปกติ",
            "21-1" to "O2 Sensor (ออกซิเจนเซนเซอร์ท่อไอเสีย) ผิดปกติ",
            "29-1" to "IACV (วาล์วคุมรอบเดินเบา) วงจรผิดปกติ",
            "33-2" to "หน่วยความจำ EEPROM ในกล่อง ECM ผิดปกติ",
            "52-1" to "CKP Sensor (เซนเซอร์เพลาข้อเหวี่ยง/พัลเซอร์) ไม่มีสัญญาณ",
            "52-2" to "CKP Sensor สัญญาณเพี้ยน/หลุดจังหวะ",
            "54-1" to "Bank Angle Sensor (เซนเซอร์เอียงรถ) ผิดปกติ",
            "86-1" to "การสื่อสารเรือนไมล์/Speedometer ผิดปกติ",
            "91-1" to "คอยล์จุดระเบิด (Ignition Coil) วงจรผิดปกติ"
        )
    }

    /** คำนวณ Checksum แบบ Honda K-Line: (0x100 - (sum & 0xFF)) & 0xFF */
    fun buildFrame(vararg payload: Int): ByteArray {
        val out = ByteArray(payload.size + 1)
        var sum = 0
        for (i in payload.indices) {
            val v = payload[i] and 0xFF
            out[i] = v.toByte()
            sum += v
        }
        out[payload.size] = ((0x100 - (sum and 0xFF)) and 0xFF).toByte()
        return out
    }

    private fun isValidChecksum(frame: ByteArray): Boolean {
        if (frame.size < 4) return false
        var sum = 0
        for (b in frame) sum += (b.toInt() and 0xFF)
        return (sum and 0xFF) == 0
    }

    private fun ByteArray.toHex(): String =
        joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    /** ส่งข้อมูลและรับคำตอบ พร้อมตัด Echo ของสายเดี่ยว K-Line */
    private fun transceive(tx: ByteArray, waitMs: Int = 350): ByteArray {
        try {
            port.purgeHwBuffers(true, true)
        } catch (_: Exception) {}

        onLog("TX >> ${tx.toHex()}")
        port.write(tx, 300)

        val buf = ByteArray(128)
        val raw = ByteArrayOutputStream()
        val deadline = System.currentTimeMillis() + waitMs
        var lastDataTime = System.currentTimeMillis()

        while (System.currentTimeMillis() < deadline) {
            val n = try {
                port.read(buf, 50)
            } catch (_: Exception) {
                0
            }
            if (n > 0) {
                raw.write(buf, 0, n)
                lastDataTime = System.currentTimeMillis()
            } else if (raw.size() > tx.size && (System.currentTimeMillis() - lastDataTime) > 80) {
                break
            }
        }

        val allBytes = raw.toByteArray()
        val rx = if (allBytes.size >= tx.size &&
            allBytes.copyOfRange(0, tx.size).contentEquals(tx)
        ) {
            allBytes.copyOfRange(tx.size, allBytes.size)
        } else {
            allBytes
        }

        onLog("RX << ${if (rx.isEmpty()) "(ไม่ตอบกลับ)" else rx.toHex()}")
        return rx
    }

    /** 1. ปลุกกล่อง ECM (Fast Init 70ms Low / 120ms High) */
    fun initSession(): Boolean {
        port.setParameters(BAUD_RATE, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
        onLog("กำลังส่งสัญญาณปลุกกล่อง K-Line (70ms/120ms)...")

        port.setBreak(true)
        Thread.sleep(70)
        port.setBreak(false)
        Thread.sleep(120)

        // Wake-up: FE 04 72 8C
        val wake = buildFrame(0xFE, 0x04, 0x72)
        transceive(wake, 250)
        Thread.sleep(50)

        // Init: 72 05 00 F0 99
        val init = buildFrame(0x72, 0x05, 0x00, 0xF0)
        val rx = transceive(init, 350)

        val ok = rx.size >= 4 && (rx[0].toInt() and 0xFF) == 0x02 && isValidChecksum(rx)
        onLog(if (ok) "✅ เชื่อมต่อกล่อง ECM สำเร็จ" else "❌ กล่องไม่ตอบสนอง (เช็คกุญแจ ON / สาย K-Line)")
        return ok
    }

    /** 2. อ่านรหัสกล่อง ECM ID (72 05 71 00 18) */
    fun readEcmId(): String? {
        val rx = transceive(buildFrame(0x72, 0x05, 0x71, 0x00))
        if (rx.size >= 11 && isValidChecksum(rx)) {
            val idBytes = rx.copyOfRange(6, 11)
            return idBytes.toHex()
        }
        return null
    }

    /** 3. อ่านโค้ดทั้งหมด ทั้งปัจจุบัน (0x74) และประวัติค้าง (0x73) */
    fun readAllDtc(): List<DtcItem> {
        val found = mutableListOf<DtcItem>()
        val seen = mutableSetOf<String>()

        // อ่านโค้ดปัจจุบัน (Current DTC - Service 0x74, Table 01 & 02)
        for (tbl in listOf(0x01, 0x02)) {
            val rx = transceive(buildFrame(0x72, 0x05, 0x74, tbl))
            parseDtcFrame(rx, "โค้ดปัจจุบัน", found, seen)
        }

        // อ่านโค้ดประวัติค้างในกล่อง (Stored DTC - Service 0x73, Table 01 & 02)
        for (tbl in listOf(0x01, 0x02)) {
            val rx = transceive(buildFrame(0x72, 0x05, 0x73, tbl))
            parseDtcFrame(rx, "โค้ดประวัติ", found, seen)
        }

        return found
    }

    private fun parseDtcFrame(
        rx: ByteArray,
        typeLabel: String,
        out: MutableList<DtcItem>,
        seen: MutableSet<String>
    ) {
        if (rx.size < 7 || !isValidChecksum(rx)) return
        // โครงสร้าง: 02 <LEN> <SVC> <TBL> <FLAG> [MAIN SUB] [MAIN SUB] [MAIN SUB] <CS>
        var i = 5
        while (i + 1 < rx.size - 1) {
            val mainCode = rx[i].toInt() and 0xFF
            val subCode = rx[i + 1].toInt() and 0xFF
            if (mainCode != 0 || subCode != 0) {
                val codeStr = "$mainCode-$subCode"
                val key = "$typeLabel:$codeStr"
                if (seen.add(key)) {
                    val desc = DTC_MAP[codeStr] ?: "รหัสผิดปกติเฉพาะรุ่น (ดูคู่มือซ่อมรหัส $codeStr)"
                    out.add(DtcItem(codeStr, typeLabel, desc))
                }
            }
            i += 2
        }
    }

    /**
     * 4. ลบโค้ด และ Reset ECM (ล้างค่าเรียนรู้กล่อง TP / รอบเดินเบา / Trim)
     * หมายเหตุ: บนกล่อง Honda Keihin คำสั่ง 72 05 60 03 26 ทำการล้างทั้ง DTC และ Learned Values
     */
    fun resetEcmAndClearDtc(): Boolean {
        onLog("กำลังส่งคำสั่ง Reset ECM / Clear DTC (60 03)...")
        val rx03 = transceive(buildFrame(0x72, 0x05, 0x60, 0x03), 500)
        if (rx03.size >= 4 && (rx03[2].toInt() and 0xFF) == 0x60 && isValidChecksum(rx03)) {
            onLog("✅ Reset ECM & ลบโค้ดสำเร็จ (ACK 60 03)")
            return true
        }

        // Fallback สำหรับบางเฟิร์มแวร์ที่ใช้ 60 01
        onLog("ลองส่งคำสั่งสำรอง Clear DTC (60 01)...")
        val rx01 = transceive(buildFrame(0x72, 0x05, 0x60, 0x01), 500)
        if (rx01.size >= 4 && (rx01[2].toInt() and 0xFF) == 0x60 && isValidChecksum(rx01)) {
            onLog("✅ ลบโค้ดสำเร็จ (ACK 60 01)")
            return true
        }

        onLog("❌ ไม่ได้รับ ACK จากกล่อง (ตรวจสอบว่าดับเครื่องยนต์และบิดกุญแจ ON อยู่)")
        return false
    }
}
