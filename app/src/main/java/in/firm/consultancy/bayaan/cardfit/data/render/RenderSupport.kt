package `in`.firm.consultancy.bayaan.cardfit.data.render

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import androidx.core.net.toUri
import androidx.exifinterface.media.ExifInterface
import `in`.firm.consultancy.bayaan.cardfit.domain.CARD_SOURCE_MAX_DIM
import `in`.firm.consultancy.bayaan.cardfit.domain.MAX_DECODE_PIXELS
import `in`.firm.consultancy.bayaan.cardfit.domain.Units
import `in`.firm.consultancy.bayaan.cardfit.domain.fitWithin
import `in`.firm.consultancy.bayaan.cardfit.domain.sourceSampleSize
import `in`.firm.consultancy.bayaan.cardfit.domain.model.ScanSession
import `in`.firm.consultancy.bayaan.cardfit.domain.LayoutCalculator
import `in`.firm.consultancy.bayaan.cardfit.domain.LayoutPlanner
import `in`.firm.consultancy.bayaan.cardfit.domain.PageLayout
import `in`.firm.consultancy.bayaan.cardfit.domain.SideInfo
import `in`.firm.consultancy.bayaan.cardfit.domain.model.RenderConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Shared Android rendering helpers for the PDF/JPEG renderers. Memory-conscious per CLAUDE.md
 * section 12: source images are decoded no larger than needed, the page canvas is RGB_565, size probes
 * use a counting stream (no byte buffers), and callers process one page bitmap at a time and recycle.
 */

internal const val PRINT_JPEG_QUALITY = 92

/**
 * Decode a source image, scaled so its largest side is <= [maxDim] px to bound memory.
 *
 * Reads the bytes once and decodes with [BitmapFactory.decodeByteArray]. This is deliberately NOT
 * `openInputStream` + `decodeStream`: that combination can return null over some ContentResolver
 * streams even for valid images (a long-standing `decodeStream` quirk). Decoding from a byte array
 * is reliable for both `file://` and `content://` sources.
 */
internal fun decodeSampledBitmap(context: Context, uriString: String, maxDim: Int = CARD_SOURCE_MAX_DIM): Bitmap? =
    readAllBytes(context, uriString)?.let { decodeSampledBytes(it, maxDim) }

/**
 * As [decodeSampledBitmap], for image bytes already in memory. Decodes at the power-of-two size that
 * still covers [maxDim] and then scales down to it, so detail isn't lost to rounding (see
 * [sourceSampleSize]). If memory runs out, it retries at half the size instead of crashing.
 */
internal fun decodeSampledBytes(bytes: ByteArray, maxDim: Int): Bitmap? {
    if (bytes.isEmpty()) return null

    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val w = bounds.outWidth
    val h = bounds.outHeight
    if (w <= 0 || h <= 0) return null

    var sample = sourceSampleSize(w, h, maxDim, decodePixelBudget())
    while (true) {
        try {
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
            return applyExifOrientation(scaleToFit(decoded, maxDim), bytes)
        } catch (e: OutOfMemoryError) {
            if (max(w, h) / sample <= MIN_RETRY_DIM) throw e
            sample *= 2
        }
    }
}

/** Below this longest side, running out of memory isn't something a smaller decode can fix. */
private const val MIN_RETRY_DIM = 1000

/** Smallest pixel budget: matches the card limit, so small heaps do no worse than before. */
private const val MIN_DECODE_PIXELS = 4_000_000L

/**
 * Most pixels to decode at once. Before Android 8, bitmaps share the app's small Java heap, and the
 * edit pipeline holds about two copies at 4 bytes per pixel, so keep one decode to a sixth of it.
 */
private fun decodePixelBudget(): Long =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        MAX_DECODE_PIXELS
    } else {
        (Runtime.getRuntime().maxMemory() / 24).coerceIn(MIN_DECODE_PIXELS, MAX_DECODE_PIXELS)
    }

private fun scaleToFit(bmp: Bitmap, maxDim: Int): Bitmap {
    val (w, h) = fitWithin(bmp.width, bmp.height, maxDim)
    if (w == bmp.width && h == bmp.height) return bmp
    val scaled = bmp.scale(w, h)
    if (scaled !== bmp) bmp.recycle()
    return scaled
}

/**
 * Rotate/flip [bmp] so it is displayed upright, honouring the JPEG's EXIF orientation tag. Camera
 * captures commonly store the photo sideways with an orientation flag rather than rotating the pixels;
 * without this the preview would come up rotated (e.g. facing "east" instead of "north"). Decoding
 * from a byte array bypasses BitmapFactory's EXIF handling, so we apply it explicitly here.
 */
