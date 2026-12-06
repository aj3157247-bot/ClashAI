package com.aiplayer.companion

import android.content.ContentValues
import android.graphics.Bitmap
import android.os.Build
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream

/**
 * Saves a screenshot when an offline bot cannot read the screen, so the problem can be studied later.
 * The pictures appear in the Gallery, in the album "ClashAI-debug" (no file manager tricks needed).
 * At most one file every 15 seconds and 12 files per run, so it never fills the phone.
 */
object DebugDump {
    private var last = 0L
    private var count = 0

    @Synchronized
    fun save(frame: Bitmap, tag: String) {
        val ctx = AiSettings.appContext ?: return
        val now = System.currentTimeMillis()
        if (now - last < 15000L || count >= 12) return
        last = now
        count++
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, tag + "_" + now + ".png")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ClashAI-debug")
                }
                val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    ctx.contentResolver.openOutputStream(uri)?.use { out ->
                        frame.compress(Bitmap.CompressFormat.PNG, 90, out)
                    }
                    return
                }
            }
            val dir = File(ctx.getExternalFilesDir(null), "debug")
            dir.mkdirs()
            FileOutputStream(File(dir, tag + "_" + now + ".png")).use { out ->
                frame.compress(Bitmap.CompressFormat.PNG, 90, out)
            }
        } catch (t: Throwable) {
            // Debug output must never break the bot.
        }
    }
}
