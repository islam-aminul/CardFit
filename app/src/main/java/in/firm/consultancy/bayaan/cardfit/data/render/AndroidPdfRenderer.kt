package `in`.firm.consultancy.bayaan.cardfit.data.render

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import `in`.firm.consultancy.bayaan.cardfit.data.Ocr
import `in`.firm.consultancy.bayaan.cardfit.data.PdfRenderer
import `in`.firm.consultancy.bayaan.cardfit.data.RenderedOutput
import `in`.firm.consultancy.bayaan.cardfit.domain.JpegPdfWriter
import `in`.firm.consultancy.bayaan.cardfit.domain.OcrTextLayer
import `in`.firm.consultancy.bayaan.cardfit.domain.PageLayout
import `in`.firm.consultancy.bayaan.cardfit.domain.PdfPageSpec
import `in`.firm.consultancy.bayaan.cardfit.domain.PdfTextRun
import `in`.firm.consultancy.bayaan.cardfit.domain.TextLayerFilter
import `in`.firm.consultancy.bayaan.cardfit.domain.Units
import `in`.firm.consultancy.bayaan.cardfit.domain.mapImageRectToPage
import `in`.firm.consultancy.bayaan.cardfit.domain.PtRect
import `in`.firm.consultancy.bayaan.cardfit.domain.model.CardType
import `in`.firm.consultancy.bayaan.cardfit.domain.model.OutputMode
import `in`.firm.consultancy.bayaan.cardfit.domain.model.RenderConfig
import `in`.firm.consultancy.bayaan.cardfit.domain.model.ScanSession
import `in`.firm.consultancy.bayaan.cardfit.domain.targetJpegSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * PDF renderer (CLAUDE.md sections 6–8), with no iText/PDFBox.
 *
 *  - PRINT: framework [PdfDocument] page sized to the layout in points; each card drawn at its exact
 *    physical size, with optional 0.3pt corner crop-mark ticks just outside each card.
 *  - UPLOAD: layout composed to a single bitmap, JPEG-compressed under the size cap, and stored as
 *    is by [JpegPdfWriter] ([PdfDocument] would re-encode it losslessly and overshoot the cap).
 *
 * When [RenderConfig.searchableText] is set, an invisible (alpha-0) but real, selectable/searchable
 * OCR text layer is drawn over each side (Phase 11). OCR runs on each placed side on a background
 * dispatcher, and the recognized elements pass through [TextLayerFilter] (the masking hook) before
 * being written — raw OCR is never embedded directly.
 */
