package de.steppicrew.kerf.export

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import java.io.FileNotFoundException
import java.io.IOException

/** The chosen export folder cannot be written any more (deleted, card removed, permission gone). */
class ExportFolderException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Where an export is written while it runs: invisible or hidden until [finish] makes it the
 * finished video (and returns its URI); [discard] removes it after a failure or cancel.
 */
interface ExportTarget {
    val uri: Uri

    fun finish(): Uri

    fun discard()
}

/** A pending MediaStore entry in Movies/Kerf, invisible to other apps until it is complete. */
class MediaStoreTarget(
    private val context: Context,
    name: String,
    mimeType: String,
) : ExportTarget {
    override val uri: Uri =
        context.contentResolver.insert(
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, mimeType)
                put(MediaStore.Video.Media.RELATIVE_PATH, DEFAULT_FOLDER)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            },
        ) ?: throw FileNotFoundException("Cannot create the video")

    override fun finish(): Uri {
        context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        return uri
    }

    override fun discard() {
        context.contentResolver.delete(uri, null, null)
    }

    companion object {
        const val DEFAULT_FOLDER = "Movies/Kerf"
    }
}

/**
 * A file in a folder the user chose (Storage Access Framework). It is written under a hidden
 * temporary name and renamed when complete, to the wanted name or, if that is taken, "name (2)".
 */
class FolderTarget(
    private val context: Context,
    private val tree: Uri,
    private val name: String,
) : ExportTarget {
    private val resolver = context.contentResolver
    private val folder = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    override val uri: Uri =
        try {
            // A neutral type keeps the provider from adding an extension to the temporary name.
            DocumentsContract.createDocument(resolver, folder, "application/octet-stream", ".$name.part")
        } catch (e: SecurityException) {
            throw ExportFolderException("No access to $tree", e)
        } catch (e: IllegalArgumentException) {
            throw ExportFolderException("Cannot use $tree", e)
        } catch (e: FileNotFoundException) {
            throw ExportFolderException("Folder $tree is gone", e)
        } ?: throw ExportFolderException("Cannot create a file in $tree")

    override fun finish(): Uri {
        val taken = childNames()
        val base = name.substringBeforeLast('.')
        val extension = name.substringAfterLast('.', "")
        val free =
            generateSequence(1) { it + 1 }
                .map { n -> if (n == 1) name else "$base ($n).$extension" }
                .first { it !in taken }
        return DocumentsContract.renameDocument(resolver, uri, free) ?: uri
    }

    override fun discard() {
        DocumentsContract.deleteDocument(resolver, uri)
    }

    private fun childNames(): Set<String> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(folder))
        return resolver
            .query(children, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }.orEmpty()
    }
}

/** A short name for the export folder [tree]: its path on the phone's storage, else its name. */
fun exportFolderLabel(
    context: Context,
    tree: Uri,
): String {
    val id = DocumentsContract.getTreeDocumentId(tree)
    val (volume, path) = id.substringBefore(':') to id.substringAfter(':', "")
    if (volume == "primary") return path.ifEmpty { "/" }
    val document = DocumentsContract.buildDocumentUriUsingTree(tree, id)
    return runCatching {
        context.contentResolver.query(document, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull() ?: id
}
