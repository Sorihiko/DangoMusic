package me.sorihiko.dango.utils

data class Color(
    var r: Float,
    var g: Float,
    var b: Float,
    var a: Float = 1f
) {
    companion object {
        fun fromRGB(rgb: Int): Color {
            val r = (rgb shr 16 and 255) / 255f
            val g = (rgb shr 8 and 255) / 255f
            val b = (rgb and 255) / 255f
            return Color(r, g, b)
        }

        fun fromHex(hex: String): Color {
            val clean = hex.trim().removePrefix("#").removePrefix("0x")

            return when (clean.length) {
                6 -> {
                    // RRGGBB
                    val r = clean.substring(0, 2).toInt(16)
                    val g = clean.substring(2, 4).toInt(16)
                    val b = clean.substring(4, 6).toInt(16)
                    Color(r / 255f, g / 255f, b / 255f, 1f)
                }

                8 -> {
                    // AARRGGBB
                    val a = clean.substring(0, 2).toInt(16)
                    val r = clean.substring(2, 4).toInt(16)
                    val g = clean.substring(4, 6).toInt(16)
                    val b = clean.substring(6, 8).toInt(16)
                    Color(r / 255f, g / 255f, b / 255f, a / 255f)
                }

                else -> {
                    throw IllegalArgumentException("Invalid hex color: $hex")
                }
            }
        }

        val WHITE = Color(1f, 1f, 1f, 1f)
        val BLACK = Color(0f, 0f, 0f, 1f)
        val TRANSPARENT = Color(0f, 0f, 0f, 0f)
    }
}