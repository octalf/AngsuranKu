package com.freehtmltoapk.shell

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File

/**
 * Minimal replacement for androidx FileProvider: exposes files under cacheDir/shared
 * as content://<package>.fhta.files/<name>. Used for camera capture output and sharing.
 */
class FilesProvider : ContentProvider() {

    override fun onCreate() = true

    private fun fileFor(uri: Uri): File {
        val dir = File(context!!.cacheDir, "shared")
        val f = File(dir, uri.lastPathSegment ?: throw SecurityException("bad uri"))
        if (f.canonicalFile.parentFile != dir.canonicalFile) throw SecurityException("bad path")
        return f
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val f = fileFor(uri)
        val m = if (mode.contains('w')) {
            f.parentFile?.mkdirs()
            ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE
        } else ParcelFileDescriptor.MODE_READ_ONLY
        return ParcelFileDescriptor.open(f, m)
    }

    override fun getType(uri: Uri): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase())
            ?: "application/octet-stream"

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val f = fileFor(uri)
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val row = cols.map { if (it == OpenableColumns.SIZE) f.length() else if (it == OpenableColumns.DISPLAY_NAME) f.name else null }
        return MatrixCursor(cols, 1).apply { addRow(row.toTypedArray()) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object {
        fun authority(context: android.content.Context) = context.packageName + ".fhta.files"
        fun uriFor(context: android.content.Context, file: File): Uri =
            Uri.parse("content://${authority(context)}/${Uri.encode(file.name)}")
        fun sharedDir(context: android.content.Context) = File(context.cacheDir, "shared").apply { mkdirs() }
    }
}
