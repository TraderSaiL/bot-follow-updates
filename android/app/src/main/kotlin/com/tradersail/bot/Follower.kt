package com.tradersail.bot

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * ตัวตามสัญญาณ (แปลงจาก iq_follow.py ของ Windows)
 * - รับสัญญาณจาก ntfy (ตรวจลายเซ็น HMAC), ไม่รับซ้ำ/เก่า/เลยเวลาปิดรับ
 * - ส่งออเดอร์เข้า IQ บัญชีของเพื่อนเอง เงินต่อไม้ตามที่เจ้าของบอทกำหนด (ค่าเริ่มต้น $1/$2/$3)
 * - ส่งสถานะ + ผลแต่ละไม้ให้แอดมินทุก 5 นาที (ไม่ส่งรหัสผ่าน/ยอดเงิน)
 */
class Follower(ctx: Context) {
    val store = Store(ctx)
    private val names = mapOf(
        "BTC5" to "BTC 5 นาที", "BTC15" to "BTC 15 นาที", "EUR1" to "EUR 1 นาที (30/50/70)",
        "EUR1K20" to "EUR 1 นาที (20/30/40)", "EUR1K10" to "EUR 1 นาที (10/15/20)", "EUR1K5" to "EUR 1 นาที (5/10/15)",
        "BTC1K30" to "BTC 1 นาที (30/50/70)", "BTC1K20" to "BTC 1 นาที (20/30/40)",
        "BTC1K10" to "BTC 1 นาที (10/15/20)", "BTC1K5" to "BTC 1 นาที (5/10/15)", "BTC1VID" to "BTC 1 นาที (คลิป 3)"
    )

    @Volatile var iq: Iq? = null
    @Volatile var running = false
    @Volatile var busy = ""
    @Volatile var lastErr = ""
    @Volatile var alive = true
    @Volatile var started = false
    private val seen = Collections.synchronizedSet(HashSet<String>())
    private val pending = Collections.synchronizedList(ArrayList<Pend>())
    private val resPend = Collections.synchronizedList(ArrayList<J.O>())
    private val recent = Collections.synchronizedList(ArrayList<String>())
    private val hbLock = Any()
    @Volatile private var hbT = 0L
    val updater = Updater(ctx, ::log)

    class Pend(val sig: J.O, val order: Long, val amount: Double, val kind: String, val iq: Iq, val acc: String)

    fun version(): String = updater.versionName()

