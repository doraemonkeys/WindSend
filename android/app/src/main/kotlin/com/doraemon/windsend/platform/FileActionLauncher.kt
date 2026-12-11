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
        val candidates = buildOpenMimeCandidates(mimeType)
        for (candidate in candidates) {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, candidate)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { context.startActivity(intent); true }.getOrDefault(false)) {
                return true
            }
        }
        return false
    }

    internal fun buildOpenMimeCandidates(mimeType: String): List<String> {
        val effectiveMime = mimeType.trim().ifBlank { "*/*" }
        val candidates = ArrayList<String>(3)
        candidates.add(effectiveMime)
        // Allow .md (`text/markdown`) and .log (`text/x-log`) files to fall back to generic plain
        // text viewers when no specialized viewer is installed.
        if (effectiveMime.startsWith("text/", ignoreCase = true) &&
            !effectiveMime.equals("text/plain", ignoreCase = true)
        ) {
            candidates.add("text/plain")
        }
        if (effectiveMime != "*/*") {
            candidates.add("*/*")
        }
        return candidates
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
        val ext = extractExtension(fileName) ?: return DEFAULT_MIME_TYPE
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
            "txt" -> "text/plain"
            "md", "markdown" -> "text/markdown"
            "log" -> "text/x-log"
            "json" -> "application/json"
            "zip" -> "application/zip"
            "apk" -> "application/vnd.android.package-archive"
            else -> lookupPlatformMimeType(ext) ?: DEFAULT_MIME_TYPE
        }
    }

    /**
     * Resolves a MIME type safe to pass to `MediaStore` and `DocumentsContract.createDocument`.
     *
     * Android's `FileUtils.splitFileName` appends a second extension (e.g. `.md.txt`, `.log.txt`)
     * whenever the supplied MIME maps to a different canonical extension than the filename's own
     * suffix. For non-canonical extensions such as `.md` and `.log`, defer strictly to Android's
     * runtime `MimeTypeMap` (falling back to `application/octet-stream`) so filenames stay intact.
     */
    fun storageMimeTypeForFileName(fileName: String): String {
        val ext = extractExtension(fileName) ?: return DEFAULT_MIME_TYPE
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
            "txt" -> "text/plain"
            "json" -> "application/json"
            "zip" -> "application/zip"
            "apk" -> "application/vnd.android.package-archive"
            else -> lookupPlatformMimeType(ext) ?: DEFAULT_MIME_TYPE
        }
    }

    private fun lookupPlatformMimeType(ext: String): String? {
        return runCatching { MimeTypeMap.getSingleton()?.getMimeTypeFromExtension(ext) }.getOrNull()
    }

    private fun extractExtension(fileName: String): String? {
        val dotIdx = fileName.lastIndexOf('.')
        if (dotIdx <= 0 || dotIdx == fileName.lastIndex) return null
        return fileName.substring(dotIdx + 1).lowercase()
    }

    const val DEFAULT_MIME_TYPE: String = "application/octet-stream"
}
