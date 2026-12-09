package `in`.firm.consultancy.bayaan.cardfit.data.history

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.net.toUri
import androidx.core.util.AtomicFile
import `in`.firm.consultancy.bayaan.cardfit.data.AndroidPrefs
import `in`.firm.consultancy.bayaan.cardfit.data.photo.AndroidPhotoProcessor
import `in`.firm.consultancy.bayaan.cardfit.data.photo.NoBackgroundSegmenter
import `in`.firm.consultancy.bayaan.cardfit.data.render.decodeSampledBitmap
import `in`.firm.consultancy.bayaan.cardfit.domain.CardExportSettings
import `in`.firm.consultancy.bayaan.cardfit.domain.PhotoEditParams
import `in`.firm.consultancy.bayaan.cardfit.domain.PhotoExportSettings
import `in`.firm.consultancy.bayaan.cardfit.domain.PhotoSize
import `in`.firm.consultancy.bayaan.cardfit.domain.history.DocumentRecord
import `in`.firm.consultancy.bayaan.cardfit.domain.history.HistoryImage
import `in`.firm.consultancy.bayaan.cardfit.domain.history.HistoryItem
import `in`.firm.consultancy.bayaan.cardfit.domain.history.HistoryJson
import `in`.firm.consultancy.bayaan.cardfit.domain.history.HistoryKind
import `in`.firm.consultancy.bayaan.cardfit.domain.history.HistoryPage
import `in`.firm.consultancy.bayaan.cardfit.domain.history.HistoryRetention
import `in`.firm.consultancy.bayaan.cardfit.domain.history.PhotoRecord
import `in`.firm.consultancy.bayaan.cardfit.domain.history.recentFirst
import `in`.firm.consultancy.bayaan.cardfit.domain.model.ScanSession
import `in`.firm.consultancy.bayaan.cardfit.domain.model.ScannedSide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * On-device History storage (Phase 15). Each item has a private folder `filesDir/history/<id>/`
 * holding `item.json` and its images (scans or the original photo, plus a small thumbnail). Images
 * are copied in when an item is recorded, so it can be reopened after the capture files are gone.
 *
 * `item.json` is written with [AtomicFile]: running out of space mid-write leaves the previous
 * version, never a half-written file. One shared instance ([get]) and lock serialise every change,
 * because several screens record and edit History at once.
 */
class AndroidHistoryStore private constructor(private val context: Context) {

    private val root: File get() = File(context.filesDir, HISTORY_DIR)
    private val lock = Mutex()
    private val processor = AndroidPhotoProcessor(context, NoBackgroundSegmenter)
    private val prefs = AndroidPrefs(context)

    fun imageUri(id: String, file: String): String = File(itemDir(id), file).toUri().toString()

    /** Every item, most recently used first; unreadable folders are skipped. */
    suspend fun loadAll(): List<HistoryItem> = io { readAll() }

    /** True when every image the item needs to reopen is still on disk. */
    suspend fun isComplete(item: HistoryItem): Boolean = io {
        item.imageFiles().filter { it != item.thumbnail }.all { File(itemDir(item.id), it).isFile }
    }

    /**
     * Record a document export: copy the session's images in (if they aren't there already), apply
     * the first page's edits to a thumbnail, and save. Updates [existingId] when given and still
     * present, else creates an item. Returns the saved item; throws [IOException] if it can't be saved.
     */
    suspend fun recordDocument(
        existingId: String?,
        session: ScanSession,
        settings: CardExportSettings,
        name: String,
        nowMs: Long = System.currentTimeMillis(),
    ): HistoryItem = io {
        val existing = existingId?.let { read(itemDir(it)) }
        val id = existing?.id ?: newId()
        val dir = itemDir(id).apply { mkdirs() }
        val pages = session.documentPages.map { HistoryPage(copyIn(dir, it.side), it.widthMm, it.edit) }
        val record = DocumentRecord(
            cardType = session.cardType,
            front = if (pages.isEmpty()) session.front?.let { copyIn(dir, it) } else null,
            back = if (pages.isEmpty()) session.back?.let { copyIn(dir, it) } else null,
            pages = pages,
            customWidthMm = session.customWidthMm,
            customHeightMm = session.customHeightMm,
            settings = settings,
        )
        val first = pages.firstOrNull()?.let { it.image to it.edit } ?: record.front?.let { it to PhotoEditParams() }
        val thumb = first?.let { (image, edit) -> writeThumbnail(dir) { processor.process(imageUri(id, image.file), edit, THUMB_DIM) } }
        save(dir, (existing ?: newItem(id, HistoryKind.DOCUMENT, nowMs)).exported(name, thumb, nowMs).copy(document = record))
    }

