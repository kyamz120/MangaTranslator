package com.example.mangatranslator

import kotlin.math.max
import kotlin.math.min

/**
 * Hình chữ nhật thuần Kotlin (không phụ thuộc Android).
 * Nhờ vậy phần gộp khung chữ và bố cục bản dịch chạy/kiểm thử được ngay trên JVM.
 */
class Box(var left: Float, var top: Float, var right: Float, var bottom: Float) {
    constructor(o: Box) : this(o.left, o.top, o.right, o.bottom)

    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
    val area: Float get() = max(0f, width) * max(0f, height)

    fun inset(dx: Float, dy: Float) {
        left += dx; top += dy; right -= dx; bottom -= dy
    }

    fun union(o: Box) {
        left = min(left, o.left); top = min(top, o.top)
        right = max(right, o.right); bottom = max(bottom, o.bottom)
    }

    fun intersects(o: Box): Boolean =
        left < o.right && o.left < right && top < o.bottom && o.top < bottom

    fun intersectArea(o: Box): Float {
        val w = min(right, o.right) - max(left, o.left)
        val h = min(bottom, o.bottom) - max(top, o.top)
        return if (w > 0f && h > 0f) w * h else 0f
    }

    override fun toString() = "[%.0f,%.0f,%.0f,%.0f]".format(left, top, right, bottom)
}

/** Một ô cắt (tile) của ảnh chụp màn hình, toạ độ nguyên. */
data class IntTile(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}
