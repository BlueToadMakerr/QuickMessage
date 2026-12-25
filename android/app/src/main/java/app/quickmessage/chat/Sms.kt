package app.quickmessage.chat

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Text messages (SMS and MMS). QuickMessage works as the phone's default messaging app, so Android hands it every text and picture
 * message and it keeps them in the phone's own message store. This file reads and writes that store and sends / receives; nothing leaves
 * the phone from here. Copying texts to the account (encrypted, only after the person turns it on) is done by the website page.
 */
object Sms {
    const val CH = "texts"
    private val PERMS_BASE = arrayOf(Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS)

    // ---- companion mode: when QuickMessage is NOT the default app Android lets it read texts and send them, but not write the
    // phone's store. So sent texts and "read" marks are kept in QuickMessage's own private file instead.
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("sms_local", Context.MODE_PRIVATE)
    private fun localSent(ctx: Context): JSONArray = try { JSONArray(prefs(ctx).getString("sent", "[]")) } catch (_: Throwable) { JSONArray() }
    @Synchronized private fun saveLocalSent(ctx: Context, a: JSONArray) {
        val keep = JSONArray(); val from = if (a.length() > 400) a.length() - 400 else 0
        for (i in from until a.length()) keep.put(a.get(i))
        prefs(ctx).edit().putString("sent", keep.toString()).apply()
    }
    private fun readMark(ctx: Context, th: Long): Long = prefs(ctx).getLong("read$th", 0L)
    private fun threadOf(ctx: Context, to: String): Long = try { Telephony.Threads.getOrCreateThreadId(ctx, to) } catch (_: Throwable) { 0L }
    @Synchronized fun setLocalState(ctx: Context, k: String, st: String) {
        val a = localSent(ctx); for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (o.optString("k") == k) o.put("st", st) }
        saveLocalSent(ctx, a)
    }
    /** What the person sees about how texts work right now (shown on the texts page and in developer info). */
    fun mode(ctx: Context): String = if (isDefault(ctx)) "default" else if (hasPerms(ctx)) "companion" else "off"

    fun isDefault(ctx: Context): Boolean = try { Telephony.Sms.getDefaultSmsPackage(ctx) == ctx.packageName } catch (_: Throwable) { false }
    fun has(ctx: Context, p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    fun hasPerms(ctx: Context) = PERMS_BASE.all { has(ctx, it) }
    fun permsToAsk(ctx: Context): Array<String> {
        val l = ArrayList<String>()
        for (p in PERMS_BASE) if (!has(ctx, p)) l.add(p)
        if (!has(ctx, Manifest.permission.RECEIVE_MMS)) l.add(Manifest.permission.RECEIVE_MMS)
        if (!has(ctx, Manifest.permission.RECEIVE_WAP_PUSH)) l.add(Manifest.permission.RECEIVE_WAP_PUSH)
        if (!has(ctx, Manifest.permission.READ_PHONE_STATE)) l.add(Manifest.permission.READ_PHONE_STATE)
        if (Build.VERSION.SDK_INT >= 26 && !has(ctx, Manifest.permission.READ_PHONE_NUMBERS)) l.add(Manifest.permission.READ_PHONE_NUMBERS)
        return l.toTypedArray()
    }

    /** Tells the open page that texts changed (a new one came in, or a send finished). */
    fun changed(ctx: Context) {
        MainActivity.instance?.let { a -> a.runOnUiThread { try { a.evalJs("window.__qmSmsChanged&&window.__qmSmsChanged()") } catch (_: Throwable) {} } }
    }

    // ------------------------------------------------------------------ SIMs
    fun sims(ctx: Context): JSONArray {
        val out = JSONArray()
        try {
            if (!has(ctx, Manifest.permission.READ_PHONE_STATE)) return out
            val sm = ctx.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
            val list = sm.activeSubscriptionInfoList ?: return out
            for (s in list) {
                var num = ""
                try {
                    num = if (Build.VERSION.SDK_INT >= 33) sm.getPhoneNumber(s.subscriptionId) else (s.number ?: "")
                } catch (_: Throwable) {}
                out.put(JSONObject().put("sub", s.subscriptionId).put("slot", s.simSlotIndex).put("label", (s.displayName ?: "SIM ${s.simSlotIndex + 1}").toString()).put("number", num ?: ""))
            }
        } catch (_: Throwable) {}
        return out
    }

    private fun mgr(ctx: Context, sub: Int): SmsManager {
        return try {
            if (sub >= 0) {
                if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java).createForSubscriptionId(sub)
                else SmsManager.getSmsManagerForSubscriptionId(sub)
            } else if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java) else SmsManager.getDefault()
        } catch (_: Throwable) { SmsManager.getDefault() }
    }

    // ------------------------------------------------------------------ names
    fun contactName(ctx: Context, number: String): String {
        if (number.isBlank() || !has(ctx, Manifest.permission.READ_CONTACTS)) return ""
        try {
            val uri = Uri.withAppendedPath(android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
            ctx.contentResolver.query(uri, arrayOf(android.provider.ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) return it.getString(0) ?: "" }
        } catch (_: Throwable) {}
        return ""
    }

    // ------------------------------------------------------------------ reading
    private fun canonical(ctx: Context): Map<Long, String> {
        val m = HashMap<Long, String>()
        try { ctx.contentResolver.query(Uri.parse("content://mms-sms/canonical-addresses"), null, null, null, null)?.use { c ->
            val i = c.getColumnIndex("_id"); val a = c.getColumnIndex("address")
            while (c.moveToNext()) m[c.getLong(i)] = c.getString(a) ?: ""
        } } catch (_: Throwable) {}
        return m
    }

    /** The conversations, newest first: [{th, addrs, snippet, ts, unread}]. */
    fun threads(ctx: Context, limit: Int): JSONArray {
        val out = JSONArray()
        val canon = canonical(ctx)
        try {
            ctx.contentResolver.query(Uri.parse("content://mms-sms/conversations?simple=true"), null, null, null, "date DESC")?.use { c ->
                val iId = c.getColumnIndex("_id"); val iDate = c.getColumnIndex("date"); val iRec = c.getColumnIndex("recipient_ids")
                val iSnip = c.getColumnIndex("snippet"); val iRead = c.getColumnIndex("read")
                var n = 0
                while (c.moveToNext() && n < limit) {
                    val addrs = JSONArray()
                    for (r in (if (iRec >= 0) c.getString(iRec) ?: "" else "").split(" ")) { val id = r.toLongOrNull() ?: continue; canon[id]?.let { if (it.isNotBlank()) addrs.put(it) } }
                    val names = JSONArray()
                    for (i in 0 until addrs.length()) names.put(contactName(ctx, addrs.getString(i)))
                    out.put(JSONObject().put("th", c.getLong(iId)).put("addrs", addrs).put("names", names)
                        .put("snippet", if (iSnip >= 0) c.getString(iSnip) ?: "" else "").put("ts", if (iDate >= 0) c.getLong(iDate) else 0L)
                        .put("unread", iRead >= 0 && c.getInt(iRead) == 0))
                    n++
                }
            }
        } catch (_: Throwable) {}
        if (isDefault(ctx)) return out
        // companion mode: read state is ours, and texts we sent are only in our own log
        val list = ArrayList<JSONObject>(); for (i in 0 until out.length()) list.add(out.getJSONObject(i))
        for (t in list) if (t.optBoolean("unread") && t.optLong("ts") <= readMark(ctx, t.optLong("th"))) t.put("unread", false)
        val sent = localSent(ctx)
        for (i in 0 until sent.length()) {
            val o = sent.getJSONObject(i); val th = o.optLong("th"); val ts = o.optLong("ts")
            val t = list.firstOrNull { it.optLong("th") == th }
            if (t != null) { if (ts > t.optLong("ts")) { t.put("ts", ts); t.put("snippet", o.optString("text")) } }
            else if (th != 0L) list.add(JSONObject().put("th", th).put("addrs", JSONArray().put(o.optString("addr"))).put("names", JSONArray().put(contactName(ctx, o.optString("addr"))))
                .put("snippet", o.optString("text")).put("ts", ts).put("unread", false))
        }
        list.sortByDescending { it.optLong("ts") }
        val res = JSONArray(); for (t in list.take(limit)) res.put(t); return res
    }

    private fun smsObj(c: android.database.Cursor): JSONObject {
        fun s(n: String) = c.getColumnIndex(n).let { if (it >= 0) c.getString(it) ?: "" else "" }
        fun l(n: String) = c.getColumnIndex(n).let { if (it >= 0) c.getLong(it) else 0L }
        val type = l("type").toInt()
        val st = when (type) { 1 -> "in"; 2 -> "sent"; 4, 6 -> "sending"; 5 -> "failed"; else -> "sent" }
        return JSONObject().put("k", "s" + l("_id")).put("th", l("thread_id")).put("kind", "sms").put("out", type != 1)
            .put("addr", s("address")).put("text", s("body")).put("ts", l("date")).put("st", st).put("read", l("read") != 0L)
    }

    private fun mmsAddrs(ctx: Context, id: Long): Pair<String, List<String>> {
        var from = ""; val to = ArrayList<String>()
        try { ctx.contentResolver.query(Uri.parse("content://mms/$id/addr"), arrayOf("address", "type"), null, null, null)?.use { c ->
            while (c.moveToNext()) { val a = c.getString(0) ?: ""; if (!a.contains("insert-address-token")) { if (c.getInt(1) == 137) from = a else to.add(a) } }
        } } catch (_: Throwable) {}
        return Pair(from, to)
    }

    private fun mmsObj(ctx: Context, c: android.database.Cursor): JSONObject {
        fun l(n: String) = c.getColumnIndex(n).let { if (it >= 0) c.getLong(it) else 0L }
        val id = l("_id"); val box = l("msg_box").toInt()
        val (from, to) = mmsAddrs(ctx, id)
        val parts = JSONArray(); val text = StringBuilder()
        try { ctx.contentResolver.query(Uri.parse("content://mms/part"), arrayOf("_id", "ct", "name", "text", "cl", "_size"), "mid=?", arrayOf(id.toString()), null)?.use { p ->
            while (p.moveToNext()) {
                val ct = p.getString(1) ?: ""
                if (ct == "application/smil") continue
                if (ct.startsWith("text/")) { val t = p.getString(3) ?: ""; if (t.isNotEmpty()) { if (text.isNotEmpty()) text.append("\n"); text.append(t) } }
                else parts.put(JSONObject().put("pid", p.getLong(0)).put("mime", ct).put("name", p.getString(2) ?: p.getString(4) ?: "").put("size", p.getLong(5)))
            }
        } } catch (_: Throwable) {}
        val st = when (box) { 1 -> "in"; 4 -> "sending"; 5 -> "failed"; else -> "sent" }
        return JSONObject().put("k", "m" + id).put("th", l("thread_id")).put("kind", "mms").put("out", box != 1).put("addr", from)
            .put("to", JSONArray(to)).put("text", text.toString()).put("parts", parts).put("ts", l("date") * 1000L).put("st", st).put("read", l("read") != 0L)
    }

    private fun collect(ctx: Context, smsSel: String?, smsArgs: Array<String>?, mmsSel: String?, mmsArgs: Array<String>?, limit: Int): JSONArray {
        val all = ArrayList<JSONObject>()
        try { ctx.contentResolver.query(Telephony.Sms.CONTENT_URI, null, smsSel, smsArgs, "date DESC")?.use { c -> var n = 0; while (c.moveToNext() && n < limit) { all.add(smsObj(c)); n++ } } } catch (_: Throwable) {}
        try { ctx.contentResolver.query(Telephony.Mms.CONTENT_URI, null, mmsSel, mmsArgs, "date DESC")?.use { c -> var n = 0; while (c.moveToNext() && n < limit) { all.add(mmsObj(ctx, c)); n++ } } } catch (_: Throwable) {}
        if (!isDefault(ctx)) {
            val sent = localSent(ctx)
            for (i in 0 until sent.length()) {
                val o = sent.getJSONObject(i)
                if (smsSel != null && smsSel.startsWith("thread_id=?") && o.optLong("th").toString() != smsArgs!![0]) continue
                if (smsSel != null && smsSel.startsWith("date>?") && o.optLong("ts") <= smsArgs!![0].toLong()) continue
                if (smsSel != null && smsSel.contains("date<?") && o.optLong("ts") >= smsArgs!![1].toLong()) continue
                all.add(JSONObject(o.toString()).put("kind", "sms").put("out", true))
            }
            for (o in all) if (!o.optBoolean("out") && !o.optBoolean("read") && o.optLong("ts") <= readMark(ctx, o.optLong("th"))) o.put("read", true)
        }
        all.sortBy { it.optLong("ts") }
        val tail = if (all.size > limit) all.subList(all.size - limit, all.size) else all
        val out = JSONArray(); for (o in tail) out.put(o); return out
    }

    /** The newest [limit] messages of a conversation, oldest first (before [beforeMs] when given). */
    fun messages(ctx: Context, th: Long, beforeMs: Long, limit: Int): JSONArray {
        val b = if (beforeMs > 0) beforeMs else Long.MAX_VALUE / 2
        return collect(ctx, "thread_id=? AND date<?", arrayOf(th.toString(), b.toString()), "thread_id=? AND date<?", arrayOf(th.toString(), (b / 1000L).toString()), limit)
    }

    /** Everything newer than [sinceMs] in any conversation, oldest first (for copying to the account). */
    fun since(ctx: Context, sinceMs: Long, limit: Int): JSONArray =
        collect(ctx, "date>?", arrayOf(sinceMs.toString()), "date>?", arrayOf((sinceMs / 1000L).toString()), limit)

    fun partData(ctx: Context, pid: Long, maxBytes: Int): String {
        try { ctx.contentResolver.openInputStream(Uri.parse("content://mms/part/$pid"))?.use { i ->
            val bytes = i.readBytes(); if (bytes.size > maxBytes) return ""
            return Base64.encodeToString(bytes, Base64.NO_WRAP)
        } } catch (_: Throwable) {}
        return ""
    }

    fun markRead(ctx: Context, th: Long) {
        if (!isDefault(ctx)) prefs(ctx).edit().putLong("read$th", System.currentTimeMillis()).apply()
        else try {
            val v = ContentValues().put2("read", 1).put2("seen", 1)
            ctx.contentResolver.update(Telephony.Sms.CONTENT_URI, v, "thread_id=? AND read=0", arrayOf(th.toString()))
            ctx.contentResolver.update(Telephony.Mms.CONTENT_URI, v, "thread_id=? AND read=0", arrayOf(th.toString()))
        } catch (_: Throwable) {}
        try { (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(("sms$th").hashCode()) } catch (_: Throwable) {}
    }
    private fun ContentValues.put2(k: String, v: Int): ContentValues { put(k, v); return this }

    fun deleteThread(ctx: Context, th: Long) {
        if (!isDefault(ctx)) return          // only the default app may delete from the phone\'s store
        try { ctx.contentResolver.delete(Uri.parse("content://mms-sms/conversations/$th"), null, null) } catch (_: Throwable) {}
    }

    // ------------------------------------------------------------------ sending
    private fun pi(ctx: Context, action: String, uri: String, req: Int): PendingIntent =
        PendingIntent.getBroadcast(ctx, req, Intent(ctx, SmsSentReceiver::class.java).setAction(action).putExtra("uri", uri),
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0))

    fun sendSms(ctx: Context, sub: Int, to: String, text: String): JSONObject {
        if (to.isBlank() || text.isBlank()) return JSONObject().put("ok", false).put("err", "Nothing to send.")
        if (!isDefault(ctx)) return sendSmsCompanion(ctx, sub, to, text)
        return try {
            val v = ContentValues()
            v.put("address", to); v.put("body", text); v.put("date", System.currentTimeMillis()); v.put("type", 4); v.put("read", 1); v.put("seen", 1)
            if (sub >= 0) v.put("sub_id", sub)
            val row = ctx.contentResolver.insert(Telephony.Sms.CONTENT_URI, v)
            val m = mgr(ctx, sub)
            val parts = m.divideMessage(text)
            val req = (System.nanoTime() and 0xFFFFFF).toInt()
            if (parts.size > 1) {
                val sents = ArrayList<PendingIntent>(); for (i in parts.indices) sents.add(pi(ctx, "app.quickmessage.SMS_SENT", row.toString(), req + i))
                m.sendMultipartTextMessage(to, null, parts, sents, null)
            } else m.sendTextMessage(to, null, text, pi(ctx, "app.quickmessage.SMS_SENT", row.toString(), req), null)
            JSONObject().put("ok", true).put("k", "s" + (row?.lastPathSegment ?: ""))
        } catch (e: Throwable) { JSONObject().put("ok", false).put("err", (e.message ?: "Could not send").take(120)) }
    }

    /** Not the default app: send with SmsManager and keep our own record (Android will not let us write the phone's store). */
    private fun sendSmsCompanion(ctx: Context, sub: Int, to: String, text: String): JSONObject {
        if (!has(ctx, Manifest.permission.SEND_SMS)) return JSONObject().put("ok", false).put("err", "Texting is not allowed yet.")
        return try {
            val k = "l" + System.currentTimeMillis() + (System.nanoTime() % 1000)
            val rec = JSONObject().put("k", k).put("th", threadOf(ctx, to)).put("kind", "sms").put("out", true).put("addr", to).put("text", text)
                .put("ts", System.currentTimeMillis()).put("st", "sending").put("read", true)
            synchronized(this) { val a = localSent(ctx); a.put(rec); saveLocalSent(ctx, a) }
            val m = mgr(ctx, sub); val parts = m.divideMessage(text); val req = (System.nanoTime() and 0xFFFFFF).toInt()
            if (parts.size > 1) {
                val sents = ArrayList<PendingIntent>(); for (i in parts.indices) sents.add(pi(ctx, "app.quickmessage.SMS_SENT", "local:$k", req + i))
                m.sendMultipartTextMessage(to, null, parts, sents, null)
            } else m.sendTextMessage(to, null, text, pi(ctx, "app.quickmessage.SMS_SENT", "local:$k", req), null)
            JSONObject().put("ok", true).put("k", k)
        } catch (e: Throwable) { JSONObject().put("ok", false).put("err", (e.message ?: "Could not send").take(120)) }
    }

    /** Pictures / group messages. [parts] is [{mime, name, b64}]. */
    fun sendMms(ctx: Context, sub: Int, to: List<String>, text: String, parts: JSONArray): JSONObject {
        if (!isDefault(ctx)) return JSONObject().put("ok", false).put("err", "Picture and group messages need QuickMessage to be your messaging app (Android only lets that app send them). Choose it in Texts settings, or send a plain text.")
        return try {
            val ps = ArrayList<MmsPdu.Part>()
            if (text.isNotBlank()) ps.add(MmsPdu.Part("text/plain", "text.txt", text.toByteArray(Charsets.UTF_8)))
            for (i in 0 until parts.length()) { val o = parts.getJSONObject(i); ps.add(MmsPdu.Part(o.getString("mime"), o.optString("name", "file" + i), Base64.decode(o.getString("b64"), Base64.DEFAULT))) }
            if (ps.isEmpty() || to.isEmpty()) return JSONObject().put("ok", false).put("err", "Nothing to send.")
            val id = storeMms(ctx, 4, "", to, "", System.currentTimeMillis(), ps, true, sub)
            val f = File(ctx.cacheDir, "mms/send-" + UUID.randomUUID() + ".pdu"); f.parentFile?.mkdirs()
            f.writeBytes(MmsPdu.composeSend(to, "", ps))
            val uri = MmsFileProvider.uriFor(ctx, f)
            mgr(ctx, sub).sendMultimediaMessage(ctx, uri, null, null, pi(ctx, "app.quickmessage.MMS_SENT", "content://mms/$id", (System.nanoTime() and 0xFFFFFF).toInt()))
            JSONObject().put("ok", true).put("k", "m$id")
        } catch (e: Throwable) { JSONObject().put("ok", false).put("err", (e.message ?: "Could not send").take(120)) }
    }

    /** Writes an MMS into the phone's message store (box: 1 received, 2 sent, 4 sending). Returns its id. */
    fun storeMms(ctx: Context, box: Int, from: String, to: List<String>, subject: String, whenMs: Long, parts: List<MmsPdu.Part>, read: Boolean, sub: Int): Long {
        val others = LinkedHashSet<String>(); if (from.isNotBlank()) others.add(from); others.addAll(to.filter { it.isNotBlank() })
        val th = Telephony.Threads.getOrCreateThreadId(ctx, others)
        val v = ContentValues()
        v.put("thread_id", th); v.put("date", whenMs / 1000L); v.put("date_sent", whenMs / 1000L); v.put("msg_box", box); v.put("m_type", if (box == 1) 132 else 128)
        v.put("read", if (read) 1 else 0); v.put("seen", if (read) 1 else 0); v.put("sub", subject); v.put("sub_cs", 106); v.put("ct_t", "application/vnd.wap.multipart.related")
        v.put("m_id", "QM" + UUID.randomUUID().toString().take(12)); v.put("pri", 129); v.put("rr", 129); v.put("d_rpt", 129); v.put("v", 18)
        if (sub >= 0) v.put("sub_id", sub)
        val row = ctx.contentResolver.insert(Telephony.Mms.CONTENT_URI, v) ?: return -1
        val id = row.lastPathSegment?.toLongOrNull() ?: return -1
        val addrUri = Uri.parse("content://mms/$id/addr")
        fun addr(a: String, type: Int) { val c = ContentValues(); c.put("address", a); c.put("charset", 106); c.put("type", type); c.put("msg_id", id); try { ctx.contentResolver.insert(addrUri, c) } catch (_: Throwable) {} }
        if (box == 1) { addr(from, 137); for (a in to) addr(a, 151) } else { addr("insert-address-token", 137); for (a in to) addr(a, 151) }
        val partUri = Uri.parse("content://mms/$id/part")
        for ((i, p) in parts.withIndex()) {
            val c = ContentValues(); c.put("mid", id); c.put("ct", p.mime); c.put("name", p.name); c.put("cid", "<" + p.name + ">"); c.put("cl", p.name); c.put("seq", i)
            if (p.mime.startsWith("text/")) { c.put("chset", 106); c.put("text", String(p.data, Charsets.UTF_8)); try { ctx.contentResolver.insert(partUri, c) } catch (_: Throwable) {} }
            else {
                val pr = try { ctx.contentResolver.insert(partUri, c) } catch (_: Throwable) { null }
                if (pr != null) try { ctx.contentResolver.openOutputStream(pr)?.use { it.write(p.data) } } catch (_: Throwable) {}
            }
        }
        return id
    }

    // ------------------------------------------------------------------ notifications
    fun notifyIncoming(ctx: Context, th: Long, title: String, body: String) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH) == null) nm.createNotificationChannel(NotificationChannel(CH, "Text messages", NotificationManager.IMPORTANCE_HIGH))
            if (MainActivity.visible && MainActivity.smsOpen) return           // the page shows it
            val open = PendingIntent.getActivity(ctx, ("sms$th").hashCode(), Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra("sms", th),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(ctx, CH) else Notification.Builder(ctx)
            b.setSmallIcon(android.R.drawable.sym_action_chat).setContentTitle(title).setContentText(body).setAutoCancel(true).setContentIntent(open).setCategory(Notification.CATEGORY_MESSAGE)
            nm.notify(("sms$th").hashCode(), b.build())
        } catch (_: Throwable) {}
    }
}