class AndroidPdfRenderer(
    private val context: Context,
    private val ocr: Ocr,
    private val textFilter: TextLayerFilter,
) : PdfRenderer {

    override suspend fun render(session: ScanSession, config: RenderConfig): RenderedOutput =
        withContext(Dispatchers.Default) {
            val front = decodeSampledBitmap(context, requireNotNull(session.front).imageUri)
                ?: error("Could not read the front image")
            val back = session.back?.let { decodeSampledBitmap(context, it.imageUri) }
            val sides = listOfNotNull(front, back)

            // OCR each placed side (front, then back) for the optional text layer. Off the main
            // thread via recognizeLayer; never logged.
            val sideUris = listOfNotNull(session.front?.imageUri, session.back?.imageUri)
            val ocrLayers: List<OcrTextLayer> = if (config.searchableText) {
                sideUris.map { ocr.recognizeLayer(it) }
            } else {
                emptyList()
            }

            try {
                val layout = planLayout(session, config, sides)
                val paint = cardPaint(config.grayscale)

                if (config.mode == OutputMode.UPLOAD) {
                    renderUploadPdf(layout, sides, paint, config, ocrLayers, session.cardType)
                } else {
                    val pageWidthPt = Units.mmToPoints(layout.pageWidthMm).roundToInt().coerceAtLeast(1)
                    val pageHeightPt = Units.mmToPoints(layout.pageHeightMm).roundToInt().coerceAtLeast(1)
                    renderPrintPdf(layout, sides, paint, config, pageWidthPt, pageHeightPt, ocrLayers, session.cardType)
                }
            } finally {
                front.recycle()
                back?.recycle()
            }
        }

    private fun renderPrintPdf(
        layout: PageLayout,
        sides: List<Bitmap>,
        paint: Paint,
        config: RenderConfig,
        pageWidthPt: Int,
        pageHeightPt: Int,
        ocrLayers: List<OcrTextLayer>,
        cardType: CardType,
    ): RenderedOutput {
        val document = PdfDocument()
        val pageInfo = PdfDocument.PageInfo.Builder(pageWidthPt, pageHeightPt, 1).create()
        val page = document.startPage(pageInfo)
        val canvas = page.canvas
        canvas.drawColor(Color.WHITE)

        layout.cards.forEachIndexed { i, rect ->
            val src = sides[i]
            val dst = RectF(
                mmToPtF(rect.xMm),
                mmToPtF(rect.yMm),
                mmToPtF(rect.xMm + rect.widthMm),
                mmToPtF(rect.yMm + rect.heightMm),
            )
            canvas.drawBitmap(src, centerCropSrcRect(src, dst.width(), dst.height()), dst, paint)
            if (config.roundCorners) {
                drawRoundedCardCorners(canvas, dst, mmToPtF(Units.ID1_CORNER_RADIUS_MM))
            }
            if (config.cropMarks) drawCropMarks(canvas, dst)
        }

        drawTextLayer(canvas, layout, ocrLayers, cardType)

        document.finishPage(page)
        val out = ByteArrayOutputStream()
        document.writeTo(out)
        document.close()
        return RenderedOutput(out.toByteArray())
    }

    private fun renderUploadPdf(
        layout: PageLayout,
        sides: List<Bitmap>,
        paint: Paint,
        config: RenderConfig,
        ocrLayers: List<OcrTextLayer>,
        cardType: CardType,
    ): RenderedOutput {
        var cachedDpi = -1
        var cached: Bitmap? = null
        val cornerMm = if (config.roundCorners) Units.ID1_CORNER_RADIUS_MM else 0.0
        fun pageAt(dpi: Int): Bitmap {
            if (dpi != cachedDpi || cached == null) {
                cached?.recycle()
                cached = composePageBitmap(layout, sides, dpi, paint, cornerMm)
                cachedDpi = dpi
            }
            return cached!!
        }

        try {
            val page = PdfPageSpec(
                widthPt = Units.mmToPoints(layout.pageWidthMm),
                heightPt = Units.mmToPoints(layout.pageHeightMm),
                text = textRuns(layout, ocrLayers, cardType),
            )
            val capBytes = config.maxFileSizeKb?.let { it * 1024 }
            val dpi: Int
            val quality: Int

            if (capBytes == null) {
                dpi = config.dpi
                quality = PRINT_JPEG_QUALITY
            } else {
                // Leave room for everything in the PDF besides the JPEG, including the text layer.
                val target = targetJpegSize(
                    maxBytes = capBytes,
                    startDpi = config.dpi,
                    overheadBytes = JpegPdfWriter.maxOverheadBytes(listOf(page)),
                    compress = { d, q -> jpegByteCount(pageAt(d), q) },
                )
                dpi = target.dpi
                quality = target.quality
            }

            val bytes = JpegPdfWriter().run {
                addPage(page, jpegBytes(pageAt(dpi), quality))
                finish()
            }
            // Judged on the finished file, so going over the cap can never be silent.
            val warning = if (capBytes != null && bytes.size > capBytes) {
                "Couldn't reach the ${config.maxFileSizeKb} KB cap for the PDF; saved " +
                    "the smallest legible version (~$dpi dpi)."
            } else {
                null
            }
            return RenderedOutput(bytes, warning)
        } finally {
            cached?.recycle()
        }
    }

    /** Thin 0.3pt corner ticks placed just outside each card corner (print crop marks). */
    private fun drawCropMarks(canvas: Canvas, rect: RectF) {
        val mark = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 0.3f
            isAntiAlias = true
        }
        val len = 6f
        val gap = 2f
        // Top-left
        canvas.drawLine(rect.left - gap - len, rect.top, rect.left - gap, rect.top, mark)
        canvas.drawLine(rect.left, rect.top - gap - len, rect.left, rect.top - gap, mark)
        // Top-right
        canvas.drawLine(rect.right + gap, rect.top, rect.right + gap + len, rect.top, mark)
        canvas.drawLine(rect.right, rect.top - gap - len, rect.right, rect.top - gap, mark)
        // Bottom-left
        canvas.drawLine(rect.left - gap - len, rect.bottom, rect.left - gap, rect.bottom, mark)
        canvas.drawLine(rect.left, rect.bottom + gap, rect.left, rect.bottom + gap + len, mark)
        // Bottom-right
        canvas.drawLine(rect.right + gap, rect.bottom, rect.right + gap + len, rect.bottom, mark)
        canvas.drawLine(rect.right, rect.bottom + gap, rect.right, rect.bottom + gap + len, mark)
    }

    /**
     * The OCR text for each placed side. Each side maps its own boxes into its own layout rect (in
     * points) via [mapImageRectToPage], so text aligns with that side's picture. Elements pass
     * through [textFilter] first (masking hook); both PDF paths get their text only from here.
     */
    private fun textRuns(
        layout: PageLayout,
        ocrLayers: List<OcrTextLayer>,
        cardType: CardType,
    ): List<PdfTextRun> = layout.cards.flatMapIndexed { i, rect ->
        val layer = ocrLayers.getOrNull(i)
        if (layer == null || layer.imageWidthPx <= 0 || layer.imageHeightPx <= 0) {
            return@flatMapIndexed emptyList()
        }
        val sideRect = PtRect(
            left = mmToPtF(rect.xMm).toDouble(),
            top = mmToPtF(rect.yMm).toDouble(),
            right = mmToPtF(rect.xMm + rect.widthMm).toDouble(),
            bottom = mmToPtF(rect.yMm + rect.heightMm).toDouble(),
        )
        textFilter.filter(layer.elements, cardType).map { element ->
            PdfTextRun(
                element.text,
                mapImageRectToPage(element.box, layer.imageWidthPx, layer.imageHeightPx, sideRect),
            )
        }
    }

    /**
     * Draw the invisible OCR text layer on a print page. Drawing real text (near-zero alpha) keeps it
     * selectable/searchable while invisible.
     */
    private fun drawTextLayer(
        canvas: Canvas,
        layout: PageLayout,
        ocrLayers: List<OcrTextLayer>,
        cardType: CardType,
    ) {
        if (ocrLayers.isEmpty()) return
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            // Minimal NON-ZERO alpha (~0.4%): the PDF backend culls fully-transparent text (alpha 0)
            // so no glyphs/font are emitted; alpha 1 keeps the text real and selectable while staying
            // visually imperceptible.
            color = Color.argb(1, 0, 0, 0)
        }
        for (run in textRuns(layout, ocrLayers, cardType)) {
            drawInvisibleText(canvas, run.text, run.rect, textPaint)
        }
    }

    /** Draw [text] as real (selectable) but invisible glyphs, sized/stretched to fill [rect]. */
    private fun drawInvisibleText(canvas: Canvas, text: String, rect: PtRect, paint: Paint) {
        val height = rect.height.toFloat()
        val width = rect.width.toFloat()
        if (height <= 0f || width <= 0f || text.isEmpty()) return

        paint.textScaleX = 1f
        paint.textSize = height
        val measured = paint.measureText(text)
        if (measured > 0f) {
            paint.textScaleX = (width / measured).coerceIn(0.05f, 20f)
        }
        // Baseline near the bottom of the mapped box so the run sits over the visible word.
        canvas.drawText(text, rect.left.toFloat(), rect.bottom.toFloat(), paint)
    }
}