    /**
     * Record a photo export: copy the original image in and keep the edits, so the photo can be
     * edited again. [editedUri] is the export's edited image, used for the thumbnail.
     */
    suspend fun recordPhoto(
        existingId: String?,
        sourceUri: String,
        edit: PhotoEditParams,
        size: PhotoSize,
        customWidthMm: Double?,
        customHeightMm: Double?,
        settings: PhotoExportSettings,
        name: String,
        editedUri: String?,
        nowMs: Long = System.currentTimeMillis(),
    ): HistoryItem = io {
        val existing = existingId?.let { read(itemDir(it)) }
        val id = existing?.id ?: newId()
        val dir = itemDir(id).apply { mkdirs() }
        val source = copyIn(dir, ScannedSide(sourceUri))
        val record = PhotoRecord(source, edit, size, customWidthMm, customHeightMm, settings)
        val thumb = writeThumbnail(dir) {
            editedUri?.let { decodeSampledBitmap(context, it, THUMB_DIM) }
                ?: processor.process(imageUri(id, source.file), edit.copy(removeBackground = false), THUMB_DIM)
        }
        save(dir, (existing ?: newItem(id, HistoryKind.PHOTO, nowMs)).exported(name, thumb, nowMs).copy(photo = record))
    }

    /** Mark an item as used now (it was reopened), restarting its keep period. */
    suspend fun touch(id: String, nowMs: Long = System.currentTimeMillis()): HistoryItem? = update(id) { it.copy(lastUsedAt = nowMs) }

    suspend fun setPinned(id: String, pinned: Boolean): HistoryItem? = update(id) { it.copy(pinned = pinned) }

    suspend fun delete(id: String) = io { itemDir(id).deleteRecursively(); Unit }

    suspend fun clear() = io { root.deleteRecursively(); Unit }

    /** The keep period in days from About > History, or null when automatic deletion is off. */
    suspend fun retentionDays(): Int? = prefs.prefs.first().let {
        HistoryRetention.days(it.historyAutoDelete, it.historyKeepPeriod)
    }

    /**
     * Delete items unused for the chosen keep period (pinned ones are kept); nothing when automatic
     * deletion is off. Returns how many were deleted.
     */
    suspend fun purgeExpired(nowMs: Long = System.currentTimeMillis()): Int {
        val days = retentionDays() ?: return 0
        return io {
            val expired = HistoryRetention.expired(readAll(), nowMs, days)
            expired.forEach { itemDir(it.id).deleteRecursively() }
            expired.size
        }
    }

    /** How many items a keep period of [days] would delete now (to warn before shortening it). */
    suspend fun countExpired(days: Int?, nowMs: Long = System.currentTimeMillis()): Int =
        io { HistoryRetention.expired(readAll(), nowMs, days).size }

    // ---- internals (call only while holding the lock) ----

    private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { lock.withLock { block() } }

    private suspend fun update(id: String, change: (HistoryItem) -> HistoryItem): HistoryItem? = io {
        val dir = itemDir(id)
        read(dir)?.let { save(dir, change(it)) }
    }

    private fun itemDir(id: String): File = File(root, id)

