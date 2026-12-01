package `in`.firm.consultancy.bayaan.cardfit.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.zip.InflaterInputStream

class JpegPdfWriterTest {

    private val a4 = PdfPageSpec(Units.mmToPoints(210.0), Units.mmToPoints(297.0))

    /** A JPEG header followed by [payload] bytes: enough for the writer, which never decodes pixels. */
    private fun fakeJpeg(
        width: Int = 1654,
        height: Int = 2339,
        components: Int = 3,
        payload: Int = 5000,
        sofMarker: Int = 0xC0,
    ): ByteArray {
        val header = listOf(
            0xFF, 0xD8,
            0xFF, 0xE0, 0x00, 0x04, 0x00, 0x00, // APP0
            0xFF, 0xC4, 0x00, 0x04, 0x00, 0x00, // DHT: in the SOF marker range, but not a frame header
            0xFF, 0xFF, sofMarker, 0x00, 0x0B, 0x08, // a fill byte, then the frame header
            height shr 8, height and 0xFF, width shr 8, width and 0xFF, components,
            0x01, 0x11, 0x00,
            0xFF, 0xDA,
        ).map { it.toByte() }.toByteArray()
        return header + ByteArray(payload) { (it * 31 % 251).toByte() } + byteArrayOf(-1, 0xD9.toByte())
    }

    private fun write(vararg pages: Pair<PdfPageSpec, ByteArray>): ByteArray =
        JpegPdfWriter().run {
            pages.forEach { (spec, jpeg) -> addPage(spec, jpeg) }
            finish()
        }

    private fun ByteArray.latin1() = String(this, Charsets.ISO_8859_1)

    /** Every Flate-compressed stream in the file, decompressed. */
    private fun inflatedStreams(pdf: ByteArray): List<String> =
        Regex("/Filter/FlateDecode/Length (\\d+)>>\nstream\n").findAll(pdf.latin1()).map { m ->
            val start = m.range.last + 1
            val packed = pdf.copyOfRange(start, start + m.groupValues[1].toInt())
            InflaterInputStream(packed.inputStream()).readBytes().latin1()
        }.toList()

    /** Check the xref table: each entry is 20 bytes and points at its own object. */
    private fun assertXrefIsValid(pdf: ByteArray) {
        val text = pdf.latin1()
        val xref = text.substringAfterLast("startxref\n").substringBefore("\n").toInt()
        val count = Regex("^xref\n0 (\\d+)\n").find(text.substring(xref))!!.groupValues[1].toInt()
        val first = text.indexOf("0000000000 65535 f \n", xref)
        for (id in 1 until count) {
            val entry = text.substring(first + id * 20, first + (id + 1) * 20)
            assertTrue("entry $id: $entry", Regex("\\d{10} 00000 n \n").matches(entry))
            assertTrue("object $id", text.startsWith("$id 0 obj\n", entry.take(10).toInt()))
        }
        assertTrue(text.startsWith("trailer", first + count * 20))
        assertTrue(text.contains("/Size $count/Root 1 0 R"))
    }

    // --- JPEG header ---

    @Test
    fun readsSizeAndComponents_skippingOtherSegments() {
        assertEquals(JpegInfo(1654, 2339, 3), readJpegInfo(fakeJpeg()))
        assertEquals(JpegInfo(640, 480, 1), readJpegInfo(fakeJpeg(640, 480, components = 1)))
        assertEquals(JpegInfo(1654, 2339, 3), readJpegInfo(fakeJpeg(sofMarker = 0xC2))) // progressive
    }

    @Test
    fun rejectsAnythingThatIsNotAReadableJpeg() {
        assertNull(readJpegInfo(ByteArray(0)))
        assertNull(readJpegInfo("%PDF-1.4 not a jpeg".toByteArray()))
        val whole = fakeJpeg()
        for (length in 0..24) assertNull("truncated at $length", readJpegInfo(whole.copyOf(length)))
        assertThrows(IllegalArgumentException::class.java) { write(a4 to ByteArray(10)) }
        assertThrows(IllegalArgumentException::class.java) { write(a4 to fakeJpeg(components = 4)) }
    }

    // --- File structure ---