private fun applyExifOrientation(bmp: Bitmap, bytes: ByteArray): Bitmap {
    val orientation = try {
        ExifInterface(java.io.ByteArrayInputStream(bytes))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (e: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    }
    val matrix = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(270f); matrix.postScale(-1f, 1f) }
        else -> return bmp
    }
    return try {
        val out = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
        if (out !== bmp) bmp.recycle()
        out
    } catch (e: OutOfMemoryError) {
        bmp
    }
}

private fun readAllBytes(context: Context, uriString: String): ByteArray? = try {
    context.contentResolver.openInputStream(uriString.toUri())?.use { it.readBytes() }
} catch (e: Exception) {
    null
}

/** Paint for drawing card images; applies a saturation-0 ColorMatrix when [grayscale]. */
internal fun cardPaint(grayscale: Boolean): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    isFilterBitmap = true
    isDither = true
    if (grayscale) {
        colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
    }
}

/**
 * Center-crop source rectangle so [src] fills a destination of the given aspect without stretching
 * (CLAUDE.md section 6 aspect reconciliation: crop the minimal amount, never stretch).
 */
internal fun centerCropSrcRect(src: Bitmap, dstWidth: Float, dstHeight: Float): Rect {
    val dstAspect = dstWidth / dstHeight
    val srcAspect = src.width.toFloat() / src.height.toFloat()
    return if (srcAspect > dstAspect) {
        val cropW = (src.height * dstAspect).roundToInt().coerceIn(1, src.width)
        val x = ((src.width - cropW) / 2f).roundToInt().coerceAtLeast(0)
        Rect(x, 0, x + cropW, src.height)
    } else {
        val cropH = (src.width / dstAspect).roundToInt().coerceIn(1, src.height)
        val y = ((src.height - cropH) / 2f).roundToInt().coerceAtLeast(0)
        Rect(0, y, src.width, y + cropH)
    }
}

/** Plan + calculate the page layout for a session/config given the decoded sides. */
internal fun planLayout(session: ScanSession, config: RenderConfig, sides: List<Bitmap>): PageLayout {
    // Prefer the cropped sides' recorded pixel dimensions (used for aspect classification); fall back
    // to the decoded bitmap dimensions (same aspect) if unknown.
    val scanned = listOfNotNull(session.front, session.back)
    val sideInfos = sides.mapIndexed { i, bmp ->
        val s = scanned.getOrNull(i)
        if (s != null && s.widthPx > 0 && s.heightPx > 0) {
            SideInfo(s.widthPx, s.heightPx)
        } else {
            SideInfo(bmp.width, bmp.height)
        }
    }
    val input = LayoutPlanner.plan(
        cardType = session.cardType,
        mode = config.mode,
        paper = config.paper,
        sides = sideInfos,
        sizeOverride = config.sizeOverride,
        customWidthMm = session.customWidthMm,
        customHeightMm = session.customHeightMm,
        pageOrientation = config.pageOrientation,
        contentScalePercent = config.contentScalePercent,
    )
    return LayoutCalculator.calculate(input)
}

/**
 * Compose the whole page as one RGB_565 bitmap at [dpi] (white background), drawing each side
 * center-cropped into its layout rect. Caller owns + recycles the returned bitmap.
 */
internal fun composePageBitmap(
    layout: PageLayout,
    sides: List<Bitmap>,
    dpi: Int,
    paint: Paint,
    cornerRadiusMm: Double = 0.0,
    cropMarks: Boolean = false,
): Bitmap {
    val wPx = Units.mmToPixels(layout.pageWidthMm, dpi).coerceAtLeast(1)
    val hPx = Units.mmToPixels(layout.pageHeightMm, dpi).coerceAtLeast(1)
    val bmp = createBitmap(wPx, hPx, Bitmap.Config.RGB_565)
    val canvas = Canvas(bmp)
    canvas.drawColor(Color.WHITE)
    val cornerPx = if (cornerRadiusMm > 0.0) mmToPxF(cornerRadiusMm, dpi) else 0f
    layout.cards.forEachIndexed { i, rect ->
        val src = sides[i]
        val dst = RectF(
            mmToPxF(rect.xMm, dpi),
            mmToPxF(rect.yMm, dpi),
            mmToPxF(rect.xMm + rect.widthMm, dpi),
            mmToPxF(rect.yMm + rect.heightMm, dpi),
        )
        canvas.drawBitmap(src, centerCropSrcRect(src, dst.width(), dst.height()), dst, paint)
        drawRoundedCardCorners(canvas, dst, cornerPx)
        if (cropMarks) drawCropMarks(canvas, dst, unitsPerPt = dpi / 72f)
    }
    return bmp
}

