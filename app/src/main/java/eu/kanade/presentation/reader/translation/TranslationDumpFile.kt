package eu.kanade.presentation.reader.translation

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/**
 * Writes a debug dump somewhere that can be found and sent back: the public Downloads folder, or
 * the app's own Downloads folder when the public one refuses. Returns where it landed.
 */
fun writeTranslationDump(context: Context, json: String, name: String): String {
    val bytes = json.toByteArray()

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "application/json")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("مفيش مجلد تنزيلات")
            resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("مش قادر أكتب الملف")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return "Download/$name"
        }
    }

    val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
    val file = File(dir, name)
    file.writeBytes(bytes)
    return file.absolutePath
}
