package app.quickmessage.chat

import java.io.ByteArrayOutputStream

/**
 * A small reader and writer for MMS messages (the WAP "m-send-req" / "m-retrieve-conf" binary format). It covers what ordinary picture
 * and group messages need: sender, recipients, subject and a list of parts (text, pictures, video, audio). Not a general MMS library.
 */
object MmsPdu {
    class Part(val mime: String, val name: String, val data: ByteArray)
    class Parsed(val from: String, val to: List<String>, val subject: String, val parts: List<Part>)

    // ------------------------------------------------------------------ writing
    private fun ByteArrayOutputStream.text(s: String) { write(s.toByteArray(Charsets.UTF_8)); write(0) }
    private fun uintvar(v: Int): ByteArray {
        var n = v; val tmp = ArrayList<Int>()
        tmp.add(n and 0x7F); n = n ushr 7
        while (n > 0) { tmp.add((n and 0x7F) or 0x80); n = n ushr 7 }
        return ByteArray(tmp.size) { tmp[tmp.size - 1 - it].toByte() }
    }

    /** An outgoing picture / group message. [to] are phone numbers. */
    fun composeSend(to: List<String>, subject: String, parts: List<Part>): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(0x8C); o.write(0x80)                                   // m-send-req
        o.write(0x98); o.text("T" + System.currentTimeMillis().toString(16))     // transaction id
        o.write(0x8D); o.write(0x90)                                   // MMS 1.0
        o.write(0x89); o.write(0x01); o.write(0x81)                    // from: the phone fills it in
        for (a in to) { o.write(0x97); o.text(a + "/TYPE=PLMN") }
        if (subject.isNotBlank()) { o.write(0x96); o.text(subject) }
        o.write(0x8A); o.write(0x80)                                   // personal
        o.write(0x8F); o.write(0x81)                                   // normal priority
        o.write(0x86); o.write(0x81)                                   // no delivery report
        o.write(0x90); o.write(0x81)                                   // no read report
        o.write(0x84); o.write(0xA3)                                   // content type: multipart/mixed (last header)
        o.write(uintvar(parts.size))
        for (p in parts) {
            val h = ByteArrayOutputStream()
            if (p.mime.startsWith("text/plain")) { h.write(0x03); h.write(0x83); h.write(0x81); h.write(0xEA) }      // text/plain; charset=utf-8
            else h.text(p.mime)
            if (p.name.isNotEmpty()) { h.write(0x8E); h.text(p.name) }                       // content location
            val hb = h.toByteArray()
            o.write(uintvar(hb.size)); o.write(uintvar(p.data.size)); o.write(hb); o.write(p.data)
        }
        return o.toByteArray()
    }

    // ------------------------------------------------------------------ reading
    private class R(val b: ByteArray, var p: Int = 0) {
        fun u8() = b[p++].toInt() and 0xFF
        fun peek() = b[p].toInt() and 0xFF
        fun uintvar(): Int { var v = 0; while (p < b.size) { val c = u8(); v = (v shl 7) or (c and 0x7F); if (c and 0x80 == 0) break }; return v }
        fun text(): String { val s = p; while (p < b.size && b[p].toInt() != 0) p++; val t = String(b, s, p - s, Charsets.UTF_8); if (p < b.size) p++; return t.trimStart('\u007F') }
        fun left() = b.size - p
    }

    /** Skips one WSP header value (short integer, short-length + bytes, length-quoted bytes, or a text string). */
    private fun skipValue(r: R) {
        val c = r.peek()
        when {
            c >= 0x80 -> r.p++
            c in 1..30 -> { r.p++; r.p += c }
            c == 31 -> { r.p++; val n = r.uintvar(); r.p += n }
            else -> r.text()
        }
    }

    /** The "content-location" of an m-notification-ind (where the message is downloaded from), or null. */
    fun notificationLocation(pdu: ByteArray): String? {
        try {
            val r = R(pdu)
            while (r.left() > 1) {
                val f = r.u8()
                if (f == 0x83) return r.text()
                skipValue(r)
            }
        } catch (_: Throwable) {}
        return null
    }

    private fun addr(s: String) = s.substringBefore("/TYPE=")

    /** An m-retrieve-conf (a downloaded message). */
    fun parse(pdu: ByteArray): Parsed? {
        try {
            val r = R(pdu)
            var from = ""; val to = ArrayList<String>(); var subject = ""
            var bodyStart = -1
            while (r.left() > 0) {
                val f = r.u8()
                when (f) {
                    0x89 -> {                                            // from
                        val len = r.uintvar(); val end = r.p + len
                        if (len > 1 && r.peek() == 0x80) { r.p++; from = addr(r.text()) } else r.p = end
                        r.p = end
                    }
                    0x97, 0x82, 0x81 -> { val s = r.text(); if (f == 0x97) to.add(addr(s)) }
                    0x96 -> {                                            // subject
                        if (r.peek() < 32) { val len = r.uintvar(); val end = r.p + len; if (len > 1) r.p++; subject = String(pdu, r.p, maxOf(0, end - r.p - 1), Charsets.UTF_8); r.p = end } else subject = r.text()
                    }
                    0x84 -> { skipContentType(r); bodyStart = r.p }
                    else -> skipValue(r)
                }
                if (bodyStart >= 0) break
            }
            if (bodyStart < 0) return null
            val parts = ArrayList<Part>()
            val n = r.uintvar()
            for (i in 0 until n) {
                val hl = r.uintvar(); val dl = r.uintvar()
                val hs = r.p; val he = hs + hl
                val h = R(pdu, hs)
                var mime = ""; var name = ""
                try {
                    val c = h.peek()
                    if (c >= 0x80) { mime = when (c) { 0x83 -> "text/plain"; 0x82 -> "text/html"; 0x9D -> "image/gif"; 0x9E -> "image/jpeg"; 0xA0 -> "image/png"; else -> "" }; h.p++ }
                    else if (c in 1..30) { val len = h.u8(); val e = h.p + len; if (h.peek() >= 0x80) { val w = h.u8(); mime = if (w == 0x83) "text/plain" else "" } else mime = h.text(); h.p = e }
                    else mime = h.text()
                    while (h.p < he) { val f = h.u8(); if (f == 0x8E || f == 0x97 || f == 0xC0) { val t = h.text(); if (f != 0xC0 && name.isEmpty()) name = t } else skipValue(h) }
                } catch (_: Throwable) {}
                val ds = he; val de = minOf(pdu.size, ds + dl)
                if (ds > pdu.size) break
                val data = pdu.copyOfRange(ds, de)
                r.p = de
                mime = mime.substringBefore(';').trim().lowercase()
                if (mime.isEmpty()) mime = sniff(data)
                if (mime == "application/smil") continue
                parts.add(Part(mime, name.ifEmpty { "part" + (i + 1) + extFor(mime) }, data))
            }
            return Parsed(from, to, subject, parts)
        } catch (_: Throwable) { return null }
    }

    private fun skipContentType(r: R) {
        val c = r.peek()
        if (c in 1..30) { r.p++; r.p += c } else if (c == 31) { r.p++; val n = r.uintvar(); r.p += n } else if (c >= 0x80) r.p++ else r.text()
    }

    fun sniff(d: ByteArray): String {
        fun at(i: Int) = if (i < d.size) d[i].toInt() and 0xFF else -1
        return when {
            at(0) == 0xFF && at(1) == 0xD8 -> "image/jpeg"
            at(0) == 0x89 && at(1) == 0x50 -> "image/png"
            at(0) == 0x47 && at(1) == 0x49 && at(2) == 0x46 -> "image/gif"
            at(4) == 0x66 && at(5) == 0x74 && at(6) == 0x79 && at(7) == 0x70 -> "video/mp4"
            at(0) == 0x52 && at(1) == 0x49 && at(8) == 0x57 && at(9) == 0x45 -> "image/webp"
            else -> "text/plain"
        }
    }
    fun extFor(m: String) = when (m) { "image/jpeg" -> ".jpg"; "image/png" -> ".png"; "image/gif" -> ".gif"; "image/webp" -> ".webp"; "video/mp4" -> ".mp4"; "text/plain" -> ".txt"; else -> "" }
}
