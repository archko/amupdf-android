package com.archko.reader.pdf.util

import com.archko.reader.pdf.entity.DocumentInfo
import java.io.File

private val IMAGE_EXTENSIONS = setOf(
    "jpg", "jpeg", "png", "gif", "bmp", "webp",
    "heif", "heic",
    "dng", "arw", "nef", "cr2", "cr3", "raf", "orf",
    "sr2", "srw", "x3f", "pef", "3fr", "rw2", "nrw", "crw"
)

private val DOCUMENT_EXTENSIONS = setOf(
    "pdf", "epub", "mobi", "azw", "azw2", "azw3", "azw4", "xps", "fb", "fb2",
    "pptx", "docx", "doc", "djvu", "djv", "txt", "md",
    "html", "xhtml", "svg"
)

private val TIFF_EXTENSIONS = setOf("jfif", "tiff", "tif")

object FileTypeUtils {

    private const val MAX_SIZE_MB = 120 * 1024 * 1024L

    fun isImageExtension(ext: String): Boolean {
        return ext.lowercase() in IMAGE_EXTENSIONS
    }

    fun isDocumentExtension(ext: String): Boolean {
        return ext.lowercase() in DOCUMENT_EXTENSIONS
    }

    fun isTiffExtension(ext: String): Boolean {
        return ext.lowercase() in TIFF_EXTENSIONS
    }

    fun isImageMimeType(mimeType: String): Boolean {
        val mt = mimeType.lowercase()
        return (mt.startsWith("image/") && mt != "image/tiff" && mt != "image/jfif" && mt != "image/svg+xml" && mt != "image/vnd.djvu")
                || mt.startsWith("raw/")
    }

    fun isDocumentMimeType(mimeType: String): Boolean {
        val mt = mimeType.lowercase()
        return when {
            mt in setOf(
                "application/pdf", "application/epub+zip", "application/vnd.ms-powerpoint",
                "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "text/plain", "text/html", "text/markdown", "image/svg+xml",
                "application/x-mobipocket-ebook", "application/vnd.amazon.ebook",
                "application/vnd.ms-xpsdocument",
                "application/x-fictionbook+xml", "image/vnd.djvu",
                "application/vnd.comicbook+zip", "application/x-cbz"
            ) -> true
            mt.startsWith("text/") -> true
            else -> false
        }
    }

    fun isTiffMimeType(mimeType: String): Boolean {
        val mt = mimeType.lowercase()
        return mt in setOf("image/tiff", "image/jfif")
    }

    fun isImageFile(path: String): Boolean {
        return isSupportedImageFile(path)
    }

    fun isValidImageFile(file: File): Boolean {
        return file.exists()
                && file.isFile
                && isImageFile(file.absolutePath)
                && file.length() <= MAX_SIZE_MB
    }

    fun isAccetableImageFile(file: File): Boolean {
        return file.exists()
                && file.isFile
                && isImageFile(file.absolutePath)
    }

    fun isHeifFormat(file: File): Boolean {
        val extension = file.extension.lowercase()
        return extension == "heic" || extension == "heif"
    }

    fun isDocumentFile(path: String): Boolean {
        val ext = path.substringAfterLast('.', "").lowercase()
        return isDocumentExtension(ext)
    }

    fun isTiffFile(path: String): Boolean {
        val ext = path.substringAfterLast('.', "").lowercase()
        return isTiffExtension(ext)
    }

    fun isDjvuFile(path: String): Boolean {
        val ext = path.substringAfterLast('.', "").lowercase()
        return ext == "djvu" || ext == "djv"
    }

    fun shouldSaveProgress(documents: List<DocumentInfo>): Boolean {
        return documents.size == 1 && isDocument(documents.first())
    }

    fun shouldShowOutline(documents: List<DocumentInfo>): Boolean {
        return documents.size == 1 && isDocument(documents.first())
    }

    private fun isDocument(document: DocumentInfo): Boolean {
        val path = document.path ?: document.uri ?: ""
        if (path.isNotEmpty() && isDocumentFile(path)) {
            return true
        }
        val ext = document.ext ?: ""
        if (ext.isNotEmpty() && isDocumentExtension(ext)) {
            return true
        }
        val mimeType = document.mimeType
        return mimeType != null && isDocumentMimeType(mimeType)
    }

    fun filterFilesBySize(files: List<File>): List<File> {
        return files.filter { file ->
            file.exists()
                    && file.length() <= MAX_SIZE_MB
        }
    }

    fun isReflowable(path: String): Boolean {
        val ext = path.substringAfterLast('.', "").lowercase()
        return ext in setOf(
            "cbz", "epub", "mobi", "azw", "azw2", "azw3", "azw4",
            "pptx", "docx", "doc", "xlsx", "html", "xhtml", "txt", "md"
        )
    }

    fun isSupportedImageForCreater(path: String): Boolean {
        val ext = path.substringAfterLast('.', "").lowercase()
        return ext in setOf("jpg", "jpeg", "gif")
    }
}

fun isSupportedImageFile(path: String): Boolean {
    val ext = path.substringAfterLast('.', "").lowercase()
    return ext in IMAGE_EXTENSIONS
}
