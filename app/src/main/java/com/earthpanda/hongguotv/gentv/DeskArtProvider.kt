package com.earthpanda.hongguotv.gentv

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * Serves composed desk art to GenTV as `content://<package>.gentv/art/<kind>-<hash>.<ext>`.
 * Not exported: [GenTvDesk] grants read access per URI to the verified host only.
 */
class DeskArtProvider : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Desk art is read-only")
        val file = fileFor(requireNotNull(context).cacheDir, uri) ?: throw FileNotFoundException(uri.toString())
        if (!file.isFile) throw FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String? = when (uri.lastPathSegment?.substringAfterLast('.')) {
        "jpg" -> "image/jpeg"
        "png" -> "image/png"
        else -> null
    }

    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = throw UnsupportedOperationException()
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = throw UnsupportedOperationException()

    internal companion object {
        private val NAME = Regex("[a-z]{2,12}-[0-9a-f]{20}\\.(jpg|png)")

        fun authority(packageName: String) = "$packageName.gentv"

        fun artDir(cacheDir: File) = File(cacheDir, "gentv/art")

        fun uri(packageName: String, name: String): Uri =
            Uri.Builder().scheme("content").authority(authority(packageName)).appendPath("art").appendPath(name).build()

        fun fileFor(cacheDir: File, uri: Uri): File? {
            val segments = uri.pathSegments
            if (segments.size != 2 || segments[0] != "art" || !NAME.matches(segments[1])) return null
            return File(artDir(cacheDir), segments[1])
        }
    }
}
