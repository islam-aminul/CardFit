package `in`.firm.consultancy.bayaan.cardfit.data.task

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.net.toUri
import androidx.core.util.AtomicFile
import `in`.firm.consultancy.bayaan.cardfit.data.photo.AndroidPhotoProcessor
import `in`.firm.consultancy.bayaan.cardfit.data.photo.NoBackgroundSegmenter
import `in`.firm.consultancy.bayaan.cardfit.domain.PAGE_SOURCE_MAX_DIM
import `in`.firm.consultancy.bayaan.cardfit.domain.PhotoEditParams
import `in`.firm.consultancy.bayaan.cardfit.domain.model.ScanSession
import `in`.firm.consultancy.bayaan.cardfit.domain.model.ScannedSide
import `in`.firm.consultancy.bayaan.cardfit.domain.task.DocumentEntry
import `in`.firm.consultancy.bayaan.cardfit.domain.task.Task
import `in`.firm.consultancy.bayaan.cardfit.domain.task.TaskJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * On-device task persistence (CLAUDE.md Phase 14, item 3). Each task lives in its own private
 * directory `filesDir/tasks/<taskId>/` holding `task.json` (kotlinx-serialization) plus the captured
 * image files. Nothing leaves the device; no new permissions; deleting a task removes its directory
 * (and therefore every image it owns). No identity numbers are stored — only image bytes + metadata.
 */
class AndroidTaskStore(private val context: Context) {

    private val root: File get() = File(context.filesDir, TASKS_DIR)
    private val processor = AndroidPhotoProcessor(context, NoBackgroundSegmenter)

    fun taskDir(taskId: String): File = File(root, taskId)

    /** Load all saved tasks (newest first), skipping any directory without a readable task.json. */
    suspend fun loadAll(): List<Task> = withContext(Dispatchers.IO) {
        val dirs = root.listFiles()?.filter { it.isDirectory } ?: return@withContext emptyList()
        dirs.mapNotNull(::read).sortedByDescending { it.createdAt }
    }

    suspend fun load(taskId: String): Task? = withContext(Dispatchers.IO) { read(taskDir(taskId)) }

    /**
     * Save [task] atomically: [AtomicFile] writes a new file and swaps it in, so running out of space
     * mid-write leaves the previous version instead of a half-written set. Throws [IOException] if
     * it can't be written.
     */
    suspend fun save(task: Task) = withContext(Dispatchers.IO) {
        val dir = taskDir(task.id).apply { mkdirs() }
        val atomic = AtomicFile(File(dir, TASK_FILE))
        val out = atomic.startWrite()
        try {
            out.write(TaskJson.encode(task).toByteArray(Charsets.UTF_8))
            atomic.finishWrite(out)
        } catch (e: IOException) {
            atomic.failWrite(out)
            throw e
        }
    }

    /** Read a task directory's task.json (or its backup after an interrupted write); null if unreadable. */
    private fun read(dir: File): Task? {
        val file = File(dir, TASK_FILE)
        if (!file.exists() && !File(dir, "$TASK_FILE.bak").exists()) return null
        return runCatching { TaskJson.decode(AtomicFile(file).readFully().toString(Charsets.UTF_8)) }.getOrNull()
    }

    /** Delete the whole task directory, including every image file it owns. */
    suspend fun delete(taskId: String) = withContext(Dispatchers.IO) {
        taskDir(taskId).deleteRecursively()
        Unit
    }

    /** Delete specific image files from a task directory (e.g. after an entry is removed/re-scanned). */
    suspend fun deleteImages(taskId: String, fileNames: List<String>) = withContext(Dispatchers.IO) {
        val dir = taskDir(taskId)
        fileNames.forEach { File(dir, it).delete() }
    }

    /**
     * Copy a captured image (from a `file://`/`content://` source URI) into the task directory under
     * [destName], returning its pixel dimensions (width, height) for aspect classification. Any [edit]
     * is applied to the copy, so thumbnails and exports both show it; the source isn't changed.
     * Returns null if the source can't be read.
     */
    suspend fun importImage(
        taskId: String,
        sourceUri: String,
        destName: String,
        edit: PhotoEditParams = PhotoEditParams(),
    ): Pair<Int, Int>? =
        withContext(Dispatchers.IO) {
            val dir = taskDir(taskId).apply { mkdirs() }
            val dest = File(dir, destName)
            if (!edit.isIdentity) return@withContext importEdited(sourceUri, dest, edit)
            val copied = context.contentResolver.openInputStream(sourceUri.toUri())?.use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
                true
            } ?: false
            if (!copied || dest.length() <= 0L) {
                dest.delete()
                return@withContext null
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(dest.absolutePath, bounds)
            bounds.outWidth.coerceAtLeast(0) to bounds.outHeight.coerceAtLeast(0)
        }

    /** Save [sourceUri] to [dest] with [edit] applied, at enough resolution to fill any paper size. */
    private suspend fun importEdited(sourceUri: String, dest: File, edit: PhotoEditParams): Pair<Int, Int>? {
        val edited = processor.process(sourceUri, edit, PAGE_SOURCE_MAX_DIM) ?: return null
        return try {
            val written = dest.outputStream().use { edited.compress(Bitmap.CompressFormat.JPEG, EDITED_QUALITY, it) }
            if (written) {
                edited.width to edited.height
            } else {
                dest.delete()
                null
            }
        } finally {
            edited.recycle()
        }
    }

    /** Absolute `file://` URI string for an image filename inside a task directory. */
    fun imageUri(taskId: String, fileName: String): String =
        File(taskDir(taskId), fileName).toUri().toString()

    /** Rebuild a [ScanSession] for a DOCUMENT entry, resolving its image filenames to file URIs. */
    fun documentSession(taskId: String, entry: DocumentEntry): ScanSession {
        val front = entry.frontImage?.let {
            ScannedSide(imageUri(taskId, it), entry.frontWidthPx, entry.frontHeightPx)
        }
        val back = entry.backImage?.let {
            ScannedSide(imageUri(taskId, it), entry.backWidthPx, entry.backHeightPx)
        }
        return ScanSession(
            cardType = requireNotNull(entry.cardType) { "Document entry missing card type" },
            front = front,
            back = back,
            customWidthMm = entry.customWidthMm,
            customHeightMm = entry.customHeightMm,
        )
    }

    private companion object {
        const val TASKS_DIR = "tasks"
        const val TASK_FILE = "task.json"
        const val EDITED_QUALITY = 95
    }
}
