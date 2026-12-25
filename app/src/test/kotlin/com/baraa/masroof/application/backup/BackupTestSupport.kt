package com.baraa.masroof.application.backup

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import org.robolectric.Robolectric
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** True when [needle] appears anywhere in [haystack]. */
internal fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
    if (needle.isEmpty() || haystack.size < needle.size) return false
    for (start in 0..haystack.size - needle.size) {
        var matches = true
        for (index in needle.indices) {
            if (haystack[start + index] != needle[index]) {
                matches = false
                break
            }
        }
        if (matches) return true
    }
    return false
}

/** Writes a plain zip with [entries] in order. */
internal fun writeZip(output: OutputStream, entries: List<Pair<String, ByteArray>>) {
    ZipOutputStream(output).use { zip ->
        entries.forEach { (name, bytes) ->
            zip.putNextEntry(ZipEntry(name))
            zip.write(bytes)
            zip.closeEntry()
        }
    }
}

/** An encrypted backup envelope around a plain zip of [entries]. */
internal fun writeEncryptedPackage(
    file: File,
    passphrase: CharArray,
    kdfIterations: Int,
    entries: List<Pair<String, ByteArray>>,
): File {
    FileOutputStream(file).use { output ->
        BackupEnvelope.encrypt(output, passphrase, kdfIterations) { plain -> writeZip(plain, entries) }
    }
    return file
}

/**
 * The document the user picked, behind a provider that empties it only when the open mode has a `t`.
 * [beforeOpen] runs before that, so it can refuse the open. [placeholder] is a cloud provider that has not
 * fetched the document yet: it knows the size, but reading gives an empty file.
 */
internal class PickedDocument : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") {
            openModes += mode
            beforeOpen()
        }
        if (mode == "r" && placeholder) {
            val empty = File(file.path + ".placeholder").apply { writeBytes(ByteArray(0)) }
            return ParcelFileDescriptor.open(empty, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        val truncate = if ('t' in mode) ParcelFileDescriptor.MODE_TRUNCATE else 0
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE or truncate)
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (method == "android:deleteDocument") file.delete()
        return Bundle()
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor =
        MatrixCursor(arrayOf(OpenableColumns.SIZE)).apply { addRow(arrayOf(file.length())) }
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0

    companion object {
        lateinit var file: File
            private set
        val openModes = mutableListOf<String>()
        private var beforeOpen: () -> Unit = {}
        private var placeholder = false

        fun holding(file: File, content: ByteArray, placeholder: Boolean = false, beforeOpen: () -> Unit = {}): Uri {
            this.file = file.apply { writeBytes(content) }
            this.beforeOpen = beforeOpen
            this.placeholder = placeholder
            openModes.clear()
            Robolectric.buildContentProvider(PickedDocument::class.java).create("picked.documents")
            return Uri.parse("content://picked.documents/document/picked")
        }
    }
}
