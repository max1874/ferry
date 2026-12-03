package com.max1874.ferry

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.InputStream
import java.io.OutputStream

interface ExportDestination {
    fun selected(origin: String): String?
    fun select(origin: String, tree: String)
    suspend fun export(tree: String, endpoint: ServerEndpoint, token: String, progress: (String) -> Unit): String
}

internal class AndroidExportDestination(context: Context, api: ExportApi) : ExportDestination {
    private val resolver = context.contentResolver
    private val selections = context.getSharedPreferences("export-folders", Context.MODE_PRIVATE)
    private val manager = ExportManager(api, ExportReceipts(context.filesDir.resolve("export-receipts-v1")), context.cacheDir)
    override fun selected(origin: String): String? = selections.getString(origin, null)
    override fun select(origin: String, tree: String) {
        val uri = Uri.parse(tree)
        require(uri.scheme == ContentResolver.SCHEME_CONTENT && DocumentsContract.isTreeUri(uri)) { "Select a writable document folder." }
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        resolver.takePersistableUriPermission(uri, flags)
        val old = selected(origin)
        check(selections.edit().putString(origin, tree).commit()) { "Could not remember the selected folder." }
        if (old != null && old != tree && old !in selections.all.values) {
            try { resolver.releasePersistableUriPermission(Uri.parse(old), flags) } catch (_: SecurityException) { /* already revoked */ }
        }
    }

    override suspend fun export(tree: String, endpoint: ServerEndpoint, token: String, progress: (String) -> Unit): String =
        manager.run(SafTree(resolver, Uri.parse(tree)), endpoint, token, progress)
}

private class SafTree(private val resolver: ContentResolver, private val tree: Uri) : ExportTree {
    override val parent = document(DocumentsContract.getTreeDocumentId(tree)).toString()
    private fun document(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)

    // Never follow a provider-supplied handle outside the selected tree (or one carrying extra parameters).
    private fun handle(uri: Uri?): String {
        val result = checkNotNull(uri) { "The folder provider did not return a document." }
        check(document(DocumentsContract.getDocumentId(result)) == result) { "Invalid folder provider handle." }
        return result.toString()
    }

    private suspend fun <T> call(block: (CancellationSignal) -> T): T {
        val signal = CancellationSignal()
        return withBlockingCancellation(signal::cancel) { block(signal) }
    }

    override suspend fun children(parent: String): List<ExportNode> = call { signal ->
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(Uri.parse(parent)))
        val columns = arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)
        val cursor = checkNotNull(resolver.query(uri, columns, null, null, null, signal)) { "Cannot list the export folder. Select it again." }
        cursor.use {
            check(!it.extras.getBoolean(DocumentsContract.EXTRA_LOADING) && !it.extras.containsKey(DocumentsContract.EXTRA_ERROR)) {
                "The provider has not returned a complete directory. Retry or choose a local folder."
            }
            val name = it.getColumnIndexOrThrow(columns[0]); val id = it.getColumnIndexOrThrow(columns[1])
            val mime = it.getColumnIndexOrThrow(columns[2]); val size = it.getColumnIndex(columns[3])
            buildList {
                while (it.moveToNext()) add(ExportNode(it.getString(name), document(it.getString(id)).toString(),
                    it.getString(mime) == Document.MIME_TYPE_DIR, if (size >= 0 && !it.isNull(size)) it.getLong(size).takeIf { n -> n >= 0 } else null))
            }
        }
    }

    private suspend fun namedOperation(name: String, action: () -> Uri?): String {
        currentCoroutineContext().ensureActive()
        return try {
            handle(action())
        } catch (error: Exception) {
            if (error is SecurityException || error is CancellationException) throw error
            throw IllegalStateException("The provider could not create the exact name $name. Choose a local folder supporting dotfiles and rename.", error)
        }
    }

    override suspend fun create(parent: String, name: String, directory: Boolean): String = namedOperation(name) {
        val type = when {
            directory -> Document.MIME_TYPE_DIR
            name.endsWith(".txt") -> "text/plain"
            else -> "application/octet-stream"
        }
        DocumentsContract.createDocument(resolver, Uri.parse(parent), type, name)
    }

    override suspend fun rename(handle: String, name: String): String = namedOperation(name) {
        DocumentsContract.renameDocument(resolver, Uri.parse(handle), name)
    }

    override suspend fun remove(handle: String) {
        currentCoroutineContext().ensureActive()
        check(DocumentsContract.deleteDocument(resolver, Uri.parse(handle))) { "Could not remove the previous export document." }
    }

    private suspend fun descriptor(handle: String, mode: String): ParcelFileDescriptor =
        checkNotNull(call { resolver.openFileDescriptor(Uri.parse(handle), mode, it) }) { "Cannot open the export document." }

    override suspend fun read(handle: String, block: suspend (InputStream) -> Unit) {
        ParcelFileDescriptor.AutoCloseInputStream(descriptor(handle, "r")).use { stream ->
            withBlockingCancellation(stream::close) { block(stream) }
        }
    }

    override suspend fun write(handle: String, block: suspend (OutputStream) -> Unit) {
        ParcelFileDescriptor.AutoCloseOutputStream(descriptor(handle, "wt")).use { stream ->
            withBlockingCancellation(stream::close) { block(stream) }
        }
    }
}
