package app.quickmessage.chat

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File

/**
 * Hands the phone's messaging service a file to read (a message to send) or write (a message being downloaded). Only files that this
 * app created in its own cache/mms folder can be reached, by their random names.
 */
class MmsFileProvider : ContentProvider() {
    companion object {
        fun authority(ctx: Context) = ctx.packageName + ".mmsfile"
        fun uriFor(ctx: Context, f: File): Uri = Uri.parse("content://" + authority(ctx) + "/" + Uri.encode(f.name))
    }
    override fun onCreate() = true
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context ?: return null
        val name = uri.lastPathSegment ?: return null
        if (name.contains("/") || name.contains("..")) return null
        val f = File(File(ctx.cacheDir, "mms"), name)
        if (!f.exists()) { if (mode.contains("w")) { f.parentFile?.mkdirs(); f.createNewFile() } else return null }
        val m = if (mode.contains("w")) ParcelFileDescriptor.MODE_READ_WRITE else ParcelFileDescriptor.MODE_READ_ONLY
        return ParcelFileDescriptor.open(f, m)
    }
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, v: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}
