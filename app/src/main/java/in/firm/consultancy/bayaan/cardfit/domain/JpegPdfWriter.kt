package `in`.firm.consultancy.bayaan.cardfit.domain

import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.zip.DeflaterOutputStream

/** Text placed invisibly over a page; [rect] is in points with a top-left origin. */
data class PdfTextRun(val text: String, val rect: PtRect)

/** A page's size in points and its optional invisible text (the image always fills the page). */
data class PdfPageSpec(
    val widthPt: Double,
    val heightPt: Double,
    val text: List<PdfTextRun> = emptyList(),
)

/** The header facts a PDF needs to embed a JPEG. */
data class JpegInfo(val widthPx: Int, val heightPx: Int, val components: Int)

/** Read the frame header (SOFn) of a JPEG; null when [bytes] isn't a readable JPEG. */
fun readJpegInfo(bytes: ByteArray): JpegInfo? {
    fun u8(i: Int) = bytes[i].toInt() and 0xFF
    fun u16(i: Int) = (u8(i) shl 8) or u8(i + 1)
    if (bytes.size < 4 || u16(0) != 0xFFD8) return null
    var i = 2
    while (i + 4 <= bytes.size) {
        if (u8(i) != 0xFF) return null
        val marker = u8(i + 1)
        if (marker == 0xFF) { // fill byte before a marker
            i++
            continue
        }
        // SOF0..SOF15, minus DHT (C4), JPG (C8) and DAC (CC), which share the range.
        if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
            if (i + 10 > bytes.size) return null
            return JpegInfo(widthPx = u16(i + 7), heightPx = u16(i + 5), components = u8(i + 9))
        }
        if (marker == 0xDA || marker == 0xD9) return null // image data / end before any frame header
        i += 2 + u16(i + 2)
    }
    return null
}

/**
 * Minimal PDF writer for pages that are each one full-page JPEG plus optional invisible text.
 *
 * The framework `PdfDocument` can't be used for size-capped output: it re-encodes every bitmap
 * losslessly, discarding the JPEG quality chosen to meet the cap. This writer stores the JPEG bytes
 * as they are (DCTDecode), so the file is the JPEGs plus a small overhead bounded by
 * [maxOverheadBytes]. Pure Kotlin with no PDF library.
 *
 * Pages are appended as they're added, so only one page's JPEG has to be held at a time. No document
 * metadata is written. Numbers use [Locale.ROOT]: a Bengali or Arabic locale would otherwise emit
 * non-ASCII digits and corrupt the file.
 */
class JpegPdfWriter {

    private val out = ByteArrayOutputStream()
    private val offsets = ArrayList<Int>() // offsets[n - 1] = byte offset of object n
    private val pageIds = ArrayList<Int>()
    private val charCodes = LinkedHashMap<Int, Int>() // code point -> one-byte font code
    private var fontId = 0
    private var finished = false

    init {
        ascii("%PDF-1.4\n")
        out.write(byteArrayOf('%'.code.toByte(), -30, -29, -49, -45, '\n'.code.toByte())) // marks the file as binary
        repeat(FIRST_FREE_ID - 1) { offsets.add(0) } // catalog and page tree, written by finish()
    }

    /** Append a page showing [jpeg] edge to edge. */
    fun addPage(spec: PdfPageSpec, jpeg: ByteArray) {
        val info = requireNotNull(readJpegInfo(jpeg)) { "Not a readable JPEG" }
        require(info.components == 1 || info.components == 3) {
            "Unsupported JPEG with ${info.components} colour components"
        }
        appendPage(spec, info, jpeg)
    }

