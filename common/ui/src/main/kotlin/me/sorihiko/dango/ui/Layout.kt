package me.sorihiko.dango.ui

data class Size(val width: Float, val height: Float)

data class LayoutBounds(
    val x: Float = 0f,
    val y: Float = 0f,
    val width: Float = 0f,
    val height: Float = 0f
) {
    val right: Float get() = x + width
    val bottom: Float get() = y + height

    fun contains(x1: Int, y1: Int): Boolean {
        return x1 >= x &&
                x1 < x + width &&
                y1 >= y &&
                y1 < y + height
    }

    fun expand(ex: Float, ey: Float): LayoutBounds {
        return LayoutBounds(
            x - ex,
            y - ey,
            width + ex * 2,
            height + ey * 2,
        )
    }

    fun intersect(other: LayoutBounds): LayoutBounds {
        val left = maxOf(x, other.x)
        val top = maxOf(y, other.y)
        val right = minOf(right, other.right)
        val bottom = minOf(bottom, other.bottom)

        return LayoutBounds(
            left,
            top,
            (right - left).coerceAtLeast(0f),
            (bottom - top).coerceAtLeast(0f)
        )
    }
}