    @Test
    fun storesTheJpegUnchanged() {
        val jpeg = fakeJpeg(payload = 60_000)
        val pdf = write(a4 to jpeg)
        assertTrue(pdf.latin1().contains(jpeg.latin1()))
        assertTrue(pdf.latin1().contains("/Filter/DCTDecode/Length ${jpeg.size}>>"))
        assertXrefIsValid(pdf)
    }

    @Test
    fun writesPagesInOrderAtTheirOwnSizes() {
        val small = PdfPageSpec(100.0, 50.5)
        val pdf = write(a4 to fakeJpeg(), small to fakeJpeg(640, 480, components = 1), a4 to fakeJpeg())
        val text = pdf.latin1()
        assertXrefIsValid(pdf)
        assertTrue(text.contains("/Count 3/"))
        assertEquals(
            listOf("595.28 841.89", "100.00 50.50", "595.28 841.89"),
            Regex("/MediaBox\\[0 0 ([^]]+)]").findAll(text).map { it.groupValues[1] }.toList(),
        )
        assertTrue(text.contains("/Width 640/Height 480/ColorSpace/DeviceGray"))
        val kids = Regex("/Kids\\[([^]]+)]").find(text)!!.groupValues[1].split(" 0 R").filter { it.isNotBlank() }
        assertEquals(kids.map { it.trim().toInt() }, kids.map { it.trim().toInt() }.sorted())
    }

    @Test
    fun imageFillsThePage() {
        assertTrue(inflatedStreams(write(a4 to fakeJpeg())).single().contains("595.28 0 0 -841.89 0 841.89 cm\n/Im0 Do"))
    }

    @Test
    fun needsAtLeastOnePage_andCannotBeReused() {
        assertThrows(IllegalStateException::class.java) { JpegPdfWriter().finish() }
        val writer = JpegPdfWriter().apply { addPage(a4, fakeJpeg()) }
        writer.finish()
        assertThrows(IllegalStateException::class.java) { writer.finish() }
        assertThrows(IllegalStateException::class.java) { writer.addPage(a4, fakeJpeg()) }
    }

    @Test
    fun usesAsciiDigitsInEveryLocale() {
        val original = Locale.getDefault()
        val expected = write(a4 to fakeJpeg())
        try {
            for (tag in listOf("bn-IN-u-nu-beng", "hi-IN-u-nu-deva", "ar-EG-u-nu-arab", "de-DE")) {
                Locale.setDefault(Locale.forLanguageTag(tag))
                assertTrue(tag, expected.contentEquals(write(a4 to fakeJpeg())))
            }
        } finally {
            Locale.setDefault(original)
        }
    }

    // --- Size bound ---

    private fun textSpec(words: Int) = a4.copy(
        text = List(words) { PdfTextRun("Wörd$it", PtRect(10.0 + it, 20.0, 60.0 + it, 32.0)) },
    )

    @Test
    fun overheadBoundHolds_andIsTight() {
        val specs = listOf(
            listOf(a4),
            List(3) { a4 },
            List(40) { a4 },
            listOf(PdfPageSpec(99.21, 127.56)),
            listOf(textSpec(5)),
            listOf(textSpec(300)),
            listOf(a4, textSpec(80)),
        )
        for (pages in specs) {
            for (payload in listOf(10, 5_000, 2_000_000 / pages.size)) {
                val jpeg = fakeJpeg(payload = payload)
                val actual = write(*pages.map { it to jpeg }.toTypedArray()).size - jpeg.size * pages.size
                val bound = JpegPdfWriter.maxOverheadBytes(pages)
                assertTrue("overhead $actual > bound $bound", actual <= bound)
                assertTrue("bound $bound too loose for $actual", bound - actual <= 100 * pages.size + 100)
            }
        }
    }

    @Test
    fun unknownPageBoundCoversRealPageSizes() {
        for (count in listOf(1, 2, 12)) {
            val bound = JpegPdfWriter.maxOverheadBytes(List(count) { JpegPdfWriter.UNKNOWN_PAGE })
            for (spec in listOf(a4, PdfPageSpec(99.21, 127.56), PdfPageSpec(612.0, 1008.0), PdfPageSpec(841.89, 1193.47))) {
                val jpeg = fakeJpeg(payload = 90_000)
                val actual = write(*Array(count) { spec to jpeg }).size - jpeg.size * count
                assertTrue("$count pages of $spec: $actual > $bound", actual <= bound)
            }
        }
    }

