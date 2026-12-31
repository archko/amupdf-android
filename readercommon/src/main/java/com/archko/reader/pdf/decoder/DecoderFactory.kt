package com.archko.reader.pdf.decoder

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import com.archko.reader.pdf.decoder.internal.ImageDecoder
import com.archko.reader.pdf.entity.DocumentInfo
import com.archko.reader.pdf.util.FileTypeUtils
import com.archko.reader.pdf.util.Logger
import java.io.File

/**
 * Creates the appropriate ImageDecoder for a file/uri/directory.
 */
object DecoderFactory {

    @JvmStatic
    fun create(
        context: Context?,
        path: String?,
        uri: String? = null,
        contentResolver: ContentResolver? = context?.contentResolver,
        password: String? = null
    ): ImageDecoder {
        val resolver = contentResolver
        val documents = buildDocuments(path, uri, resolver)
        val displayPath = path ?: uri ?: ""
        val first = documents.firstOrNull()
        val decoder: ImageDecoder = when {
            documents.size > 1 || (path != null && File(path).isDirectory) -> {
                ImagesDecoder(documents, resolver, displayPath)
            }

            first != null && FileTypeUtils.isDjvuFile(displayPath) -> {
                DjvuDecoder(first, resolver)
            }

            first != null && FileTypeUtils.isTiffFile(displayPath) -> {
                TiffDecoder(first, resolver)
            }

            first != null && (FileTypeUtils.isImageFile(displayPath) || FileTypeUtils.isImageMimeType(first.mimeType ?: "")) -> {
                ImagesDecoder(documents, resolver, displayPath)
            }

            else -> {
                val pdf = PdfDecoder(
                    first ?: DocumentInfo(uri = uri, path = path),
                    resolver
                )
                if (pdf.needsPassword && !password.isNullOrEmpty()) {
                    pdf.authenticatePassword(password)
                }
                pdf
            }
        }
        Logger.d("DecoderFactory", "create path=$displayPath, decoder=${decoder.javaClass.simpleName}, pages=${decoder.pageCount}")
        return decoder
    }

    private fun buildDocuments(
        path: String?,
        uri: String?,
        resolver: ContentResolver?
    ): List<DocumentInfo> {
        if (!path.isNullOrBlank()) {
            val file = File(path)
            if (file.isDirectory) {
                val files = file.listFiles { child ->
                    child.isFile && !child.isHidden && FileTypeUtils.isImageFile(child.absolutePath)
                }?.sortedWith(compareByDescending<File> { it.lastModified() }) ?: emptyList()
                return files.map { toDocumentInfo(it.absolutePath, null, resolver) }
            }
            return listOf(toDocumentInfo(path, uri, resolver))
        }
        return listOf(toDocumentInfo(null, uri, resolver))
    }

    private fun toDocumentInfo(
        path: String?,
        uri: String?,
        resolver: ContentResolver?
    ): DocumentInfo {
        var fileSize = 0L
        if (!path.isNullOrBlank()) {
            val file = File(path)
            if (file.exists()) {
                fileSize = file.length()
            }
        }
        var mimeType: String? = null
        var ext: String? = null
        if (!path.isNullOrBlank()) {
            ext = path.substringAfterLast('.', "").lowercase()
        } else if (!uri.isNullOrBlank()) {
            ext = uri.substringAfterLast('.', "").lowercase()
        }
        if (!ext.isNullOrBlank()) {
            mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        }
        if (mimeType == null && !uri.isNullOrBlank() && resolver != null) {
            try {
                mimeType = resolver.getType(Uri.parse(uri))
            } catch (_: Exception) {
            }
        }
        return DocumentInfo(
            uri = uri,
            path = path,
            fileSize = fileSize,
            mimeType = mimeType,
            ext = ext
        )
    }
}
