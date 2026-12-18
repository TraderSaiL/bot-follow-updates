package com.tradersail.bot

import java.math.BigDecimal
import java.math.RoundingMode
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * JSON แบบเก็บตัวเลขเป็นข้อความเดิม เพื่อให้ลายเซ็น HMAC ตรงกับฝั่ง Python
 * (signal_share.py: json.dumps(sort_keys=True, separators=(",",":"), ensure_ascii=True))
 */
sealed class J {
    class O(val m: LinkedHashMap<String, J> = LinkedHashMap()) : J()
    class A(val l: MutableList<J> = mutableListOf()) : J()
    class S(val v: String) : J()
    class N(val raw: String) : J()
    class B(val v: Boolean) : J()
    object Null : J()

    operator fun get(k: String): J? = (this as? O)?.m?.get(k)

    fun str(): String? = when (this) {
        is S -> v
        is N -> raw
        is B -> v.toString()
        else -> null
    }

    fun num(): Double? = when (this) {
        is N -> raw.toDoubleOrNull()
        is S -> v.toDoubleOrNull()
        else -> null
    }

    fun bool(): Boolean? = when (this) {
        is B -> v
        else -> null
    }
}

object Json {
    // ---------- อ่าน ----------
    fun parse(s: String): J {
        val p = P(s)
        p.ws()
        val v = p.value()
        p.ws()
        if (p.i != s.length) throw IllegalArgumentException("json: ข้อความเกิน")
        return v
    }

    private class P(val s: String) {
        var i = 0
        fun ws() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        fun value(): J {
            ws()
            if (i >= s.length) throw IllegalArgumentException("json: จบก่อน")
            return when (val c = s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> J.S(string())
                't' -> lit("true", J.B(true))
                'f' -> lit("false", J.B(false))
                'n' -> lit("null", J.Null)
                else -> if (c == '-' || c.isDigit()) number() else throw IllegalArgumentException("json: ตัวอักษร $c")
            }
        }

        fun lit(w: String, v: J): J {
            if (!s.startsWith(w, i)) throw IllegalArgumentException("json: $w")
            i += w.length
            return v
        }

        fun number(): J {
            val st = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            return J.N(s.substring(st, i))
        }

        fun string(): String {
            i++ // "
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) throw IllegalArgumentException("json: สตริงไม่จบ")
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        val e = s[i++]
                        when (e) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000c')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                sb.append(s.substring(i, i + 4).toInt(16).toChar())
                                i += 4
                            }
                            else -> sb.append(e)
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        fun obj(): J {
            i++
            val o = J.O()
            ws()
            if (s[i] == '}') {
                i++
                return o
            }
            while (true) {
                ws()
                val k = string()
                ws()
                if (s[i] != ':') throw IllegalArgumentException("json: ต้องการ :")
                i++
                o.m[k] = value()
                ws()
                when (s[i++]) {
                    ',' -> continue
                    '}' -> return o
                    else -> throw IllegalArgumentException("json: ต้องการ , หรือ }")
                }
            }
        }

        fun arr(): J {
            i++
            val a = J.A()
            ws()
            if (s[i] == ']') {
                i++
                return a
            }
            while (true) {
                a.l.add(value())
                ws()
                when (s[i++]) {
                    ',' -> continue
                    ']' -> return a
                    else -> throw IllegalArgumentException("json: ต้องการ , หรือ ]")
                }
            }
        }
    }

    // ---------- เขียนแบบ Python canonical ----------
    fun canon(v: J): String {
        val sb = StringBuilder()
        write(v, sb)
        return sb.toString()
    }

    private fun write(v: J, sb: StringBuilder) {
        when (v) {
            is J.O -> {
                sb.append('{')
                var first = true
                for (k in v.m.keys.sorted()) {
                    if (!first) sb.append(',')
                    first = false
                    str(k, sb)
                    sb.append(':')
                    write(v.m[k]!!, sb)
                }
                sb.append('}')
            }
            is J.A -> {
                sb.append('[')
                v.l.forEachIndexed { idx, x ->
                    if (idx > 0) sb.append(',')
                    write(x, sb)
                }
                sb.append(']')
            }
            is J.S -> str(v.v, sb)
            is J.N -> sb.append(v.raw)
            is J.B -> sb.append(if (v.v) "true" else "false")
            J.Null -> sb.append("null")
        }
    }

    private fun str(s: String, sb: StringBuilder) {
        sb.append('"')
        for (c in s) {
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c == '\b' -> sb.append("\\b")
                c == '\u000c' -> sb.append("\\f")
                c.code < 0x20 || c.code > 0x7e && c.code != 0x7f -> sb.append(String.format("\\u%04x", c.code))
                else -> sb.append(c)
            }
        }
        sb.append('"')
    }

    // ---------- สร้างค่า ----------
    /** ทศนิยม 2 ตำแหน่งแบบที่ Python repr ให้ (0.84, 5.0, 1797601975.32) */
    fun pyFloat(d: Double): String {
        var s = BigDecimal(d).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
        if (!s.contains('.')) s += ".0"
        return s
    }

    fun of(x: Any?): J = when (x) {
        null -> J.Null
        is J -> x
        is String -> J.S(x)
        is Boolean -> J.B(x)
        is Int, is Long -> J.N(x.toString())
        is Double -> J.N(pyFloat(x))
        is Float -> J.N(pyFloat(x.toDouble()))
        is Map<*, *> -> J.O(LinkedHashMap<String, J>().also { m -> x.forEach { (k, v) -> m[k.toString()] = of(v) } })
        is List<*> -> J.A(x.map { of(it) }.toMutableList())
        else -> J.S(x.toString())
    }

    fun obj(vararg kv: Pair<String, Any?>): J.O = J.O(LinkedHashMap<String, J>().also { m -> kv.forEach { m[it.first] = of(it.second) } })

    // ---------- ลายเซ็น (เหมือน signal_share.sign / verify) ----------
    fun hmac(text: String, key: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    fun sign(o: J.O, key: String): String {
        val body = J.O(LinkedHashMap(o.m.filterKeys { it != "sig" }))
        return hmac(canon(body), key)
    }

    fun verify(o: J.O, key: String): Boolean {
        val sig = (o["sig"] as? J.S)?.v ?: return false
        val body = J.O(LinkedHashMap(o.m.filterKeys { !it.startsWith("_") && it != "sig" }))
        val mine = hmac(canon(body), key)
        return java.security.MessageDigest.isEqual(mine.toByteArray(), sig.toByteArray())
    }

    /** เพิ่ม v=1 + sig แล้วคืนข้อความที่ส่งได้ (เหมือน publish ใน signal_share.py) */
    fun signed(o: J.O, key: String): String {
        o.m["v"] = J.N("1")
        o.m.remove("sig")
        o.m["sig"] = J.S(sign(o, key))
        return canon(o)
    }
}
