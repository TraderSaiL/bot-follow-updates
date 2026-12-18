package com.tradersail.bot

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** รับ/ส่งข้อความผ่าน ntfy.sh (เหมือน signal_share.py) */
object Ntfy {
    const val SERVER = "https://ntfy.sh"
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    /** ส่งแล้วรอผล: true = ถึง ntfy แล้ว, false = ส่งไม่ได้ (เช่น เกินโควตา 429) */
    fun publish(topic: String, text: String): Boolean {
        for (i in 0 until 2) {
            try {
                val req = Request.Builder().url("$SERVER/$topic")
                    .post(text.toRequestBody("text/plain".toMediaType())).build()
                http.newCall(req).execute().use { r ->
                    if (r.isSuccessful) return true
                    if (r.code == 429) return false
                }
            } catch (_: Exception) {
            }
            Thread.sleep(1000)
        }
        return false
    }

    /** วนรับข้อความตลอด (ต่อใหม่เองถ้าหลุด) ส่งแต่ละข้อความ (JSON ภายใน) ให้ onMsg */
    fun subscribe(topic: String, since: String, alive: () -> Boolean, log: (String) -> Unit, onMsg: (J.O) -> Unit) {
        var lastId: String? = null
        var first = true
        while (alive()) {
            val q = if (lastId != null) "?since=$lastId" else "?since=$since"
            try {
                val req = Request.Builder().url("$SERVER/$topic/json$q").build()
                http.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}")
                    log(if (first) "[+] ต่อช่องสัญญาณแล้ว รอสัญญาณ..." else "[+] ต่อช่องสัญญาณใหม่แล้ว")
                    first = false
                    val src = r.body!!.source()
                    while (alive()) {
                        val line = src.readUtf8Line() ?: break
                        val ev = runCatching { Json.parse(line) }.getOrNull() ?: continue
                        if (ev["event"]?.str() != "message") continue
                        lastId = ev["id"]?.str() ?: lastId
                        val msg = runCatching { Json.parse(ev["message"]?.str() ?: "") }.getOrNull()
                        if (msg is J.O) {
                            msg.m["_topic"] = J.S(ev["topic"]?.str() ?: "")
                            msg.m["_eid"] = J.S(ev["id"]?.str() ?: "")
                            try {
                                onMsg(msg)
                            } catch (e: Exception) {
                                log("  [!] ผิดพลาด: ${e.message}")
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (!alive()) return
                log("  [*] ช่องสัญญาณหลุด (${(e.message ?: e.javaClass.simpleName).take(60)}) -> ต่อใหม่ใน 5 วิ")
            }
            Thread.sleep(5000)
        }
    }
}
