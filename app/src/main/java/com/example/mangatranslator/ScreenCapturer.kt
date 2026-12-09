package com.example.mangatranslator

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.Display
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Giữ một VirtualDisplay luôn mở, lấy ảnh màn hình khi cần. */
class ScreenCapturer(
    private val context: Context,
    projection: MediaProjection,
    onStopped: () -> Unit
) {
    private val thread = HandlerThread("screen-capture").apply { start() }
    private val handler = Handler(thread.looper)
    private val dpi = context.resources.displayMetrics.densityDpi
    private var width: Int
    private var height: Int
    private var reader: ImageReader
    private val display: VirtualDisplay

    init {
        val (w, h) = screenSize()
        width = w; height = h
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        // Android 14 bắt buộc đăng ký callback trước khi tạo VirtualDisplay
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() = onStopped()
        }, handler)
        display = projection.createVirtualDisplay(
            "manga-capture", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, handler
        )
    }

    private fun screenSize(): Pair<Int, Int> {
        val dm = context.getSystemService(DisplayManager::class.java)
        val m = DisplayMetrics()
        @Suppress("DEPRECATION")
        dm.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m)
        return m.widthPixels to m.heightPixels
    }

    /** Khi xoay màn hình, đổi kích thước vùng chụp cho khớp. */
    private fun ensureSize() {
        val (w, h) = screenSize()
        if (w == width && h == height) return
        val old = reader
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        display.resize(w, h, dpi)
        display.surface = reader.surface
        old.close()
        width = w; height = h
    }

    suspend fun capture(): Bitmap? = withContext(Dispatchers.IO) {
        ensureSize()
        var image: Image? = null
        for (i in 0 until 20) {
            image = reader.acquireLatestImage()
            if (image != null) break
            delay(50)
        }
        val img = image ?: return@withContext null
        try {
            val plane = img.planes[0]
            val pixelStride = plane.pixelStride
            val rowPadding = plane.rowStride - pixelStride * img.width
            val padded = Bitmap.createBitmap(
                img.width + rowPadding / pixelStride, img.height, Bitmap.Config.ARGB_8888
            )
            padded.copyPixelsFromBuffer(plane.buffer)
            if (rowPadding == 0) padded
            else Bitmap.createBitmap(padded, 0, 0, img.width, img.height).also { padded.recycle() }
        } finally {
            img.close()
        }
    }

    fun release() {
        display.release()
        reader.close()
        thread.quitSafely()
    }
}
