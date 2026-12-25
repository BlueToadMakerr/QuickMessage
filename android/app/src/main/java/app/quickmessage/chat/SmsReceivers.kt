package app.quickmessage.chat

import android.app.Activity
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.provider.Telephony
import android.telephony.SmsManager
import java.io.File
import java.util.UUID

/** A text message arrived (only delivered to the default messaging app): keep it in the phone's store and tell the person. */
class SmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        val msgs = try { Telephony.Sms.Intents.getMessagesFromIntent(i) } catch (_: Throwable) { null } ?: return
        if (msgs.isEmpty()) return
        val from = msgs[0].originatingAddress ?: msgs[0].displayOriginatingAddress ?: ""
        val body = StringBuilder(); for (m in msgs) body.append(m.messageBody ?: "")
        val v = ContentValues()
        v.put("address", from); v.put("body", body.toString()); v.put("date", System.currentTimeMillis()); v.put("date_sent", msgs[0].timestampMillis)
        v.put("type", 1); v.put("read", 0); v.put("seen", 0)
        val sub = i.getIntExtra("subscription", -1); if (sub >= 0) v.put("sub_id", sub)
        try { ctx.contentResolver.insert(Telephony.Sms.CONTENT_URI, v) } catch (_: Throwable) {}
        val th = try { Telephony.Threads.getOrCreateThreadId(ctx, from) } catch (_: Throwable) { 0L }
        Sms.notifyIncoming(ctx, th, Sms.contactName(ctx, from).ifBlank { from }, body.toString())
        Sms.changed(ctx)
    }
}

/** Companion mode: Android tells every app with the SMS permission about a new text; the phone's own messaging app keeps it and notifies. */
class SmsReceivedReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        if (Sms.isDefault(ctx) || !Sms.hasPerms(ctx)) return      // the default app's receiver handles it
        Sms.changed(ctx)
    }
}

/** A picture message is waiting at the carrier: download it, keep it, tell the person. */
class MmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        val data = i.getByteArrayExtra("data") ?: return
        val loc = MmsPdu.notificationLocation(data) ?: return
        val sub = i.getIntExtra("subscription", -1)
        try {
            val f = File(ctx.cacheDir, "mms/dl-" + UUID.randomUUID() + ".pdu"); f.parentFile?.mkdirs(); f.createNewFile()
            val done = PendingIntent.getBroadcast(ctx, (System.nanoTime() and 0xFFFFFF).toInt(), Intent(ctx, MmsDownloadedReceiver::class.java).putExtra("file", f.path).putExtra("sub", sub),
                PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0))
            val m = if (sub >= 0 && Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java).createForSubscriptionId(sub) else SmsManager.getDefault()
            m.downloadMultimediaMessage(ctx, loc, MmsFileProvider.uriFor(ctx, f), null, done)
        } catch (_: Throwable) {}
    }
}

class MmsDownloadedReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        val path = i.getStringExtra("file") ?: return
        val f = File(path)
        try {
            if (resultCode == Activity.RESULT_OK && f.exists() && f.length() > 0) {
                val p = MmsPdu.parse(f.readBytes())
                if (p != null && (p.parts.isNotEmpty() || p.subject.isNotEmpty())) {
                    val id = Sms.storeMms(ctx, 1, p.from, p.to.filter { it.isNotBlank() }, p.subject, System.currentTimeMillis(), p.parts, false, i.getIntExtra("sub", -1))
                    if (id > 0) {
                        val txt = p.parts.firstOrNull { it.mime.startsWith("text/") }?.let { String(it.data, Charsets.UTF_8) }
                        val th = try { Telephony.Threads.getOrCreateThreadId(ctx, setOf(p.from)) } catch (_: Throwable) { 0L }
                        Sms.notifyIncoming(ctx, th, Sms.contactName(ctx, p.from).ifBlank { p.from }, txt ?: "Picture message")
                        Sms.changed(ctx)
                    }
                }
            }
        } catch (_: Throwable) {}
        try { f.delete() } catch (_: Throwable) {}
    }
}

/** The phone says whether a text / picture message left: mark it sent or failed. */
class SmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        val uri = i.getStringExtra("uri") ?: return
        val ok = resultCode == Activity.RESULT_OK
        if (uri.startsWith("local:")) { Sms.setLocalState(ctx, uri.substring(6), if (ok) "sent" else "failed"); Sms.changed(ctx); return }
        try {
            val v = ContentValues()
            if (i.action == "app.quickmessage.MMS_SENT") { v.put("msg_box", if (ok) 2 else 5); ctx.contentResolver.update(android.net.Uri.parse(uri), v, null, null) }
            else if (ok) { v.put("type", 2); ctx.contentResolver.update(android.net.Uri.parse(uri), v, null, null) }
            else { v.put("type", 5); ctx.contentResolver.update(android.net.Uri.parse(uri), v, null, null) }
        } catch (_: Throwable) {}
        Sms.changed(ctx)
    }
}

/** Required of a default messaging app: "reply by text" from the phone app's decline-with-message. */
class RespondViaMessageService : Service() {
    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        try {
            val to = i?.data?.schemeSpecificPart?.substringBefore('?')
            val text = i?.getStringExtra(Intent.EXTRA_TEXT)
            if (!to.isNullOrBlank() && !text.isNullOrBlank()) Sms.sendSms(this, -1, to, text)
        } catch (_: Throwable) {}
        stopSelf(id)
        return START_NOT_STICKY
    }
}
