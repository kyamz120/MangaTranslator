package com.example.mangatranslator

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Gom ảnh chụp, ảnh sau tiền xử lý của từng lượt OCR, ảnh cắt gửi Gemini và báo cáo văn bản của MỘT lần dịch
 * vào MỘT file zip (`<thời gian>-debug.zip`), để chỉ cần gửi một file và không bị sót/hỏng khi copy nhiều file.
 * Android 10+: lưu vào Download/MangaDebug (mở bằng app Tệp / Files).
 * Android 8-9: lưu vào Android/data/<package>/files/debug.
 * Bật/tắt bằng [Prefs.DEBUG_ZIP] (mặc định bật), có tác dụng từ lần dịch kế tiếp.
 * Sau khi ghi, [flush] đọc lại kích thước file để xác nhận, và trả về một dòng thông báo (kể cả khi lỗi).
 */
class DebugDump(private val context: Context) {
    private var stamp = ""
    private val log = StringBuilder()
    private val entries = LinkedHashMap<String, ByteArray>()
    private val prefs = context.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE)
    /** Chốt ở [begin] để bật/tắt giữa chừng không tạo ra file zip thiếu nội dung. */
    private var enabled = false

    /** Bắt đầu một trang mới. */
    fun begin() {
        enabled = prefs.getBoolean(Prefs.DEBUG_ZIP, true)
        stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        log.setLength(0)
        entries.clear()
    }

    fun line(s: String) {
        if (enabled) log.append(s).append('\n')
        Log.d("MangaDebug", s)
    }

    /** Nén ngay thành byte (bitmap có thể bị recycle sau đó). [jpeg] = true cho ảnh lớn không cần lossless. */
    fun saveBitmap(name: String, bmp: Bitmap, jpeg: Boolean = false) {
        if (!enabled) return
        try {
            val out = ByteArrayOutputStream()
            if (jpeg) bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
            else bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            entries["$name.${if (jpeg) "jpg" else "png"}"] = out.toByteArray()
        } catch (e: Exception) {
            line("Không nén được ảnh $name: ${e.message}")
        }
    }

    /** Vẽ các khung có nhãn lên bản sao của [bmp] rồi lưu, để nhìn thấy app đang "thấy" chữ ở đâu. */
    fun saveAnnotated(name: String, bmp: Bitmap, items: List<Pair<String, Box>>) {
        if (!enabled) return
        try {
            val soft = bmp.copy(Bitmap.Config.ARGB_8888, true)
            val c = Canvas(soft)
            val stroke = Paint().apply { color = Color.RED; style = Paint.Style.STROKE; strokeWidth = 4f }
            val bg = Paint().apply { color = Color.RED; style = Paint.Style.FILL }
            val fg = Paint().apply { color = Color.WHITE; textSize = 34f; isAntiAlias = true }
            for ((label, b) in items) {
                c.drawRect(b.left, b.top, b.right, b.bottom, stroke)
                val w = fg.measureText(label) + 10f
                c.drawRect(b.left, b.top - 40f, b.left + w, b.top, bg)
                c.drawText(label, b.left + 5f, b.top - 8f, fg)
            }
            saveBitmap(name, soft, jpeg = true)
            soft.recycle()
        } catch (e: Exception) {
            line("Không vẽ được $name: ${e.message}")
        }
    }

    /**
     * Ghi file zip (một lần mỗi trang) rồi xoá bộ nhớ đệm. Trả về thông báo cho người dùng,
     * hoặc null nếu chưa có gì để ghi. Gọi ở luồng nền.
     */
    fun flush(): String? {
        if (log.isEmpty() && entries.isEmpty()) return null
        val name = "$stamp-debug.zip"
        val zipBytes = try {
            val bos = ByteArrayOutputStream()
            ZipOutputStream(bos).use { z ->
                z.putNextEntry(ZipEntry("report.txt")); z.write(log.toString().toByteArray(Charsets.UTF_8)); z.closeEntry()
                for ((n, bytes) in entries) { z.putNextEntry(ZipEntry(n)); z.write(bytes); z.closeEntry() }
            }
            bos.toByteArray()
        } catch (e: Exception) {
            return "Debug: lỗi tạo zip (${e.message})"
        } finally {
            log.setLength(0); entries.clear()
        }
        return try {
            val size = writeFile(name, "application/zip", zipBytes)
            if (size == zipBytes.size.toLong()) "Debug đã lưu: Download/MangaDebug/$name (${size / 1024} KB)"
            else "Debug: GHI KHÔNG ĐỦ ($size/${zipBytes.size} byte) – $name"
        } catch (e: Exception) {
            Log.w("MangaDebug", "Không ghi được $name: ${e.message}")
            "Debug: lỗi ghi file (${e.message})"
        }
    }

    /** Ghi [bytes] và trả về kích thước file đọc lại được (để phát hiện file 0 byte). */
    private fun writeFile(fileName: String, mime: String, bytes: ByteArray): Long {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/MangaDebug")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw java.io.IOException("không tạo được file")
            val out = resolver.openOutputStream(uri) ?: throw java.io.IOException("không mở được file để ghi")
            out.use { it.write(bytes); it.flush() }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            return resolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
        }
        val dir = File(context.getExternalFilesDir(null), "debug").apply { mkdirs() }
        val f = File(dir, fileName)
        f.writeBytes(bytes)
        return f.length()
    }
}
