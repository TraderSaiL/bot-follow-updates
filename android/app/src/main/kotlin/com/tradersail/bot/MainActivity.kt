package com.tradersail.bot

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** หน้าแอป = หน้าเว็บใน assets/index.html (หน้าตาเดียวกับโปรแกรม Windows) เรียกคำสั่งผ่าน window.A */
class MainActivity : Activity() {
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Platform.follower(this)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.setBackgroundColor(0xFF0B1018.toInt())
        web.webViewClient = WebViewClient()
        web.webChromeClient = WebChromeClient()   // A1.3: ไม่มีตัวนี้ = กล่องยืนยัน (ปิดโปรแกรม/พิมพ์ REAL) ไม่เด้ง
        web.addJavascriptInterface(Bridge(), "A")
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        if (Platform.follower(this).store.configured()) startSvc()
    }

    private fun startSvc() {
        val i = Intent(this, FollowService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
    }

    inner class Bridge {
        private fun f() = Platform.follower(this@MainActivity)

        @JavascriptInterface
        fun data(): String = f().pageData()

        @JavascriptInterface
        fun setup(code: String, email: String, password: String): String {
            val f = f()
            val s = f.store
            if (code.isNotBlank()) s.applyCode(code)?.let { return it }
            if (s.topic.isEmpty()) return "ใส่รหัสจากเจ้าของบอทก่อน"
            if (!email.contains("@")) return "ใส่อีเมล IQ ให้ถูกต้อง"
            if (password.isEmpty() && s.password.isEmpty()) return "ใส่รหัสผ่าน IQ"
            s.email = email.trim()
            if (password.isNotEmpty()) s.password = password
            s.consent = "v2 " + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date()) + " android"
            runOnUiThread { startSvc() }
            return ""
        }

        @JavascriptInterface
        fun start(acc: String, confirm: String): String {
            if (acc != "PRACTICE" && acc != "REAL") return "บัญชีไม่ถูกต้อง"
            if (acc == "REAL" && confirm != "REAL") return "ต้องพิมพ์ REAL เพื่อยืนยันเงินจริง"
            runOnUiThread { startSvc() }
            f().start(acc)
            return ""
        }

        @JavascriptInterface
        fun stop() = f().stop()

        @JavascriptInterface
        fun quit() {
            runOnUiThread {
                startService(Intent(this@MainActivity, FollowService::class.java).setAction("quit"))
                finishAndRemoveTask()
            }
        }

        @JavascriptInterface
        fun update(): String = f().updater.apply()

        @JavascriptInterface
        fun checkUpdate() {
            Thread { f().updater.check() }.start()
        }

        @JavascriptInterface
        fun battery() = Platform.askBattery()

        @JavascriptInterface
        fun balance() = f().refreshBalance()
    }
}
