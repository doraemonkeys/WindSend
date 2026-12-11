package com.doraemon.windsend.platform

import android.app.DownloadManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.net.toUri

/**
 * Launches native Android viewer and share intents for received text, images, files, and folders.
 *
 * Returns `false` instead of throwing when no installed handler can open a MIME type so the UI can
 * present a clean non-crashing hint.
 */
object FileActionLauncher {
    fun openUrl(context: Context, url: String): Boolean {
        if (url.isBlank()) return false
        val intent = Intent(Intent.ACTION_VIEW, url.toUri()).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun openFile(context: Context, uri: Uri, mimeType: String): Boolean {
        val effectiveMime = mimeType.ifBlank { "*/*" }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, effectiveMime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrElse {
            // Retry with wildcard MIME if a specific viewer rejected the concrete subtype.
            if (effectiveMime == "*/*") return@getOrElse false
            val fallback = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "*/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching {
                context.startActivity(fallback)
                true
            }.getOrDefault(false)
        }
    }

    fun openSavedDirectory(
        context: Context,
        customTreeUriString: String?,
        isImagesBucket: Boolean,
    ): Boolean {
        if (!customTreeUriString.isNullOrBlank()) {
            val treeUri = customTreeUriString.toUri()
            val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            val targetUri = if (docId != null) {
                DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            } else {
                treeUri
            }
            val safIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(targetUri, DocumentsContract.Document.MIME_TYPE_DIR)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { context.startActivity(safIntent); true }.getOrDefault(false)) {
                return true
            }
        }

        if (isImagesBucket) {
            val galleryIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/*")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { context.startActivity(galleryIntent); true }.getOrDefault(false)) {
                return true
            }
        }

        val downloadsIntent = Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(downloadsIntent)
            true
        }.getOrDefault(false)
    }

    fun shareFiles(
        context: Context,
        uris: List<Uri>,
        mimeType: String,
        chooserTitle: String,
    ): Boolean {
        if (uris.isEmpty()) return false
        val effectiveMime = mimeType.ifBlank { "*/*" }
        val baseIntent = if (uris.size == 1) {
            val uri = uris.first()
            Intent(Intent.ACTION_SEND).apply {
                type = effectiveMime
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("WindSend", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            val arrayList = ArrayList(uris)
            val clip = ClipData.newRawUri("WindSend", arrayList.first()).apply {
                for (index in 1 until arrayList.size) {
                    addItem(ClipData.Item(arrayList[index]))
                }
            }
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = effectiveMime
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayList)
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        val chooser = Intent.createChooser(baseIntent, chooserTitle).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(chooser)
            true
        }.getOrDefault(false)
    }

    fun shareText(
        context: Context,
        text: String,
        chooserTitle: String,
    ): Boolean {
        if (text.isEmpty()) return false
        val baseIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        val chooser = Intent.createChooser(baseIntent, chooserTitle).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(chooser)
            true
        }.getOrDefault(false)
    }

    fun mimeTypeForFileName(fileName: String): String {
        val dotIdx = fileName.lastIndexOf('.')
        if (dotIdx <= 0 || dotIdx == fileName.lastIndex) return DEFAULT_MIME_TYPE
        val ext = fileName.substring(dotIdx + 1).lowercase()
        return when (ext) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            "svg" -> "image/svg+xml"
            "ico" -> "image/x-icon"
            "tif", "tiff" -> "image/tiff"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "avif" -> "image/avif"
            "pdf" -> "application/pdf"
            "txt", "log", "md" -> "text/plain"
            "json" -> "application/json"
            "zip" -> "application/zip"
            "apk" -> "application/vnd.android.package-archive"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: DEFAULT_MIME_TYPE
        }
    }

    private const val DEFAULT_MIME_TYPE: String = "application/octet-stream"
}
