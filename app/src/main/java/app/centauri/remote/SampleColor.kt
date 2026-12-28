package app.centauri.remote

/**
 * The colour around ([x], [y]) of a [width] × [height] photo as 0xRRGGBB: the median of each channel over a patch
 * a tenth of the short side wide, so glare on one winding or the shadow between two doesn't decide it.
 */
fun sampleColor(width: Int, height: Int, x: Int, y: Int, pixel: (Int, Int) -> Int): Int {
    val r = minOf(width, height) / 20
    val cx = x.coerceIn(0, width - 1)
    val cy = y.coerceIn(0, height - 1)
    val patch = (maxOf(0, cy - r)..minOf(height - 1, cy + r)).flatMap { py ->
        (maxOf(0, cx - r)..minOf(width - 1, cx + r)).map { px -> pixel(px, py) }
    }
    return listOf(16, 8, 0).fold(0) { rgb, shift -> rgb shl 8 or patch.map { it shr shift and 0xFF }.sorted()[patch.size / 2] }
}
