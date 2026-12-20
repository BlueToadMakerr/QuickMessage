package app.quickmessage.chat

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle

/** "Send a text to this number" from another app (a phone number in a web page, a contact card): opens the texts page on that number. */
class SmsComposeActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val to = intent?.data?.schemeSpecificPart?.substringBefore('?')?.trim().orEmpty()
        val text = intent?.getStringExtra("sms_body") ?: intent?.getStringExtra(Intent.EXTRA_TEXT) ?: ""
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("smsTo", to).putExtra("smsBody", text)
        startActivity(i)
        finish()
    }
}
