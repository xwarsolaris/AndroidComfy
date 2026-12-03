package com.androidcomfy.server

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.serialization.Serializable
import java.io.File
import java.io.FileOutputStream

enum class OutputFormat(val extension: String, val mimeType: String) {
    PNG("png", "image/png"),
    WEBP("webp", "image/webp");

    companion object {
        fun fromString(raw: String?): OutputFormat = when (raw?.trim()?.lowercase()) {
            null, "", "png" -> PNG
            "webp" -> WEBP
            else -> throw IllegalArgumentException("Unsupported output_format: '$raw'. Expected 'png' or 'webp'.")
        }
    }
}

data class SavedImage(
    val id: String,
    val fileName: String,
    val file: File,
    val mimeType: String,
    val mediaStoreUri: String? = null,
)

interface ImageStore {
    fun save(jobId: String, image: GeneratedImage, format: OutputFormat): SavedImage
    fun resolve(idOrFileName: String): SavedImage?
    fun decodeToRgb(encodedBytes: ByteArray): RgbImage
}

class AndroidImageStore(private val context: Context) : ImageStore {
    private val outputsDir: File = File(context.filesDir, "outputs").apply { mkdirs() }

    override fun save(jobId: String, image: GeneratedImage, format: OutputFormat): SavedImage {
        require(image.channels == 3) { "Expected 3-channel RGB image, got ${image.channels}" }
        outputsDir.mkdirs()

        val fileName = "$jobId.${format.extension}"
        val targetFile = File(outputsDir, fileName)
        val argb = rgbToArgbPixels(image.rgbBytes, image.width, image.height)
        val bitmap = Bitmap.createBitmap(argb, image.width, image.height, Bitmap.Config.ARGB_8888)
        try {
            FileOutputStream(targetFile).use { out ->
                val compressFormat = when (format) {
                    OutputFormat.PNG -> Bitmap.CompressFormat.PNG
                    OutputFormat.WEBP -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        Bitmap.CompressFormat.WEBP_LOSSLESS
                    } else {
                        @Suppress("DEPRECATION")
                        Bitmap.CompressFormat.WEBP
                    }
                }
                check(bitmap.compress(compressFormat, 100, out)) {
                    "Bitmap.compress failed for $fileName"
                }
            }
        } finally {
            bitmap.recycle()
        }

        val mediaUri = saveToMediaStore(targetFile, fileName, format.mimeType)
        return SavedImage(
            id = jobId,
            fileName = fileName,
            file = targetFile,
            mimeType = format.mimeType,
            mediaStoreUri = mediaUri,
        )
    }

    override fun resolve(idOrFileName: String): SavedImage? {
        if (idOrFileName.isBlank() ||
            idOrFileName.contains('/') ||
            idOrFileName.contains('\\') ||
            idOrFileName.contains("..")
        ) {
            return null
        }

        val direct = File(outputsDir, idOrFileName)
        if (direct.isFile) {
            val format = if (idOrFileName.endsWith(".webp", ignoreCase = true)) {
                OutputFormat.WEBP
            } else {
                OutputFormat.PNG
            }
            return SavedImage(
                id = idOrFileName.substringBeforeLast('.'),
                fileName = direct.name,
                file = direct,
                mimeType = format.mimeType,
            )
        }

        for (fmt in OutputFormat.entries) {
            val candidate = File(outputsDir, "$idOrFileName.${fmt.extension}")
            if (candidate.isFile) {
                return SavedImage(
                    id = idOrFileName,
                    fileName = candidate.name,
                    file = candidate,
                    mimeType = fmt.mimeType,
                )
            }
        }
        return null
    }

    override fun decodeToRgb(encodedBytes: ByteArray): RgbImage {
        require(encodedBytes.isNotEmpty()) { "Input image bytes must not be empty" }
        val decoded = BitmapFactory.decodeByteArray(encodedBytes, 0, encodedBytes.size)
            ?: throw IllegalArgumentException("Failed to decode image bytes")
        val argbBitmap = if (decoded.config == Bitmap.Config.ARGB_8888) {
            decoded
        } else {
            decoded.copy(Bitmap.Config.ARGB_8888, false).also { decoded.recycle() }
                ?: throw IllegalStateException("Failed to convert decoded image to ARGB_8888")
        }
        try {
            val w = argbBitmap.width
            val h = argbBitmap.height
            val pixels = IntArray(w * h)
            argbBitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            return RgbImage(w, h, argbPixelsToRgb(pixels))
        } finally {
            argbBitmap.recycle()
        }
    }

    private fun saveToMediaStore(file: File, fileName: String, mimeType: String): String? {
        return runCatching {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/AndroidComfy")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { dst ->
                file.inputStream().use { src -> src.copyTo(dst) }
            }
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            uri.toString()
        }.getOrNull()
    }
}
