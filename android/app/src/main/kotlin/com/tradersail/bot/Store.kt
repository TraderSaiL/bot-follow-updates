package com.tradersail.bot

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** ตั้งค่าในมือถือ: รหัสผ่าน IQ เก็บแบบเข้ารหัส (EncryptedSharedPreferences) ไม่ส่งไปไหนนอกจาก IQ */
class Store(ctx: Context) {
    private val app = ctx.applicationContext
    private val p: SharedPreferences = app.getSharedPreferences("tsb", Context.MODE_PRIVATE)
    private val sec: SharedPreferences = try {
        val mk = MasterKey.Builder(app).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(
            app, "tsb_secret", mk,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    } catch (e: Exception) {
        app.getSharedPreferences("tsb_secret_fallback", Context.MODE_PRIVATE)
    }

    var name: String
        get() = p.getString("name", "") ?: ""
        set(v) = p.edit().putString("name", v).apply()
    var topic: String
        get() = p.getString("topic", "") ?: ""
        set(v) = p.edit().putString("topic", v).apply()
    var key: String
        get() = sec.getString("key", "") ?: ""
        set(v) = sec.edit().putString("key", v).apply()
    var email: String
        get() = p.getString("email", "") ?: ""
        set(v) = p.edit().putString("email", v).apply()
    var password: String
        get() = sec.getString("password", "") ?: ""
        set(v) = sec.edit().putString("password", v).apply()
    var consent: String
        get() = p.getString("consent", "") ?: ""
        set(v) = p.edit().putString("consent", v).apply()
    var wantAcc: String
        get() = p.getString("acc", "PRACTICE") ?: "PRACTICE"
        set(v) = p.edit().putString("acc", v).apply()
    var admin: String
        get() = p.getString("admin", "active") ?: "active"
        set(v) = p.edit().putString("admin", v).apply()
    var adminAmounts: String
        get() = p.getString("admin_amounts", "") ?: ""
        set(v) = p.edit().putString("admin_amounts", v).apply()
    var wasRunning: Boolean
        get() = p.getBoolean("running", false)
        set(v) = p.edit().putBoolean("running", v).apply()

    fun configured() = topic.length >= 16 && key.length >= 32 && email.contains("@") && password.isNotEmpty() && consent.isNotEmpty()

    /** รหัสจากหน้าแอดมิน: TSB1.<base64url ของ {"n":ชื่อ,"t":ช่อง,"k":รหัสลับ}> */
    fun applyCode(code: String): String? {
        val c = code.trim().replace("\n", "").replace(" ", "")
        if (!c.startsWith("TSB1.")) return "รหัสต้องขึ้นต้นด้วย TSB1. (คัดลอกจากเจ้าของบอททั้งหมด)"
        return try {
            val raw = String(Base64.decode(c.substring(5), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING), Charsets.UTF_8)
            val j = Json.parse(raw)
            val t = j["t"]?.str() ?: ""
            val k = j["k"]?.str() ?: ""
            if (t.length < 16 || k.length < 32) return "รหัสไม่ครบ (คัดลอกมาไม่หมด?)"
            topic = t
            key = k
            name = j["n"]?.str() ?: ""
            null
        } catch (e: Exception) {
            "อ่านรหัสไม่ได้ (คัดลอกมาไม่ครบ?)"
        }
    }

    fun amounts(): List<Double> {
        val a = adminAmounts.split(",").mapNotNull { it.trim().toDoubleOrNull() }.filter { it >= 1 && it <= 5000 }
        if (a.isEmpty()) return listOf(1.0, 2.0, 3.0)
        val out = a.toMutableList()
        while (out.size < 3) out.add(out.last())
        return out.take(3)
    }

    // ---------- ผลแต่ละไม้ (results.jsonl) ----------
    private val resFile = File(app.filesDir, "results.jsonl")
    private val lock = Any()

    fun addResult(o: J.O) = synchronized(lock) { resFile.appendText(Json.canon(o) + "\n") }

    fun results(): List<J.O> = synchronized(lock) {
        if (!resFile.exists()) return emptyList()
        resFile.readLines().mapNotNull { runCatching { Json.parse(it) as J.O }.getOrNull() }
    }

    // ---------- บันทึกการทำงาน (ล่าสุด 300 บรรทัด) ----------
    private val logFile = File(app.filesDir, "follow_log.txt")
    fun log(msg: String) = synchronized(lock) {
        val line = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()) + " " + msg
        logFile.appendText(line + "\n")
        if (logFile.length() > 200_000) {
            val keep = logFile.readLines().takeLast(300)
            logFile.writeText(keep.joinToString("\n") + "\n")
        }
    }
}
