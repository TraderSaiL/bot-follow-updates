package com.tradersail.bot

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * อัปเดตแอปผ่าน GitHub: android/latest.json = {version, code, url, sha256, size, notes}
 * ความปลอดภัย: ตรวจ sha256 + Android จะยอมติดตั้งทับเฉพาะ APK ที่เซ็นด้วยกุญแจเดิมเท่านั้น
 * (แอปนอก Play Store อัปเดตเงียบไม่ได้ เพื่อนต้องกด "อัปเดต" ในหน้าต่างของ Android)
 */
class Updater(ctx: Context, private val log: (String) -> Unit) {
    companion object {
        const val LATEST = "https://raw.githubusercontent.com/TraderSaiL/bot-follow-updates/main/android/latest.json"
        const val PREFIX = "https://raw.githubusercontent.com/TraderSaiL/bot-follow-updates/"
    }

    class Info(val version: String, val code: Long, val url: String, val sha256: String, val notes: String)

    private val app = ctx.applicationContext
    private val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).build()
    @Volatile var available: Info? = null
    @Volatile var msg = ""

    fun versionName(): String = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull() ?: "A1.0"

    fun versionCode(): Long = runCatching { PackageInfoCompat.getLongVersionCode(app.packageManager.getPackageInfo(app.packageName, 0)) }.getOrDefault(0L)

    fun check() {
        try {
            val req = Request.Builder().url(LATEST + "?t=" + System.currentTimeMillis() / 1000).build()
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}")
                val j = Json.parse(r.body!!.string())
                val code = j["code"]?.num()?.toLong() ?: 0L
                val url = j["url"]?.str() ?: ""
                if (code > versionCode() && url.startsWith(PREFIX)) {
                    val v = j["version"]?.str() ?: ""
                    if (available?.code != code) log("[*] มีเวอร์ชันใหม่ A$v -> กดปุ่มอัปเดตในแอป")
                    available = Info(v, code, url, (j["sha256"]?.str() ?: "").lowercase(), j["notes"]?.str() ?: "")
                } else {
                    available = null
                }
                msg = ""
            }
        } catch (e: Exception) {
            msg = "ตรวจอัปเดตไม่ได้: ${(e.message ?: e.javaClass.simpleName).take(80)}"
        }
    }

    /** ดาวน์โหลด + ตรวจ sha256 แล้วเปิดหน้าติดตั้งของ Android -> คืนข้อความ */
    fun apply(): String {
        val u = available ?: return "ไม่มีเวอร์ชันใหม่"
        if (Build.VERSION.SDK_INT >= 26 && !app.packageManager.canRequestPackageInstalls()) {
            val i = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + app.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            app.startActivity(i)
            return "อนุญาต \"ติดตั้งแอปที่ไม่รู้จัก\" ให้ TraderSaiL_Bot ก่อน แล้วกดอัปเดตอีกครั้ง"
        }
        val dir = File(app.cacheDir, "update").apply { mkdirs() }
        val f = File(dir, "TraderSaiL_Bot.apk")
        try {
            http.newCall(Request.Builder().url(u.url).build()).execute().use { r ->
                if (!r.isSuccessful) return "ดาวน์โหลดไม่ได้ (HTTP ${r.code})"
                f.outputStream().use { out -> r.body!!.byteStream().copyTo(out) }
            }
        } catch (e: Exception) {
            return "ดาวน์โหลดไม่ได้: ${e.message?.take(80)}"
        }
        val sha = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
        if (sha != u.sha256) {
            f.delete()
            return "ไฟล์ที่ดาวน์โหลดไม่ตรงกับที่เจ้าของปล่อย -> ไม่ติดตั้ง"
        }
        val uri = FileProvider.getUriForFile(app, "com.tradersail.bot.files", f)
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        app.startActivity(i)
        return "กด \"อัปเดต\" ในหน้าต่างของ Android เพื่อติดตั้งเวอร์ชัน A${u.version}"
    }
}