/**
 * Print crop marks: thin (0.3 pt) corner ticks placed just outside each corner of [rect], so the
 * printed card or receipt can be cut out accurately. [unitsPerPt] converts points to the canvas's
 * units: 1 for a PDF canvas (points), dpi / 72 for a bitmap (pixels).
 */
internal fun drawCropMarks(canvas: Canvas, rect: RectF, unitsPerPt: Float = 1f) {
    val mark = Paint().apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = 0.3f * unitsPerPt
        isAntiAlias = true
    }
    val len = 6f * unitsPerPt
    val gap = 2f * unitsPerPt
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
 * Trim a card's four corners to a rounded-rectangle of [radius] by painting the corner "nubs" white
 * (the page background) with anti-aliasing. Used for PVC cards (PAN/Aadhaar/EPIC) whose true corners
 * are rounded — the rectangular scan crop leaves off-colour background in those corners. Unit-agnostic
 * ([radius] in the canvas's own units), so it serves both the px page bitmap and the PDF point canvas.
 * No-op when [radius] <= 0.
 */
internal fun drawRoundedCardCorners(canvas: Canvas, rect: RectF, radius: Float) {
    val r = radius.coerceAtMost(minOf(rect.width(), rect.height()) / 2f)
    if (r <= 0f) return
    val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
    val l = rect.left
    val t = rect.top
    val rr = rect.right
    val b = rect.bottom
    val path = Path()

    fun wedge(moveX: Float, moveY: Float, lineX: Float, lineY: Float, oval: RectF, start: Float) {
        path.reset()
        path.moveTo(moveX, moveY)
        path.lineTo(lineX, lineY)
        path.arcTo(oval, start, -90f, false)
        path.close()
        canvas.drawPath(path, white)
    }
    // Top-left, top-right, bottom-right, bottom-left.
    wedge(l, t, l + r, t, RectF(l, t, l + 2 * r, t + 2 * r), 270f)
    wedge(rr, t, rr, t + r, RectF(rr - 2 * r, t, rr, t + 2 * r), 0f)
    wedge(rr, b, rr - r, b, RectF(rr - 2 * r, b - 2 * r, rr, b), 90f)
    wedge(l, b, l, b - r, RectF(l, b - 2 * r, l + 2 * r, b), 180f)
}

internal fun mmToPxF(mm: Double, dpi: Int): Float = (mm * dpi / Units.MM_PER_INCH).toFloat()

internal fun mmToPtF(mm: Double): Float = Units.mmToPoints(mm).toFloat()

/** Measure JPEG size at [quality] without allocating the bytes (counting stream). */
internal fun jpegByteCount(bitmap: Bitmap, quality: Int): Int {
    val counter = object : OutputStream() {
        var count = 0
        override fun write(b: Int) { count++ }
        override fun write(b: ByteArray) { count += b.size }
        override fun write(b: ByteArray, off: Int, len: Int) { count += len }
    }
    bitmap.compress(Bitmap.CompressFormat.JPEG, quality, counter)
    return counter.count
}

internal fun jpegBytes(bitmap: Bitmap, quality: Int): ByteArray {
    val out = ByteArrayOutputStream()
    bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
    return out.toByteArray()
}

/**
 * Write JPEG DPI density into [bytes] via ExifInterface (TAG_X/Y_RESOLUTION = dpi, RESOLUTION_UNIT =
 * inches) and return the tagged bytes. Uses a short-lived temp file in the cache dir.
 */
internal fun writeJpegDpi(context: Context, bytes: ByteArray, dpi: Int): ByteArray {
    val tmp = File.createTempFile("cardfit_", ".jpg", context.cacheDir)
    return try {
        tmp.writeBytes(bytes)
        ExifInterface(tmp.absolutePath).apply {
            setAttribute(ExifInterface.TAG_X_RESOLUTION, "$dpi/1")
            setAttribute(ExifInterface.TAG_Y_RESOLUTION, "$dpi/1")
            setAttribute(ExifInterface.TAG_RESOLUTION_UNIT, RESOLUTION_UNIT_INCHES)
            saveAttributes()
        }
        tmp.readBytes()
    } finally {
        tmp.delete()
    }
}

/**
 * Bytes [writeJpegDpi] adds to a file. It runs after the size search, so this must be reserved under
 * the cap. Measured on a tiny image, because the amount depends on ExifInterface, not on the picture.
 */
internal fun jpegDpiOverheadBytes(context: Context, dpi: Int): Int {
    val tiny = createBitmap(1, 1)
    val plain = try {
        jpegBytes(tiny, 50)
    } finally {
        tiny.recycle()
    }
    return (writeJpegDpi(context, plain, dpi).size - plain.size).coerceAtLeast(0)
}

// ExifInterface RESOLUTION_UNIT value for inches.
private const val RESOLUTION_UNIT_INCHES = "2"
