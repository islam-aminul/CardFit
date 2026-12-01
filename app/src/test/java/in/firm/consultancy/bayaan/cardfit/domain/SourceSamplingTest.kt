package `in`.firm.consultancy.bayaan.cardfit.domain

import `in`.firm.consultancy.bayaan.cardfit.domain.model.FitMode
import `in`.firm.consultancy.bayaan.cardfit.domain.model.PaperSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min

class SourceSamplingTest {

    /** The size a source ends up at: power-of-two decode, then scale to the limit. */
    private fun decodedSize(w: Int, h: Int, maxDim: Int, maxPixels: Long = MAX_DECODE_PIXELS): Pair<Int, Int> {
        val sample = sourceSampleSize(w, h, maxDim, maxPixels)
        return fitWithin(w / sample, h / sample, maxDim)
    }

    @Test
    fun twelveMegapixelScan_keepsFullA4Resolution() {
        // Regression: this scan used to drop to 1008 px, about 90 dpi on A4.
        val maxDim = sourceMaxDimPx(FitMode.FIT_PAGE, PaperSize.A4, 300)
        assertEquals(3508, maxDim)
        assertEquals(1, sourceSampleSize(3024, 4032, maxDim))
        assertEquals(2631 to 3508, decodedSize(3024, 4032, maxDim))
    }

    @Test
    fun cardLimitIsReachedInsteadOfHalved() {
        assertEquals(1500 to 2000, decodedSize(3024, 4032, CARD_SOURCE_MAX_DIM))
        assertEquals(2000, decodedSize(2400, 1514, CARD_SOURCE_MAX_DIM).first)
    }

    @Test
    fun neverScalesUp() {
        assertEquals(800 to 600, decodedSize(800, 600, 3508))
        assertEquals(3508 to 2000, fitWithin(3508, 2000, 3508))
        assertEquals(4200 to 1, fitWithin(42_000, 3, 4200))
    }

    @Test
    fun staysWithinThePixelBudget_withoutFallingBelow150Dpi() {
        // Usual camera shapes, from small scans up to 200 MP, on every paper size.
        for (paper in PaperSize.entries) {
            val maxDim = sourceMaxDimPx(FitMode.FIT_PAGE, paper, 300)
            val longestMm = max(paper.widthMm, paper.heightMm)
            for ((rw, rh) in listOf(3 to 4, 9 to 16, 2 to 3, 1 to 1)) {
                for (long in 1000..16_400 step 37) {
                    val w = long * rw / rh
                    val sample = sourceSampleSize(w, long, maxDim)
                    assertTrue((w / sample).toLong() * (long / sample) <= MAX_DECODE_PIXELS)
                    val got = decodedSize(w, long, maxDim).second
                    assertTrue(got <= maxDim)
                    // Only the source itself, or paper longer than A4, may limit it below 150 dpi.
                    val needed = min(long, min(1998, Units.mmToPixels(longestMm, 150)))
                    assertTrue("$w x $long on $paper gave $got, needed $needed", got >= needed)
                }
            }
        }
    }

    @Test
    fun smallerMemoryBudgetDecodesLess() {
        val (w, h) = decodedSize(3024, 4032, 3508, maxPixels = 4_000_000L)
        assertEquals(1512 to 2016, w to h)
    }

    @Test
    fun hugeLimitStillRespectsTheBudget() {
        // 108 MP with no useful limit: decoding it whole would need over 400 MB.
        val sample = sourceSampleSize(12_000, 9_000, Int.MAX_VALUE / 2)
        assertEquals(4, sample)
    }

    @Test
    fun limitFollowsWhatIsPrinted() {
        assertEquals(CARD_SOURCE_MAX_DIM, sourceMaxDimPx(FitMode.ACTUAL_SIZE, PaperSize.LEGAL, 300))
        assertEquals(2339, sourceMaxDimPx(FitMode.FIT_PAGE, PaperSize.A4, 200))
        assertEquals(2339, sourceMaxDimPx(FitMode.FIT_WIDTH, PaperSize.A4, 200))
        assertEquals(4200, sourceMaxDimPx(FitMode.FIT_PAGE, PaperSize.LEGAL, 300))
        assertEquals(CARD_SOURCE_MAX_DIM, sourceMaxDimPx(FitMode.FIT_PAGE, PaperSize.A4, 110)) // preview
        assertEquals(PAGE_SOURCE_MAX_DIM, sourceMaxDimPx(FitMode.FIT_PAGE, PaperSize.A4, 1200))
    }

    @Test
    fun rejectsInvalidInput() {
        assertThrows(IllegalArgumentException::class.java) { sourceSampleSize(0, 10, 100) }
        assertThrows(IllegalArgumentException::class.java) { sourceSampleSize(10, 10, 0) }
    }
}
