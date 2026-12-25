package app.quickmessage.chat

import android.content.pm.PackageManager
import android.os.Build
import android.webkit.JavascriptInterface
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * What the texts page can ask of the phone. Android shows every script on a page (including plugin windows) the same bridge objects, so
 * texts are protected by a secret: it is handed out only while the texts page itself (sms.html) is the page on screen, and the site's
 * own code keeps it in its own storage, which sandboxed plugin windows cannot read. Every call has to bring the secret.
 */
class SmsBridge(private val act: MainActivity) {
    private val ctx get() = act.applicationContext
    private val secret = UUID.randomUUID().toString() + UUID.randomUUID().toString()
    private val deny = JSONObject().put("ok", false).put("err", "Not allowed from this page.").toString()
    private fun ok(t: String) = t.length == secret.length && t == secret

    /** The secret, only while the texts page is showing. */
    @JavascriptInterface fun token(): String = if (MainActivity.smsPage) secret else ""

    @JavascriptInterface fun status(t: String): String = if (!ok(t)) deny else JSONObject()
        .put("ok", true).put("sdk", Build.VERSION.SDK_INT)
        .put("tel", ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY))
        .put("perms", Sms.hasPerms(ctx)).put("default", Sms.isDefault(ctx)).put("mode", Sms.mode(ctx))
        .put("contacts", Sms.has(ctx, android.Manifest.permission.READ_CONTACTS))
        .put("sims", Sms.sims(ctx)).toString()

    @JavascriptInterface fun askPerms(t: String) { if (ok(t)) act.runOnUiThread { act.askSmsPerms(false) } }
    @JavascriptInterface fun askContacts(t: String) { if (ok(t)) act.runOnUiThread { act.askSmsPerms(true) } }
    @JavascriptInterface fun askDefault(t: String) { if (ok(t)) act.runOnUiThread { act.askDefaultSms() } }

    @JavascriptInterface fun threads(t: String, limit: Int): String = if (!ok(t) || !Sms.hasPerms(ctx)) "[]" else Sms.threads(ctx, limit.coerceIn(1, 500)).toString()
    @JavascriptInterface fun messages(t: String, th: String, beforeMs: String, limit: Int): String {
        if (!ok(t)) return "[]"
        val id = th.toLongOrNull() ?: return "[]"
        return Sms.messages(ctx, id, beforeMs.toLongOrNull() ?: 0L, limit.coerceIn(1, 300)).toString()
    }
    @JavascriptInterface fun since(t: String, sinceMs: String, limit: Int): String =
        if (!ok(t)) "[]" else Sms.since(ctx, sinceMs.toLongOrNull() ?: 0L, limit.coerceIn(1, 500)).toString()
    @JavascriptInterface fun part(t: String, pid: String, maxBytes: Int): String {
        if (!ok(t)) return ""
        val id = pid.toLongOrNull() ?: return ""
        return Sms.partData(ctx, id, maxBytes.coerceIn(1000, 12_000_000))
    }
    @JavascriptInterface fun markRead(t: String, th: String) { if (ok(t)) { val id = th.toLongOrNull() ?: return; Sms.markRead(ctx, id) } }
    @JavascriptInterface fun deleteThread(t: String, th: String) { if (ok(t)) { val id = th.toLongOrNull() ?: return; Sms.deleteThread(ctx, id) } }
    @JavascriptInterface fun send(t: String, sub: Int, to: String, text: String): String = if (!ok(t)) deny else Sms.sendSms(ctx, sub, to.trim(), text).toString()
    @JavascriptInterface fun sendMms(t: String, sub: Int, toJson: String, text: String, partsJson: String): String {
        if (!ok(t)) return deny
        return try {
            val a = JSONArray(toJson); val to = ArrayList<String>(); for (i in 0 until a.length()) to.add(a.getString(i).trim())
            Sms.sendMms(ctx, sub, to, text, JSONArray(partsJson)).toString()
        } catch (e: Throwable) { JSONObject().put("ok", false).put("err", "Bad message").toString() }
    }
    /** The page says whether the texts screen is showing, so a new text does not also pop up a notification. */
    @JavascriptInterface fun setOpen(t: String, on: Boolean) { if (ok(t)) MainActivity.smsOpen = on }
}