    @Test
    fun finishedFileNeverExceedsTheCap_whenTheSearchSucceeds() {
        // The size search and the writer together: this is the check the lossless PDFs failed.
        val compress = { dpi: Int, quality: Int -> dpi * quality * 6 + fakeJpeg(payload = 0).size }
        for (words in listOf(0, 150)) {
            val page = textSpec(words)
            for (capKb in 30..400 step 7) {
                val cap = capKb * 1024
                val target = targetJpegSize(
                    maxBytes = cap,
                    startDpi = 200,
                    overheadBytes = JpegPdfWriter.maxOverheadBytes(listOf(page)),
                    compress = compress,
                )
                if (target.belowFloor) continue
                val jpeg = fakeJpeg(payload = target.dpi * target.quality * 6)
                assertEquals(target.sizeBytes, jpeg.size)
                val size = write(page to jpeg).size
                assertTrue("cap $cap, file $size", size <= cap)
            }
        }
    }

    // --- Invisible text ---

    @Test
    fun noTextMeansNoFont() {
        val text = write(a4 to fakeJpeg()).latin1()
        assertFalse(text.contains("/Font"))
        assertFalse(text.contains("Courier"))
    }

    @Test
    fun textIsInvisible_placedOverItsWord_andMapsBackToUnicode() {
        // 5 characters of 10 pt Courier are 30 pt wide, so a 60 pt word needs 200% stretching.
        val run = PdfTextRun("(Ł\\é", PtRect(72.0, 100.0, 96.0, 110.0))
        val wide = PdfTextRun("ABCDE", PtRect(10.0, 20.0, 70.0, 30.0))
        val pdf = write(a4.copy(text = listOf(wide, run)) to fakeJpeg())
        assertXrefIsValid(pdf)

        val streams = inflatedStreams(pdf)
        val content = streams.first { it.contains("/Im0 Do") }
        assertTrue(content.contains("BT /F1 10.00 Tf 3 Tr 200.00 Tz 1 0 0 -1 10.00 30.00 Tm <4142434445> Tj ET"))
        // Non-ASCII takes spare codes from A1; hex strings mean "(" and "\" need no escaping.
        assertTrue(content.contains("100.00 Tz 1 0 0 -1 72.00 110.00 Tm <28A15CA2> Tj ET"))

        val cmap = streams.first { it.contains("beginbfchar") }
        for (mapping in listOf("<28> <0028>", "<A1> <0141>", "<5C> <005C>", "<A2> <00E9>", "<41> <0041>")) {
            assertNotNull(mapping, cmap.lines().find { it == mapping })
        }
    }

    @Test
    fun charactersOutsideTheBasicPlaneMapToSurrogatePairs() {
        val pdf = write(a4.copy(text = listOf(PdfTextRun("𝐀", PtRect(0.0, 0.0, 10.0, 10.0)))) to fakeJpeg())
        assertTrue(inflatedStreams(pdf).any { it.contains("<A1> <D835DC00>") })
    }

    @Test
    fun runningOutOfCodesFallsBackToQuestionMarks() {
        val many = String(CharArray(150) { (0x0400 + it).toChar() })
        val pdf = write(a4.copy(text = listOf(PdfTextRun(many, PtRect(0.0, 0.0, 500.0, 10.0)))) to fakeJpeg())
        assertXrefIsValid(pdf)
        val streams = inflatedStreams(pdf)
        val shown = Regex("<([0-9A-F]+)> Tj").find(streams.first { it.contains("Tj") })!!.groupValues[1].chunked(2)
        assertEquals(150, shown.size)
        assertEquals(95, shown.filter { it != "3F" }.distinct().size)
        assertEquals(55, shown.count { it == "3F" })
    }

    @Test
    fun skipsEmptyAndZeroSizedText() {
        val runs = listOf(
            PdfTextRun("", PtRect(0.0, 0.0, 10.0, 10.0)),
            PdfTextRun("\n\t", PtRect(0.0, 0.0, 10.0, 10.0)),
            PdfTextRun("flat", PtRect(0.0, 5.0, 10.0, 5.0)),
            PdfTextRun("thin", PtRect(5.0, 0.0, 5.0, 10.0)),
        )
        val pdf = write(a4.copy(text = runs) to fakeJpeg())
        assertFalse(pdf.latin1().contains("/Font"))
        assertXrefIsValid(pdf)
    }
}
