package `in`.firm.consultancy.bayaan.cardfit.domain

import `in`.firm.consultancy.bayaan.cardfit.domain.model.FitMode
import `in`.firm.consultancy.bayaan.cardfit.domain.model.PaperSize
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * How much of a source image to decode. `BitmapFactory` can only shrink by powers of two, so stopping
 * at the first size under the limit can throw away almost half the allowed resolution: with a 2000 px
 * limit, a 4032 px scan became 1008 px, about 90 dpi on A4. Instead, decode at the smallest
 * power-of-two size that still covers the limit, then scale down to it ([fitWithin]).
 *
 * Pure Kotlin, so it is JVM-testable.
 */

/** Longest side (px) decoded for a card-sized side; ample for a card at 300 dpi. */
const val CARD_SOURCE_MAX_DIM: Int = 2000

/** Longest side (px) ever decoded: the long edge of Legal paper at 300 dpi. */
const val PAGE_SOURCE_MAX_DIM: Int = 4200

/** Most pixels held by one decode (about 64 MB as ARGB_8888); covers a full 12 MP scan. */
const val MAX_DECODE_PIXELS: Long = 16_000_000L

/**
 * The `inSampleSize` for a [width] x [height] source: the largest power of two whose result still
 * reaches [maxDim], then larger only if needed to stay within [maxPixels].
 */
fun sourceSampleSize(width: Int, height: Int, maxDim: Int, maxPixels: Long = MAX_DECODE_PIXELS): Int {
    require(width > 0 && height > 0) { "dimensions must be positive" }
    require(maxDim > 0 && maxPixels > 0) { "limits must be positive" }
    var sample = 1
    while (max(width, height) / (sample * 2) >= maxDim) sample *= 2
    while ((width / sample).toLong() * (height / sample) > maxPixels) sample *= 2
    return sample
}

/** [width] x [height] scaled down so its longest side is at most [maxDim]; never scaled up. */
fun fitWithin(width: Int, height: Int, maxDim: Int): Pair<Int, Int> {
    val longest = max(width, height)
    if (longest <= maxDim) return width to height
    val scale = maxDim.toDouble() / longest
    return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
}

/**
 * Longest side (px) worth decoding for a scan. Cards print small, and both sides are held at once, so
 * they keep the card limit. Anything that can fill the sheet needs its long edge at [dpi].
 */
fun sourceMaxDimPx(fitMode: FitMode, paper: PaperSize, dpi: Int): Int =
    if (fitMode == FitMode.ACTUAL_SIZE) {
        CARD_SOURCE_MAX_DIM
    } else {
        Units.mmToPixels(max(paper.widthMm, paper.heightMm), dpi)
            .coerceIn(CARD_SOURCE_MAX_DIM, PAGE_SOURCE_MAX_DIM)
    }
