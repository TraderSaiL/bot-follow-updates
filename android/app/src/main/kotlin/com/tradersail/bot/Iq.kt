package com.tradersail.bot

import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * ต่อ IQ Option ผ่าน API ไม่เป็นทางการ (แบบเดียวกับ iq_api.py ใน Windows, ทดสอบโปรโตคอลแล้ว 2026-12-18)
 * ล็อกอิน auth.iqoption.com -> websocket -> authenticate -> get-balances -> ส่ง Digital/ไบนารีเอง -> อ่านผลจาก position-changed
 */
class Iq(private val email: String, private val password: String, val account: String, private val log: (String) -> Unit) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    private var ws: WebSocket? = null
    @Volatile var open = false
    @Volatile var clockDiff = 0.0
    @Volatile private var balanceId = 0L
    @Volatile var lastBalance: Double? = null
    private val rid = AtomicInteger(1)
    private val waits = ConcurrentHashMap<String, LinkedBlockingQueue<JSONObject>>()
    private val nameWaits = ConcurrentHashMap<String, LinkedBlockingQueue<JSONObject>>()
    private val closedMsgs = ConcurrentHashMap<Long, Pair<String, JSONObject>>()
    private val assets = ConcurrentHashMap<String, Int>()
    private val buyLock = Any()

    fun connected() = open && balanceId != 0L

    fun now(): Double = System.currentTimeMillis() / 1000.0 + clockDiff

    // ---------- เชื่อมต่อ ----------
    /** คืน null = สำเร็จ, ไม่งั้นคืนเหตุผล */
    fun connect(): String? {
        close()
        var ssid = ""
        try {
            val body = FormBody.Builder().add("identifier", email).add("password", password).build()
            val req = Request.Builder().url("https://auth.iqoption.com/api/v2/login").post(body).build()
            http.newCall(req).execute().use { r ->
                val txt = r.body?.string() ?: ""
                val j = runCatching { JSONObject(txt) }.getOrNull() ?: JSONObject()
                val code = j.optString("code")
                val s = j.optString("ssid")
                if (code == "success" && s.isNotEmpty()) {
                    ssid = s
                } else {
                    return when {
                        code == "verify" || txt.contains("2fa", true) || txt.contains("two_factor", true) ->
                            "บัญชีเปิดยืนยันตัวตน 2 ขั้น (2FA) อยู่ -> ปิด 2FA ในแอป IQ ก่อน"
                        txt.contains("invalid_credentials") || r.code == 403 -> "อีเมลหรือรหัสผ่าน IQ ไม่ถูก"
                        else -> "ล็อกอิน IQ ไม่ผ่าน (HTTP ${r.code}): ${txt.take(120)}"
                    }
                }
            }
        } catch (e: Exception) {
            return "ต่อเซิร์ฟเวอร์ IQ ไม่ได้ (${e.javaClass.simpleName}) -> ตรวจอินเทอร์เน็ต"
        }

        val q = LinkedBlockingQueue<JSONObject>()
        nameWaits["authenticated"] = q
        val req = Request.Builder().url("wss://iqoption.com/echo/websocket").build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                open = true
            }

            override fun onMessage(webSocket: WebSocket, text: String) = onMsg(text)

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                open = false
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                open = false
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                open = false
            }
        })
        val t0 = System.currentTimeMillis()
        while (!open && System.currentTimeMillis() - t0 < 15000) Thread.sleep(100)
        if (!open) return "ต่อช่องข้อมูล IQ (websocket) ไม่ขึ้น -> เน็ตหรือ VPN อาจบล็อก"

        send("authenticate", JSONObject().put("ssid", ssid).put("protocol", 3).put("session_id", "").put("client_session_id", ""), "a${rid.getAndIncrement()}")
        val auth = q.poll(20, TimeUnit.SECONDS) ?: return "IQ ไม่ตอบการเข้าระบบ (รอเกิน 20 วิ)"
        if (!auth.optBoolean("msg", false)) return "IQ ปฏิเสธการเข้าสู่ระบบ (ตรวจอีเมล/รหัสผ่าน)"

        val bal = balances() ?: return "ล็อกอินผ่าน แต่ IQ ไม่ส่งรายการบัญชีกลับมา"
        val want = if (account == "REAL") 1 else 4
        var found: JSONObject? = null
        for (i in 0 until bal.length()) {
            val b = bal.getJSONObject(i)
            if (b.optInt("type") == want) found = b
        }
        if (found == null) return "ไม่เจอบัญชี${if (account == "REAL") "เงินจริง" else "เดโม่"}ในบัญชีนี้"
        balanceId = found.getLong("id")
        lastBalance = found.optDouble("amount")

        for (ins in listOf("digital-option", "turbo-option", "binary-option")) {
            send("subscribeMessage", JSONObject().put("name", "portfolio.position-changed").put("version", "2.0")
                .put("params", JSONObject().put("routingFilters", JSONObject().put("instrument_type", ins).put("user_balance_id", balanceId))),
                "s${rid.getAndIncrement()}")
        }
        send("setOptions", JSONObject().put("sendResults", true), "o${rid.getAndIncrement()}")
        // A1.1: ตั้งบัญชีที่ใช้งาน (แบบแอป IQ) ไม่งั้นไบนารีของบัญชีใหม่ไปหักบัญชีเงินจริง $0 -> "Insufficient funds"
        send("sendMessage", JSONObject().put("name", "set-user-settings").put("version", "1.0").put("body",
            JSONObject().put("name", "traderoom_gl_common").put("version", 3).put("config", JSONObject().put("balanceId", balanceId))),
            "u${rid.getAndIncrement()}")
        loadAssets()
        return null
    }

    fun close() {
        try {
            ws?.close(1000, null)
        } catch (_: Exception) {
        }
        ws = null
        open = false
        balanceId = 0L
    }

    fun ensure(): String? = if (connected()) null else {
        log("  [*] การเชื่อมต่อ IQ หลุด -> ต่อใหม่")
        connect()
    }

    private fun send(name: String, msg: Any, requestId: String) {
        val o = JSONObject().put("name", name).put("msg", msg).put("request_id", requestId)
        ws?.send(o.toString())
    }

    private fun onMsg(text: String) {
        val j = runCatching { JSONObject(text) }.getOrNull() ?: return
        val name = j.optString("name")
        when (name) {
            "timeSync" -> {
                val ts = j.optDouble("msg", 0.0)
                if (ts > 0) clockDiff = ts / 1000.0 - System.currentTimeMillis() / 1000.0
                return
            }
            "heartbeat", "candle-generated" -> return
        }
        nameWaits[name]?.offer(j)
        val r = j.optString("request_id")
        if (r.isNotEmpty()) waits[r]?.offer(j)
        if (name.contains("position") || name.contains("option-closed")) keepClosed(name, j)
    }

    private fun keepClosed(name: String, j: JSONObject) {
        val m = j.optJSONObject("msg") ?: return
        if (name == "option-closed") {
            val id = m.optLong("option_id", 0)
            if (id != 0L) closedMsgs[id] = name to m
            return
        }
        if (m.optString("status") != "closed") return
        val ids = mutableSetOf<Long>()
        for (k in listOf("external_id", "order_id", "id")) {
            val v = m.opt(k)
            if (v is Number) ids.add(v.toLong())
        }
        val arr: JSONArray? = m.optJSONObject("raw_event")?.optJSONArray("order_ids") ?: m.optJSONArray("order_ids")
        if (arr != null) for (i in 0 until arr.length()) arr.optLong(i).takeIf { it != 0L }?.let { ids.add(it) }
        for (id in ids) closedMsgs[id] = name to m
    }

    /** sendMessage แล้วรอคำตอบตาม request_id: (true, ข้อความ) หรือ (false, ข้อความ/ null = ไม่ตอบ) */
    private fun req(name: String, body: JSONObject, version: String, timeoutSec: Int, want: String?): Pair<Boolean, JSONObject?> {
        val id = "bt${rid.getAndIncrement()}"
        val q = LinkedBlockingQueue<JSONObject>()
        waits[id] = q
        try {
            send("sendMessage", JSONObject().put("name", name).put("version", version).put("body", body), id)
            val end = System.currentTimeMillis() + timeoutSec * 1000L
            while (true) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) return false to null
                val m = q.poll(left, TimeUnit.MILLISECONDS) ?: return false to null
                val n = m.optString("name")
                if (n == "result") {
                    val msg = m.optJSONObject("msg")
                    if (msg != null && !msg.optBoolean("success", true)) return false to m
                    continue
                }
                if (want == null || n == want) return true to m
            }
        } finally {
            waits.remove(id)
        }
    }

    private fun balances(): JSONArray? {
        val (ok, m) = req("get-balances", JSONObject(), "1.0", 20, "balances")
        return if (ok) m?.optJSONArray("msg") else null
    }

    fun balance(): Double? {
        if (!connected()) return lastBalance
        val b = balances() ?: return lastBalance
        for (i in 0 until b.length()) {
            val x = b.getJSONObject(i)
            if (x.optLong("id") == balanceId) lastBalance = x.optDouble("amount")
        }
        return lastBalance
    }

    private fun loadAssets() {
        val (ok, m) = req("digital-option-instruments.get-underlying-list", JSONObject().put("filter_suspended", true), "3.0", 15, "underlying-list")
        if (!ok || m == null) return
        val arr = m.optJSONObject("msg")?.optJSONArray("underlying") ?: return
        for (i in 0 until arr.length()) {
            val u = arr.getJSONObject(i)
            assets[u.optString("underlying")] = u.optInt("active_id")
        }
    }

    private fun asset(pair: String): Int? {
        assets["$pair-op"]?.let { return it }
        assets[pair]?.let { return it }
        loadAssets()
        return assets["$pair-op"] ?: assets[pair]
    }

    // ---------- ส่งออเดอร์ ----------
    /** คืน (true, เลขออเดอร์) หรือ (false, เหตุผล) */
    fun buy(kind: String, pair: String, side: String, amount: Double, expire: Long, minutes: Int): Pair<Boolean, String> {
        synchronized(buyLock) {
            if (!connected()) return false to "ยังไม่ได้ต่อ IQ"
            val a = asset(pair) ?: return false to "ไม่พบคู่ $pair ใน IQ"
            return if (kind == "digital") buyDigital(a, pair, side, amount, expire, minutes) else buyBinary(a, pair, side, amount, expire, minutes)
        }
    }

    private fun amtStr(a: Double): String = if (a == Math.floor(a)) a.toLong().toString() else String.format(Locale.US, "%.2f", a)

    private fun buyDigital(asset: Int, pair: String, side: String, amount: Double, expire: Long, minutes: Int): Pair<Boolean, String> {
        val (ok, m) = req("digital-option-instruments.get-instruments",
            JSONObject().put("instrument_type", "digital-option").put("asset_id", asset), "3.0", 6, "instruments")
        if (!ok || m == null) return false to "ขอรายการสัญญา $pair ไม่ได้"
        val dir = if (side == "CALL") "call" else "put"
        var sym: String? = null
        var index = 0L
        val ins = m.optJSONObject("msg")?.optJSONArray("instruments") ?: JSONArray()
        for (i in 0 until ins.length()) {
            val x = ins.getJSONObject(i)
            if (x.optLong("expiration") == expire && x.optInt("period") == minutes * 60) {
                val d = x.optJSONArray("data") ?: JSONArray()
                for (k in 0 until d.length()) {
                    val y = d.getJSONObject(k)
                    if (y.optString("strike") == "SPT" && y.optString("direction") == dir) {
                        sym = y.optString("symbol")
                        index = x.optLong("index")
                    }
                }
            }
        }
        if (sym == null) {
            val t = SimpleDateFormat("HH:mm", Locale.US).format(Date(expire * 1000))
            return false to "IQ ไม่มีสัญญา $pair $minutes นาที หมดอายุ $t (อาจเลยเวลาปิดรับ)"
        }
        val body = JSONObject().put("user_balance_id", balanceId).put("instrument_id", sym).put("instrument_index", index)
            .put("asset_id", asset).put("amount", amtStr(amount))
        val (ok2, r) = req("digital-options.place-digital-option", body, "3.0", 8, null)
        val id = r?.optJSONObject("msg")?.opt("id")
        if (ok2 && id is Number) return true to id.toLong().toString()
        if (!ok2 && r == null) return false to "IQ ไม่ตอบใน 8 วิ - อาจเข้าแล้ว ให้ดูในประวัติ IQ"
        return false to "IQ ปฏิเสธ: ${why(r)}"
    }

    private fun buyBinary(asset: Int, pair: String, side: String, amount: Double, expire: Long, minutes: Int): Pair<Boolean, String> {
        val body = JSONObject().put("price", amount).put("active_id", asset).put("expired", expire)
            .put("direction", if (side == "CALL") "call" else "put").put("option_type_id", if (minutes <= 5) 3 else 1)
            .put("user_balance_id", balanceId)
        val (ok, r) = req("binary-options.open-option", body, "1.0", 8, "option")
        val id = r?.optJSONObject("msg")?.opt("id")
        if (ok && id is Number && id.toLong() != 0L) return true to id.toLong().toString()
        if (!ok && r == null) return false to "IQ ไม่ตอบใน 8 วิ - อาจเข้าแล้ว ให้ดูในประวัติ IQ"
        return false to "IQ ปฏิเสธ: ${why(r)} (ไบนารี $pair)"
    }

    private fun why(r: JSONObject?): String {
        if (r == null) return "ไม่ทราบสาเหตุ"
        val m = r.opt("msg")
        if (m is JSONObject && m.optString("message").isNotEmpty()) return m.optString("message").take(200)
        return (r.optString("message").ifEmpty { m?.toString() ?: r.toString() }).take(200)
    }

    // ---------- ผลจริงจาก IQ ----------
    /** null = ยังไม่จบ, ไม่งั้น = กำไร$ (ลบ = ขาดทุน) */
    fun result(kind: String, orderId: Long): Double? {
        val (name, m) = closedMsgs[orderId] ?: return null
        if (name == "option-closed") return m.optDouble("profit_amount", 0.0) - m.optDouble("amount", 0.0)
        return if (kind == "digital" && m.optString("close_reason") != "expired") m.optDouble("pnl_realized", 0.0)
        else m.optDouble("close_profit", 0.0) - m.optDouble("invest", 0.0)
    }
}
