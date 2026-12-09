package com.example.mangatranslator

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.*
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.MotionEvent
import android.view.View
import kotlin.math.max

/**
 * Vẽ ô trắng che chữ gốc và đặt bản dịch đúng vị trí. Chạm để tắt.
 * Vị trí/cỡ chữ do [OverlayLayout] quyết định: các ô không đè lên nhau.
 */
@SuppressLint("ViewConstructor")
class TranslationOverlayView(
    context: Context,
    private val items: List<Pair<TextBubble, String>>,
    private val onDismiss: () -> Unit
) : View(context) {

    private val density = resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x40000000; style = Paint.Style.STROKE; strokeWidth = density
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; typeface = Typeface.DEFAULT_BOLD
    }
    private val loc = IntArray(2)

    private var placed: List<PlacedText>? = null
    private var placedKey = ""

    /** Đo chữ thật bằng StaticLayout; báo thêm có phải bẻ giữa từ không. */
    private val measurer = TextMeasurer { text, width, fontPx ->
        val w = width.toInt().coerceAtLeast(1)
        val l = layout(text, w, fontPx)
        var widest = 0f
        for (word in text.split(' ', '\n')) {
            if (word.isNotEmpty()) widest = max(widest, Layout.getDesiredWidth(word, textPaint))
        }
        Measure(l.height.toFloat(), widest > w)
    }

    override fun onDraw(canvas: Canvas) {
        // Toạ độ OCR là toạ độ màn hình thật, bù phần lệch của cửa sổ overlay
        getLocationOnScreen(loc)
        val screenW = (width + loc[0]).toFloat()
        val screenH = (height + loc[1]).toFloat()

        val key = "$screenW x $screenH"
        if (placed == null || key != placedKey) {
            placed = OverlayLayout.place(items, LayoutSpec(density, screenW, screenH), measurer)
            placedKey = key
        }
        val list = placed ?: return

        canvas.save()
        canvas.translate(-loc[0].toFloat(), -loc[1].toFloat())
        val radius = 8 * density
        val boxes = list.filter { it.box.width >= 2f && it.box.height >= 2f }

        // Vẽ hết nền trước rồi mới vẽ chữ
        for (p in boxes) {
            val r = RectF(p.box.left, p.box.top, p.box.right, p.box.bottom)
            canvas.drawRoundRect(r, radius, radius, bgPaint)
            canvas.drawRoundRect(r, radius, radius, borderPaint)
        }
        for (p in boxes) drawText(canvas, p)
        canvas.restore()
    }

    private fun drawText(canvas: Canvas, p: PlacedText) {
        val inner = 3 * density
        val w = (p.box.width - 2 * inner).toInt().coerceAtLeast(1)
        val maxH = p.box.height - 2 * inner
        val l = layout(p.text, w, p.fontPx)
        canvas.save()
        canvas.clipRect(p.box.left, p.box.top, p.box.right, p.box.bottom)   // không tràn sang ô khác
        canvas.translate(p.box.left + inner, p.box.top + inner + ((maxH - l.height) / 2).coerceAtLeast(0f))
        l.draw(canvas)
        canvas.restore()
    }

    private fun layout(text: String, width: Int, size: Float): StaticLayout {
        textPaint.textSize = size
        return StaticLayout.Builder.obtain(text, 0, text.length, textPaint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.0f)
            .build()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP) onDismiss()
        return true
    }
}