    private fun readAll(): List<HistoryItem> =
        (root.listFiles()?.filter { it.isDirectory } ?: emptyList()).mapNotNull(::read).recentFirst()

    private fun read(dir: File): HistoryItem? {
        val file = File(dir, ITEM_FILE)
        if (!file.exists() && !File(dir, "$ITEM_FILE.bak").exists()) return null
        return runCatching { HistoryJson.decode(AtomicFile(file).readFully().toString(Charsets.UTF_8)) }.getOrNull()
    }

    /** Write [item] atomically, then delete images it no longer uses. */
    private fun save(dir: File, item: HistoryItem): HistoryItem {
        val atomic = AtomicFile(File(dir, ITEM_FILE))
        val out = atomic.startWrite()
        try {
            out.write(HistoryJson.encode(item).toByteArray(Charsets.UTF_8))
            atomic.finishWrite(out)
        } catch (e: IOException) {
            atomic.failWrite(out)
            throw e
        }
        val keep = item.imageFiles() + ITEM_FILE
        dir.listFiles()?.filter { it.isFile && it.name !in keep && !it.name.startsWith("$ITEM_FILE.") }?.forEach { it.delete() }
        return item
    }

    /** Copy [side]'s image into [dir] unless it is already there. Throws if it can't be read or written. */
    private fun copyIn(dir: File, side: ScannedSide): HistoryImage {
        val uri = side.imageUri.toUri()
        val local = uri.path?.let(::File)
        if (uri.scheme == "file" && local != null && local.parentFile?.canonicalFile == dir.canonicalFile && local.isFile) {
            return HistoryImage(local.name, side.widthPx, side.heightPx).withSizeFrom(local)
        }
        val dest = File(dir, "img-${newId().take(8)}.jpg")
        val copied = context.contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { input.copyTo(it) }
        }
        if (copied == null || dest.length() <= 0L) {
            dest.delete()
            throw IOException("Couldn't copy an image into History")
        }
        return HistoryImage(dest.name, side.widthPx, side.heightPx).withSizeFrom(dest)
    }

    private fun HistoryImage.withSizeFrom(file: File): HistoryImage {
        if (widthPx > 0 && heightPx > 0) return this
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        return copy(widthPx = bounds.outWidth.coerceAtLeast(0), heightPx = bounds.outHeight.coerceAtLeast(0))
    }

    /** Save a small JPEG preview; a failed preview never stops the item being recorded. */
    private suspend fun writeThumbnail(dir: File, render: suspend () -> Bitmap?): String? {
        val bitmap = runCatching { render() }.getOrNull() ?: return null
        return try {
            val file = File(dir, "thumb-${newId().take(8)}.jpg")
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, THUMB_QUALITY, it) }
            file.name
        } catch (e: IOException) {
            null
        } finally {
            bitmap.recycle()
        }
    }

    private fun newItem(id: String, kind: HistoryKind, nowMs: Long) =
        HistoryItem(id = id, kind = kind, createdAt = nowMs, lastUsedAt = nowMs)

    private fun HistoryItem.exported(name: String, thumb: String?, nowMs: Long) = copy(
        name = name.trim(),
        lastUsedAt = nowMs,
        lastExportedAt = nowMs,
        exportCount = exportCount + 1,
        thumbnail = thumb ?: thumbnail,
    )

    private fun newId(): String = UUID.randomUUID().toString()

    companion object {
        private const val HISTORY_DIR = "history"
        private const val ITEM_FILE = "item.json"
        private const val THUMB_DIM = 360
        private const val THUMB_QUALITY = 85

        // Holds only the application context (see get), which lives as long as the process: no leak.
        @SuppressLint("StaticFieldLeak")
        @Volatile private var instance: AndroidHistoryStore? = null

        fun get(context: Context): AndroidHistoryStore =
            instance ?: synchronized(this) {
                instance ?: AndroidHistoryStore(context.applicationContext).also { instance = it }
            }
    }
}