    /** Write the closing structure and return the whole file. The writer can't be used afterwards. */
    fun finish(): ByteArray {
        check(!finished) { "Already finished" }
        check(pageIds.isNotEmpty()) { "A PDF needs at least one page" }
        finished = true

        if (fontId != 0) writeFont()
        beginObject(CATALOG_ID)
        ascii("<</Type/Catalog/Pages $PAGES_ID 0 R>>\nendobj\n")
        beginObject(PAGES_ID)
        ascii("<</Type/Pages/Count ${pageIds.size}/Kids[${pageIds.joinToString(" ") { "$it 0 R" }}]>>\nendobj\n")

        val xrefOffset = out.size()
        ascii("xref\n0 ${offsets.size + 1}\n0000000000 65535 f \n")
        // Each entry must be exactly 20 bytes, including its two-byte line ending.
        offsets.forEach { ascii(String.format(Locale.ROOT, "%010d 00000 n \n", it)) }
        ascii("trailer\n<</Size ${offsets.size + 1}/Root $CATALOG_ID 0 R>>\nstartxref\n$xrefOffset\n%%EOF\n")
        return out.toByteArray()
    }

    private fun appendPage(spec: PdfPageSpec, info: JpegInfo, jpeg: ByteArray) {
        check(!finished) { "Already finished" }
        require(spec.widthPt > 0 && spec.heightPt > 0) { "page size must be positive" }

        val imageId = newId()
        beginObject(imageId)
        val colorSpace = if (info.components == 1) "DeviceGray" else "DeviceRGB"
        ascii(
            "<</Type/XObject/Subtype/Image/Width ${info.widthPx}/Height ${info.heightPx}" +
                "/ColorSpace/$colorSpace/BitsPerComponent 8/Filter/DCTDecode/Length ${jpeg.size}>>\nstream\n",
        )
        out.write(jpeg, 0, jpeg.size)
        ascii("\nendstream\nendobj\n")

        val content = contentStream(spec)
        val hasText = content.contains("BT ")
        if (hasText && fontId == 0) fontId = newId()
        val contentId = newId()
        writeDeflated(contentId, content)

        val pageId = newId()
        beginObject(pageId)
        val font = if (hasText) "/Font<</F1 $fontId 0 R>>" else ""
        ascii(
            "<</Type/Page/Parent $PAGES_ID 0 R/MediaBox[0 0 ${num(spec.widthPt)} ${num(spec.heightPt)}]" +
                "/Resources<</XObject<</Im0 $imageId 0 R>>$font>>/Contents $contentId 0 R>>\nendobj\n",
        )
        pageIds.add(pageId)
    }

    /**
     * Draw the image, then any text. The page is flipped to a top-left origin first, as `PdfDocument`
     * does, so text rectangles need no conversion and `tools/verify_print_pdf.py` reads both alike.
     */
    private fun contentStream(spec: PdfPageSpec): String = buildString {
        val w = num(spec.widthPt)
        val h = num(spec.heightPt)
        append("1 0 0 -1 0 $h cm\nq\n$w 0 0 -$h 0 $h cm\n/Im0 Do\nQ\n")
        for (run in spec.text) appendTextRun(run)
    }

    private fun StringBuilder.appendTextRun(run: PdfTextRun) {
        val codes = encode(run.text)
        val size = run.rect.height
        if (codes.isEmpty() || size <= 0.0 || run.rect.width <= 0.0) return
        // Stretch the run to the recognized word's width.
        val natural = codes.size * COURIER_ADVANCE * size
        val scale = (run.rect.width / natural * 100.0).coerceIn(5.0, 2000.0)
        val hex = codes.joinToString("") { hex(it, 2) }
        // Render mode 3 = invisible but still selectable and searchable.
        append("BT /F1 ${num(size)} Tf 3 Tr ${num(scale)} Tz ")
        append("1 0 0 -1 ${num(run.rect.left)} ${num(run.rect.bottom)} Tm <$hex> Tj ET\n")
    }

    /**
     * Map text to one-byte codes. Printable ASCII keeps its own code; other characters take the spare
     * codes in order of first use, and [writeFont]'s ToUnicode map turns every code back into text.
     */
    private fun encode(text: String): List<Int> {
        val codes = ArrayList<Int>(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (Character.isISOControl(cp)) continue
            val known = charCodes[cp]
            val code = when {
                known != null -> known
                cp in 0x20..0x7E -> cp
                else -> EXTRA_CODES.firstOrNull { it !in charCodes.values }
            }
            if (code == null) {
                charCodes['?'.code] = '?'.code // out of spare codes
                codes.add('?'.code)
            } else {
                charCodes[cp] = code
                codes.add(code)
            }
        }
        return codes
    }

