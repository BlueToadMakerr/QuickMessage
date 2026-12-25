package app.quickmessage.chat

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputContentInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.WebView

/**
 * A WebView whose keyboard may offer pictures (Gboard's clipboard / GIF / sticker suggestions) while the page says the focused box takes
 * them (the message box). Everywhere else (search, names, settings) the keyboard is told "no pictures here" so it doesn't offer what the
 * box can't take. [onImage] receives a picture the keyboard inserted.
 */
class ImageWebView(ctx: Context, private val onImage: (InputContentInfo, Int) -> Boolean) : WebView(ctx) {
    @Volatile private var accept = false

    /** The page says whether the box that has the focus takes pictures; the keyboard is restarted so it hears the change. */
    fun setAccept(on: Boolean) {
        if (accept == on) return
        accept = on
        post { try { (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).restartInput(this) } catch (_: Throwable) {} }
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val ic = super.onCreateInputConnection(outAttrs) ?: return null
        if (Build.VERSION.SDK_INT < 25 || !accept) return ic
        outAttrs.contentMimeTypes = arrayOf("image/png", "image/jpeg", "image/gif", "image/webp")
        return object : InputConnectionWrapper(ic, false) {
            override fun commitContent(info: InputContentInfo, flags: Int, opts: Bundle?): Boolean = onImage(info, flags)
        }
    }
}
