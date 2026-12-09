package `in`.firm.consultancy.bayaan.cardfit.data.scanner

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.graphics.BitmapFactory
import android.net.Uri
import com.google.android.gms.tasks.Task
import `in`.firm.consultancy.bayaan.cardfit.domain.model.ScannedSide
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Real [Scanner] backed by the on-device ML Kit Document Scanner. The scanner provides its own
 * capture + crop/perspective-correction UI (no CameraX), and its models/UI are served by Google
 * Play services — the app itself needs no INTERNET permission.
 *
 * SCANNER_MODE_FULL gives the full editing UI: after the (auto- or manual-) capture the user can
 * drag the detected corners/boundary to correct a bad auto-detect, crop, rotate, and clean the
 * image before confirming. We always consume the corrected/cropped result
 * page(s), never the raw camera frame. Cards capture one page per side (front and back separately);
 * multi-page documents and receipts allow up to [Scanner.MAX_PAGES_PER_SCAN] pages per session,
 * captured in a row or imported from the gallery inside the scanner. The result is JPEG.
 *
 * Cropped pages are copied out of ML Kit's temporary location into `filesDir/scans/<prefix>-<ts>.jpg`.
 * Unique per-capture filenames mean a fresh scan never collides with a previous image's cache (so
 * thumbnails/OCR re-resolve correctly), and the captured sides survive process death for re-export
 * without re-scanning (CLAUDE.md section 12). Older files for the same slot are pruned on retake.
 */
class MlKitDocumentScanner(private val appContext: Context) : Scanner {

    private fun options(pageLimit: Int): GmsDocumentScannerOptions = GmsDocumentScannerOptions.Builder()
        .setGalleryImportAllowed(true) // import existing photos instead of capturing; needs no storage permission
        .setPageLimit(pageLimit.coerceIn(1, Scanner.MAX_PAGES_PER_SCAN))
        .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
        .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL) // full edit UI incl. manual crop
        .build()

    override fun startScanIntent(activity: Activity, pageLimit: Int): Task<IntentSender> =
        GmsDocumentScanning.getClient(options(pageLimit)).getStartScanIntent(activity)

    override suspend fun persistFirstPage(resultIntent: Intent?, slot: ScanSlot): ScannedSide? =
        // Card slots reuse one prefix per side; prune the previous file so a retake replaces it.
        persist(resultIntent, prefix = slot.name.lowercase(), prune = true, onlyFirst = true).pages.firstOrNull()

    override suspend fun persistPages(resultIntent: Intent?, prefix: String): PersistedPages =
        // Multi-page documents keep every page: unique prefix per page, no sibling pruning.
        persist(resultIntent, prefix = prefix, prune = false, onlyFirst = false)

    private suspend fun persist(resultIntent: Intent?, prefix: String, prune: Boolean, onlyFirst: Boolean): PersistedPages =
        withContext(Dispatchers.IO) {
            val result = GmsDocumentScanningResult.fromActivityResultIntent(resultIntent)
                ?: return@withContext PersistedPages(emptyList())
            val uris = result.pages.orEmpty().map { it.imageUri }.let { if (onlyFirst) it.take(1) else it }

            val dir = File(appContext.filesDir, SCAN_DIR).apply { mkdirs() }
            val namePrefix = "$prefix-"
            if (prune) {
                dir.listFiles()?.filter { it.name.startsWith(namePrefix) }?.forEach { it.delete() }
            }
            val stamp = System.currentTimeMillis()
            val pages = uris.mapIndexedNotNull { i, uri ->
                val name = if (uris.size == 1) "$namePrefix$stamp.jpg" else "$namePrefix$stamp-${i + 1}.jpg"
                copyPage(uri, File(dir, name))
            }
            PersistedPages(pages, failed = uris.size - pages.size)
        }

    /** Copy one scanned page to [dest]; null (and no file left behind) if it couldn't be read. */
    private fun copyPage(pageUri: Uri, dest: File): ScannedSide? {
        val copied = runCatching {
            appContext.contentResolver.openInputStream(pageUri)?.use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
                true
            } ?: false
        }.getOrDefault(false)

        // Treat an empty copy as a failure so the user retakes instead of hitting a broken export.
        if (!copied || dest.length() <= 0L) {
            dest.delete()
            return null
        }

        // Read pixel dimensions (bounds only — no full decode) for aspect-ratio classification.
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(dest.absolutePath, bounds)
        return ScannedSide(
            imageUri = Uri.fromFile(dest).toString(),
            widthPx = bounds.outWidth.coerceAtLeast(0),
            heightPx = bounds.outHeight.coerceAtLeast(0),
        )
    }

    private companion object {
        const val SCAN_DIR = "scans"
    }
}
