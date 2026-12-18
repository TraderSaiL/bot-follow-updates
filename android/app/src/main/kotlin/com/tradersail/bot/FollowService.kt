package com.tradersail.bot

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings

/** เก็บตัวตามสัญญาณไว้ตัวเดียวทั้งแอป + ฟังก์ชันของเครื่อง */
@SuppressLint("StaticFieldLeak")
object Platform {
    lateinit var app: Context
    private var f: Follower? = null

    fun follower(ctx: Context): Follower {
        app = ctx.applicationContext
        return f ?: Follower(app).also { f = it }
    }

    fun forget() {
        f = null
    }

    fun batteryOk(): Boolean {
        if (Build.VERSION.SDK_INT < 23) return true
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(app.packageName)
    }

    @SuppressLint("BatteryLife")
    fun askBattery() {
        if (Build.VERSION.SDK_INT < 23) return
        val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + app.packageName))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { app.startActivity(i) }
    }
}

/**
 * บริการเบื้องหน้า: ทำงานต่อแม้ปิดหน้าจอแอป (มีแจ้งเตือนค้างไว้ตลอด)
 * ถือ wake lock ไว้ระหว่างตามสัญญาณ ไม่ให้เครื่องหลับจนพลาดสัญญาณ
 */
class FollowService : Service() {
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val f = Platform.follower(this)
        if (intent?.action == "quit") {
            f.quit()
            wake?.let { if (it.isHeld) it.release() }
            Platform.forget()
            stopForeground(true)
            stopSelf()
            return START_NOT_STICKY
        }
        goForeground()
        if (wake == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tsb:follow").apply { setReferenceCounted(false); acquire() }
        }
        f.boot()
        // ระบบปิดแล้วเปิดบริการให้ใหม่ (START_STICKY) -> ถ้าก่อนหน้ากำลังตามอยู่ เริ่มตามต่อให้เอง
        if (intent == null && f.store.wasRunning && !f.running) f.start(f.store.wantAcc)
        return START_STICKY
    }

    override fun onDestroy() {
        wake?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun goForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel("follow", "ตามสัญญาณ", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "follow") else Notification.Builder(this)
        val n = b.setContentTitle("TraderSaiL_Bot")
            .setContentText("ทำงานอยู่เบื้องหลัง แตะเพื่อเปิด")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(7, n)
    }
}