    fun log(msg: String) {
        val line = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()) + "  " + msg
        recent.add(line)
        while (recent.size > 40) recent.removeAt(0)
        runCatching { store.log(msg) }
    }

    fun account(): String = iq?.account ?: store.wantAcc

    fun now(): Double = iq?.now() ?: (System.currentTimeMillis() / 1000.0)

    // ---------- เริ่มทำงาน (เปิดแอป = ออนไลน์ หยุดตามอยู่ จนกว่าจะกดเริ่ม) ----------
    fun boot() {
        if (started || !store.configured()) return
        started = true
        log("[*] เปิดโปรแกรมแล้ว รอกด \"เริ่มตามสัญญาณ\"")
        thread(name = "sub", isDaemon = true) {
            Ntfy.subscribe(store.topic, "12h", { alive }, ::log) { handle(it) }
        }
        thread(name = "res", isDaemon = true) { resultsLoop() }
        thread(name = "hb", isDaemon = true) { hbLoop() }
        thread(name = "upd", isDaemon = true) {
            while (alive) {
                updater.check()
                Thread.sleep(30 * 60 * 1000L)
            }
        }
    }

    fun start(acc: String) {
        if (busy.isNotEmpty()) return
        store.wantAcc = acc
        busy = "กำลังเชื่อมต่อ IQ..."
        thread(isDaemon = true) {
            try {
                val cur = iq
                if (cur == null || cur.account != acc || !cur.connected()) {
                    cur?.close()
                    val n = Iq(store.email, store.password, acc, ::log)
                    val err = n.connect()
                    if (err != null) {
                        lastErr = err
                        log("[!] $err")
                        sendHb()
                        return@thread
                    }
                    iq = n
                    log("[+] เชื่อมต่อ IQ แล้ว: บัญชี $acc ยอด $${n.lastBalance}")
                }
                lastErr = ""
                running = true
                store.wasRunning = true
                log("[+] เริ่มตามสัญญาณ บัญชี ${if (acc == "REAL") "เงินจริง" else "เดโม่"}")
                sendHb()
            } finally {
                busy = ""
            }
        }
    }

    fun stop() {
        if (running) log("[*] หยุดตามสัญญาณ (ไม้ที่เข้าแล้วรอผลตามปกติ)")
        running = false
        store.wasRunning = false
        thread(isDaemon = true) { sendHb() }
    }

    fun quit() {
        running = false
        store.wasRunning = false
        alive = false
        val pend = synchronized(resPend) { resPend.toList() }
        thread(isDaemon = true) {
            runCatching { report(Json.obj("type" to "bye", "res" to pend.takeLast(40))) }
            iq?.close()
        }
    }

    // ---------- สถานะถึงแอดมิน ----------
    private fun report(o: J.O): Boolean {
        o.m["sent"] = Json.of(Math.round(System.currentTimeMillis() / 10.0) / 100.0)
        return Ntfy.publish(store.topic + "-st", Json.signed(o, store.key))
    }

    fun sendHb() {
        synchronized(hbLock) {
            val pend = synchronized(resPend) { resPend.toList() }
            val amts = store.amounts()
            val ok = runCatching {
                report(Json.obj(
                    "type" to "hb", "ver" to version(), "acc" to account(), "live" to running, "running" to running,
                    "consent" to store.consent, "iq_ok" to (iq?.connected() == true), "err" to lastErr.take(200),
                    "res" to pend.takeLast(40), "amts" to amts,
                    "amt_src" to (if (store.adminAmounts.isNotEmpty()) "admin" else "default"),
                    "admin_ok" to true, "admin_max" to 10.0, "admin_amts" to (if (store.adminAmounts.isNotEmpty()) amts else emptyList<Double>()),
                    "plat" to "android"
                ))
            }.getOrDefault(false)
            if (ok) synchronized(resPend) { repeat(minOf(pend.size, resPend.size)) { resPend.removeAt(0) } }
            hbT = System.currentTimeMillis()
        }
    }

    private fun hbLoop() {
        while (alive) {
            sendHb()
            while (alive && System.currentTimeMillis() - hbT < 300_000) Thread.sleep(5000)
        }
    }

    // ---------- รับข้อความ ----------
    private fun handle(msg: J.O) {
        if (!Json.verify(msg, store.key)) {
            log("  [!] ได้ข้อความที่ลายเซ็นไม่ถูก -> ไม่สนใจ")
            return
        }
        if (msg["type"]?.str() == "admin") {
            when (val st = msg["state"]?.str()) {
                "active", "paused", "deleted" -> if (st != store.admin) {
                    store.admin = st ?: "active"
                    log(mapOf("active" to "[+] แอดมินเปิดให้รับสัญญาณแล้ว", "paused" to "[!] แอดมินระงับการส่งสัญญาณให้คุณชั่วคราว",
                        "deleted" to "[!] แอดมินยกเลิกการส่งสัญญาณให้คุณแล้ว")[st ?: ""] ?: "")
                }
                "amounts" -> {
                    val a = (msg["amounts"] as? J.A)?.l?.mapNotNull { it.num() } ?: emptyList()
                    val txt = a.joinToString(",") { if (it == Math.floor(it)) it.toLong().toString() else it.toString() }
                    if (txt != store.adminAmounts) {
                        store.adminAmounts = txt
                        log(if (a.isEmpty()) "[+] เจ้าของบอทกลับไปใช้เงินค่าเริ่มต้น" else "[+] เจ้าของบอทตั้งเงินต่อไม้ใหม่ ${store.amounts().joinToString("/") { "$" + fmt(it) }}")
                        thread(isDaemon = true) { sendHb() }
                    }
                }
                "update" -> thread(isDaemon = true) { updater.check() }
            }
            return
        }
        val sid = msg["id"]?.str() ?: return
        if (!seen.add(sid)) return
        thread(isDaemon = true) { handleSig(msg) }
    }

    private fun fmt(d: Double) = if (d == Math.floor(d)) d.toLong().toString() else String.format(Locale.US, "%.2f", d)

    private fun handleSig(sig: J.O) {
        val tag = (sig["tag"]?.str() ?: "").uppercase()
        val name = names[tag] ?: tag
        val side = sig["side"]?.str() ?: ""
        val kind = sig["kind"]?.str() ?: ""
        val expire = sig["expire"]?.num()?.toLong()
        val cutoff = sig["cutoff"]?.num()?.toInt()
        val minutes = sig["minutes"]?.num()?.toInt()
        val sent = sig["sent"]?.num()
        if (expire == null || cutoff == null || minutes == null || sent == null) {
            log("  [!] สัญญาณไม่ครบ -> ข้าม")
            return
        }
        val leg = (sig["leg"]?.num()?.toInt() ?: sig["mult"]?.num()?.toInt() ?: 1).coerceIn(1, 3)
        val amount = store.amounts()[leg - 1]
        val now = now()
        if (now - sent > 60) return
        val head = "สัญญาณ $name $side ไม้ $leg -> $${fmt(amount)} หมดอายุ ${SimpleDateFormat("HH:mm", Locale.US).format(Date(expire * 1000))}"
        if (store.admin != "active") return log("  $head | ข้าม (แอดมินระงับอยู่)")
        if (side != "CALL" && side != "PUT" || kind != "digital" && kind != "binary") return log("  $head | ข้าม (ข้อมูลผิดรูปแบบ)")
        if (now - sent > 15) return log("  $head | ข้าม (สัญญาณมาช้า ${(now - sent).toInt()} วิ)")
        val left = expire - now
        if (left < cutoff + 1) return log("  $head | ข้าม (เหลือ ${left.toInt()} วิ เลยเวลาปิดรับของ IQ)")
        if (!running) return log("  $head | ข้าม (หยุดตามอยู่ กดเริ่มในแอป)")
        val cur = iq ?: return log("  $head | ส่งไม่ได้: ยังไม่ได้ต่อ IQ")
        cur.ensure()?.let { return log("  $head | ส่งไม่ได้: $it") }
        val (ok, res) = cur.buy(kind, sig["pair"]?.str() ?: "", side, amount, expire, minutes)
        if (ok) {
            log("  >>> $head | เข้า IQ แล้ว (ช้ากว่าเจ้าของ ${String.format(Locale.US, "%.1f", now() - sent)} วิ)")
            pending.add(Pend(sig, res.toLong(), amount, kind, cur, cur.account))
        } else {
            log("  [!] $head | ส่งเข้า IQ ไม่ได้: $res")
        }
    }

    // ---------- อ่านผล ----------
    private fun resultsLoop() {
        var lastFix = 0L
        while (alive) {
            Thread.sleep(2000)
            // A1.1: ช่อง IQ หลุดระหว่างรอผล/ระหว่างตามสัญญาณ -> ต่อใหม่ทันที (ไม่รอให้มีสัญญาณถัดไป)
            val cur = iq
            if (cur != null && (running || pending.isNotEmpty()) && !cur.connected() && busy.isEmpty()
                && System.currentTimeMillis() - lastFix > 15000) {
                lastFix = System.currentTimeMillis()
                log("  [*] การเชื่อมต่อ IQ หลุด -> ต่อใหม่")
                cur.connect()?.let { log("  [!] ต่อ IQ ใหม่ไม่ได้: $it") }
            }
            val items = synchronized(pending) { pending.toList() }
            for (p in items) {
                val due = p.sig["expire"]?.num()?.toLong() ?: 0L
                val now = p.iq.now()
                if (now < due + 2) continue
                val r = p.iq.result(p.kind, p.order)
                if (r == null && now < due + 120) continue
                pending.remove(p)
                writeResult(p, r)
            }
        }
    }

    private fun writeResult(p: Pend, r: Double?) {
        val tag = (p.sig["tag"]?.str() ?: "").uppercase()
        val name = names[tag] ?: tag
        val pnl = Math.round((r ?: 0.0) * 100) / 100.0
        val res = if (r == null) "ไม่รู้ผล" else if (pnl > 0.004) "ชนะ" else if (pnl < -0.004) "แพ้" else "เสมอ"
        val t = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(((p.sig["sent"]?.num() ?: 0.0) * 1000).toLong()))
        val side = p.sig["side"]?.str() ?: ""
        val leg = p.sig["leg"]?.num()?.toInt() ?: 1
        store.addResult(Json.obj("time" to t, "res" to res, "pnl" to pnl, "acc" to p.acc))
        resPend.add(Json.obj("order" to p.order.toString(), "time" to t, "tag" to name, "side" to side, "leg" to leg,
            "amount" to p.amount, "result" to res, "pnl" to pnl, "acc" to p.acc))
        log("  [ผล] $name $side $${fmt(p.amount)}: $res ${if (pnl >= 0) "+" else ""}${fmt(pnl)}$")
    }

    // ---------- ข้อมูลให้หน้าแอป (กันลอกบอท: ไม่ส่งคู่/ฝั่ง/เงินของแต่ละไม้) ----------
    fun pageData(): String {
        val rows = store.results().map { Json.obj("time" to it["time"]?.str(), "res" to it["res"]?.str(), "pnl" to (it["pnl"]?.num() ?: 0.0), "acc" to it["acc"]?.str()) }
        val u = updater.available
        return Json.canon(Json.obj(
            "configured" to store.configured(), "name" to store.name, "ver" to version(), "acc" to account(),
            "running" to running, "busy" to busy, "err" to lastErr, "want_acc" to store.wantAcc,
            "email" to (if (store.email.contains("@")) store.email.take(3) + "***" else ""),
            "iq_ok" to (iq?.connected() == true), "admin" to store.admin, "balance" to iq?.lastBalance,
            "update" to (if (u != null) Json.obj("version" to u.version, "notes" to u.notes) else null),
            "update_msg" to updater.msg, "results" to rows, "log" to synchronized(recent) { recent.toList() },
            "battery_ok" to Platform.batteryOk()
        ))
    }

    fun refreshBalance() {
        thread(isDaemon = true) { runCatching { iq?.balance() } }
    }
}
