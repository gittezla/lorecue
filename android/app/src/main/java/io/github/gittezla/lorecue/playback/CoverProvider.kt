package io.github.gittezla.lorecue.playback

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import io.github.gittezla.lorecue.Lorecue
import java.io.FileNotFoundException

/**
 * Gives covers to Android Auto and the notification.
 *
 * The car can neither read files from the app's storage nor sign in to the server, so it gets addresses of the form
 * `content://<package>.cover/<book>`. The provider only serves covers and only for reading. If one is missing it
 * fetches it from the server once.
 */
class CoverProvider : ContentProvider() {
    private val fetching = Any()

    override fun onCreate() = true

    override fun getType(uri: Uri) = "image/jpeg"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val id = uri.lastPathSegment?.takeIf { uri.pathSegments.size == 1 && ID.matches(it) }
        if (id == null || mode != "r") throw FileNotFoundException("no cover at $uri")
        val lorecue = Lorecue.get(context ?: throw FileNotFoundException())
        val file = lorecue.covers.file(id)
        if (file.length() == 0L) {
            // One after the other, so that two requests for the same cover do not get in each other's way
            synchronized(fetching) {
                if (file.length() == 0L) runCatching { lorecue.covers.fetch(id) }
            }
        }
        if (file.length() == 0L) throw FileNotFoundException("no cover for $id")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object {
        /** Ids of Audiobookshelf are letters, digits, hyphens and underscores. Anything else is refused. */
        private val ID = Regex("[A-Za-z0-9_-]{1,80}")

        fun uri(context: Context, itemId: String): Uri =
            Uri.Builder().scheme("content").authority("${context.packageName}.cover").appendPath(itemId).build()
    }
}