    /** Courier is built into every PDF viewer and fixed-width, so nothing needs embedding. */
    private fun writeFont() {
        val toUnicodeId = newId()
        beginObject(fontId)
        ascii(
            "<</Type/Font/Subtype/Type1/BaseFont/Courier/Encoding/WinAnsiEncoding" +
                "/ToUnicode $toUnicodeId 0 R>>\nendobj\n",
        )
        val cmap = buildString {
            append("/CIDInit /ProcSet findresource begin\n12 dict begin\nbegincmap\n")
            append("/CIDSystemInfo <</Registry (Adobe) /Ordering (UCS) /Supplement 0>> def\n")
            append("/CMapName /Adobe-Identity-UCS def\n/CMapType 2 def\n")
            append("1 begincodespacerange\n<00> <FF>\nendcodespacerange\n")
            for (chunk in charCodes.entries.chunked(MAX_BFCHAR)) {
                append("${chunk.size} beginbfchar\n")
                for ((cp, code) in chunk) {
                    val utf16 = String(Character.toChars(cp)).map { hex(it.code, 4) }.joinToString("")
                    append("<${hex(code, 2)}> <$utf16>\n")
                }
                append("endbfchar\n")
            }
            append("endcmap\nCMapName currentdict /CMap defineresource pop\nend\nend\n")
        }
        writeDeflated(toUnicodeId, cmap)
    }

    private fun writeDeflated(id: Int, text: String) {
        val packed = ByteArrayOutputStream()
        DeflaterOutputStream(packed).use { it.write(text.toByteArray(Charsets.US_ASCII)) }
        beginObject(id)
        ascii("<</Filter/FlateDecode/Length ${packed.size()}>>\nstream\n")
        packed.writeTo(out)
        ascii("\nendstream\nendobj\n")
    }

    private fun newId(): Int {
        offsets.add(0)
        return offsets.size
    }

    private fun beginObject(id: Int) {
        offsets[id - 1] = out.size()
        ascii("$id 0 obj\n")
    }

    private fun ascii(text: String) {
        val bytes = text.toByteArray(Charsets.US_ASCII)
        out.write(bytes, 0, bytes.size)
    }

    companion object {
        private const val CATALOG_ID = 1
        private const val PAGES_ID = 2
        private const val FIRST_FREE_ID = 3

        /** Courier's advance width, as a fraction of the font size. */
        private const val COURIER_ADVANCE = 0.6

        /** Codes WinAnsi defines above ASCII; undefined codes have no reliable width. */
        private val EXTRA_CODES = 0xA1..0xFF

        /** A CMap allows at most 100 mappings per block. */
        private const val MAX_BFCHAR = 100

        /** Room for the longest lengths/offsets and for small differences in deflated content. */
        private const val SLACK_PER_PAGE = 48
        private const val SLACK_PER_FILE = 16

        /** A stand-in for a page whose size isn't known yet, at least as long when written out. */
        val UNKNOWN_PAGE = PdfPageSpec(9999.99, 9999.99)

        /**
         * An upper bound on every byte in the file apart from the JPEGs, for reserving room under a
         * size cap. Pass the real text runs: they count towards the cap too.
         */
        fun maxOverheadBytes(pages: List<PdfPageSpec>): Int {
            val writer = JpegPdfWriter()
            val widest = JpegInfo(widthPx = 65535, heightPx = 65535, components = 1)
            pages.forEach { writer.appendPage(it, widest, ByteArray(0)) }
            return writer.finish().size + pages.size * SLACK_PER_PAGE + SLACK_PER_FILE
        }

        private fun num(value: Double): String = String.format(Locale.ROOT, "%.2f", value)

        private fun hex(value: Int, digits: Int): String =
            value.toString(16).uppercase(Locale.ROOT).padStart(digits, '0')
    }
}
