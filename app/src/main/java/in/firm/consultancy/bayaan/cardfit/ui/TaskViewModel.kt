package `in`.firm.consultancy.bayaan.cardfit.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import `in`.firm.consultancy.bayaan.cardfit.data.AndroidExportSettingsStore
import `in`.firm.consultancy.bayaan.cardfit.data.AndroidFileSaver
import `in`.firm.consultancy.bayaan.cardfit.data.ExportSettingsStore
import `in`.firm.consultancy.bayaan.cardfit.data.export.ExportedFile
import `in`.firm.consultancy.bayaan.cardfit.data.export.ShareItem
import `in`.firm.consultancy.bayaan.cardfit.data.ocr.MlKitOcr
import `in`.firm.consultancy.bayaan.cardfit.data.task.AndroidTaskStore
import `in`.firm.consultancy.bayaan.cardfit.data.task.TaskExporter
import `in`.firm.consultancy.bayaan.cardfit.domain.FileTimestamp
import `in`.firm.consultancy.bayaan.cardfit.domain.NameParser
import `in`.firm.consultancy.bayaan.cardfit.domain.SizeOverride
import `in`.firm.consultancy.bayaan.cardfit.domain.model.CardType
import `in`.firm.consultancy.bayaan.cardfit.domain.model.OutputMode
import `in`.firm.consultancy.bayaan.cardfit.domain.model.ScanSession
import `in`.firm.consultancy.bayaan.cardfit.domain.task.DocumentEntry
import `in`.firm.consultancy.bayaan.cardfit.domain.task.EntryKind
import `in`.firm.consultancy.bayaan.cardfit.domain.task.Task
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Calendar
import java.util.UUID

sealed interface TaskExportState {
    data object Idle : TaskExportState
    data object Working : TaskExportState
    data class Saved(val files: List<ExportedFile>) : TaskExportState
    data class Failed(val message: String) : TaskExportState
}

/**
 * Drives task mode (CLAUDE.md Phase 14): the list of saved tasks, the currently open task, adding
 * document/photo entries (reusing the scan and photo flows), per-entry editing/reorder/delete, and
 * the individual/combined exports. All state is persisted via [AndroidTaskStore] so tasks survive
 * restarts; deleting a task removes its image files.
 */
class TaskViewModel(
    application: Application,
    // Keeps the open set's id across process death, so its screen reopens on the same set.
    private val savedState: SavedStateHandle,
) : AndroidViewModel(application) {

    private val store = AndroidTaskStore(application)
    private val exportSettings: ExportSettingsStore = AndroidExportSettingsStore(application)
    private val ocr = MlKitOcr(application)
    private val exporter = TaskExporter(application, store, AndroidFileSaver(application), ::now)

    private val _tasks = MutableStateFlow<List<Task>>(emptyList())
    val tasks: StateFlow<List<Task>> = _tasks.asStateFlow()

    private val _currentTaskId = MutableStateFlow(savedState.get<String>(KEY_CURRENT_TASK))
    val currentTaskId: StateFlow<String?> = _currentTaskId.asStateFlow()

    private val _exportState = MutableStateFlow<TaskExportState>(TaskExportState.Idle)
    val exportState: StateFlow<TaskExportState> = _exportState.asStateFlow()

    private val _pendingShare = MutableStateFlow<List<ShareItem>?>(null)
    val pendingShare: StateFlow<List<ShareItem>?> = _pendingShare.asStateFlow()

    init {
        refresh()
    }

    fun current(): Task? = _tasks.value.find { it.id == _currentTaskId.value }

    fun refresh() {
        viewModelScope.launch { _tasks.value = store.loadAll() }
    }

    fun openTask(id: String) = setCurrent(id)

    private fun setCurrent(id: String?) {
        _currentTaskId.value = id
        savedState[KEY_CURRENT_TASK] = id
    }

    /** File URI of an entry's front image (for thumbnails), or null if it has no image yet. */
    fun entryThumbUri(entry: DocumentEntry): String? {
        val taskId = _currentTaskId.value ?: return null
        val front = entry.frontImage ?: return null
        return store.imageUri(taskId, front)
    }

    /** Create a new task, persist it, open it, and return its id. */
    fun createTask(name: String, onCreated: (String) -> Unit) {
        val task = Task(id = UUID.randomUUID().toString(), name = name.trim(), createdAt = System.currentTimeMillis())
        viewModelScope.launch {
            try {
                store.save(task)
            } catch (e: IOException) {
                _exportState.value = TaskExportState.Failed(SAVE_FAILED)
                return@launch
            }
            _tasks.value = listOf(task) + _tasks.value
            setCurrent(task.id)
            onCreated(task.id)
        }
    }

    fun renameTask(name: String) = updateCurrent { it.copy(name = name) }

    fun setDefaultMaxKb(kb: Int?) = updateCurrent { it.copy(defaultMaxFileSizeKb = kb) }

    fun deleteTask(id: String) {
        viewModelScope.launch {
            store.delete(id)
            if (_currentTaskId.value == id) setCurrent(null)
            _tasks.value = _tasks.value.filterNot { it.id == id }
        }
    }

    /**
     * Add a scanned document to the current task as the user left it: its images with any page edits
     * applied, its receipt width, the corner trim remembered for its card type, and an OCR-suggested
     * person name.
     *
     * Returns false, leaving the task unchanged, if anything couldn't be read or saved. The caller
     * must then keep the scan so the user can try again.
     */
    suspend fun addDocumentEntry(session: ScanSession, sizeOverride: SizeOverride): Boolean {
        val task = current() ?: return false
        val scan = session.firstScan ?: return false
        val entryId = shortId()
        val frontName = "$entryId-front.jpg"
        val backName = session.back?.let { "$entryId-back.jpg" }
        var added = false
        try {
            val frontDims = store.importImage(task.id, scan.side.imageUri, frontName, scan.edit) ?: return false
            val backDims = if (session.back != null && backName != null) {
                store.importImage(task.id, session.back.imageUri, backName) ?: return false
            } else {
                null
            }
            val entry = DocumentEntry(
                id = entryId,
                personName = suggestName(session.cardType, store.imageUri(task.id, frontName)),
                kind = EntryKind.DOCUMENT,
                cardType = session.cardType,
                frontImage = frontName,
                frontWidthPx = frontDims.first,
                frontHeightPx = frontDims.second,
                backImage = backName,
                backWidthPx = backDims?.first ?: 0,
                backHeightPx = backDims?.second ?: 0,
                customWidthMm = session.customWidthMm,
                customHeightMm = session.customHeightMm,
                sizeOverride = sizeOverride,
                receiptWidthMm = scan.widthMm,
                roundCorners = exportSettings.cardSettings(session.cardType).first()?.roundCorners,
            )
            // Saved before it's shown, so a failed save can't leave an entry that later disappears.
            val updated = (_tasks.value.find { it.id == task.id } ?: return false).withEntry(entry)
            store.save(updated)
            _tasks.value = _tasks.value.map { if (it.id == updated.id) updated else it }
            added = true
        } catch (e: IOException) {
            // Unreadable scan or no free space: reported by the false result.
        } catch (e: OutOfMemoryError) {
            // Not enough memory to apply the edits: reported by the false result.
        } finally {
            // Also runs when cancelled (e.g. on rotation), so no unused ID images are left behind.
            if (!added) {
                withContext(NonCancellable) { store.deleteImages(task.id, listOfNotNull(frontName, backName)) }
            }
        }
        return added
    }

    /** The name OCR finds on a card, or blank. A failed suggestion never blocks adding the document. */
    private suspend fun suggestName(cardType: CardType, imageUri: String): String = try {
        NameParser.parse(cardType, ocr.recognize(imageUri)).orEmpty().trim()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ""
    }

    /**
     * Add an edited Phase 13 photo to the current task at the given physical size. Returns false,
     * leaving the task unchanged, if it couldn't be read or saved (the caller keeps the photo).
     */
    suspend fun addPhotoEntry(editedUri: String, widthMm: Double, heightMm: Double): Boolean {
        val task = current() ?: return false
        val entryId = shortId()
        val name = "$entryId-photo.jpg"
        var added = false
        try {
            val dims = store.importImage(task.id, editedUri, name) ?: return false
            val entry = DocumentEntry(
                id = entryId,
                personName = "",
                kind = EntryKind.PHOTO,
                frontImage = name,
                frontWidthPx = dims.first,
                frontHeightPx = dims.second,
                photoWidthMm = widthMm,
                photoHeightMm = heightMm,
            )
            val updated = (_tasks.value.find { it.id == task.id } ?: return false).withEntry(entry)
            store.save(updated)
            _tasks.value = _tasks.value.map { if (it.id == updated.id) updated else it }
            added = true
        } catch (e: IOException) {
            // No free space or an unreadable photo: reported by the false result.
        } finally {
            if (!added) withContext(NonCancellable) { store.deleteImages(task.id, listOf(name)) }
        }
        return added
    }

    fun renameEntry(entryId: String, name: String) =
        updateCurrent { task -> task.mapEntry(entryId) { it.copy(personName = name) } }

    fun setEntryMaxKb(entryId: String, kb: Int?) =
        updateCurrent { task -> task.mapEntry(entryId) { it.copy(maxFileSizeKbOverride = kb) } }

    fun deleteEntry(entryId: String) {
        val task = current() ?: return
        val entry = task.documents.find { it.id == entryId } ?: return
        val updated = task.copy(documents = task.documents.filterNot { it.id == entryId })
        _tasks.value = _tasks.value.map { if (it.id == updated.id) updated else it }
        viewModelScope.launch {
            // Saved first: if the save fails, the entry's images are still there for the old task.json.
            if (save(updated)) store.deleteImages(task.id, entry.imageFiles())
        }
    }

    fun moveEntry(entryId: String, delta: Int) = updateCurrent { task ->
        val list = task.documents.toMutableList()
        val i = list.indexOfFirst { it.id == entryId }
        val j = i + delta
        if (i < 0 || j < 0 || j >= list.size) return@updateCurrent task
        list.add(j, list.removeAt(i))
        task.copy(documents = list)
    }

    // --- export ---

    fun exportIndividual() = runExport { task -> _exportState.value = TaskExportState.Saved(exporter.saveIndividual(task)) }

    fun exportCombined(mode: OutputMode) = runExport { task ->
        _exportState.value = TaskExportState.Saved(listOf(exporter.saveCombined(task, mode)))
    }

    fun shareIndividual() = runShare { task -> exporter.shareIndividual(task) }
    fun shareCombined(mode: OutputMode) = runShare { task -> listOf(exporter.shareCombined(task, mode)) }

    fun shareHandled() { _pendingShare.value = null }
    fun clearExportResult() { _exportState.value = TaskExportState.Idle }

    private fun runExport(block: suspend (Task) -> Unit) {
        val task = current() ?: return
        if (task.documents.none { it.frontImage != null }) {
            _exportState.value = TaskExportState.Failed("Add at least one document first.")
            return
        }
        viewModelScope.launch {
            _exportState.value = TaskExportState.Working
            try {
                block(task)
            } catch (e: Exception) {
                _exportState.value = TaskExportState.Failed(e.message ?: "Couldn't export the task.")
            }
        }
    }

    private fun runShare(block: suspend (Task) -> List<ShareItem>) {
        val task = current() ?: return
        if (task.documents.none { it.frontImage != null }) {
            _exportState.value = TaskExportState.Failed("Add at least one document first.")
            return
        }
        viewModelScope.launch {
            _exportState.value = TaskExportState.Working
            try {
                _pendingShare.value = block(task)
                _exportState.value = TaskExportState.Idle
            } catch (e: Exception) {
                _exportState.value = TaskExportState.Failed(e.message ?: "Couldn't prepare the task to share.")
            }
        }
    }

    private fun updateCurrent(transform: (Task) -> Task) {
        val task = current() ?: return
        persist(transform(task))
    }

    /** Replace the task in memory and persist it to disk. */
    private fun persist(task: Task) {
        _tasks.value = _tasks.value.map { if (it.id == task.id) task else it }
        viewModelScope.launch { save(task) }
    }

    /** Save [task]; on failure say so on the set's screen (the previous file is kept). */
    private suspend fun save(task: Task): Boolean = try {
        store.save(task)
        true
    } catch (e: IOException) {
        _exportState.value = TaskExportState.Failed(SAVE_FAILED)
        false
    }

    override fun onCleared() {
        ocr.close()
    }

    private fun now(): FileTimestamp {
        val c = Calendar.getInstance()
        return FileTimestamp(
            year = c.get(Calendar.YEAR),
            month = c.get(Calendar.MONTH) + 1,
            day = c.get(Calendar.DAY_OF_MONTH),
            hour = c.get(Calendar.HOUR_OF_DAY),
            minute = c.get(Calendar.MINUTE),
            second = c.get(Calendar.SECOND),
        )
    }

    private fun shortId(): String = UUID.randomUUID().toString().take(8)

    private companion object {
        const val KEY_CURRENT_TASK = "current_task_id"
        const val SAVE_FAILED = "Couldn't save the set. Check your free space and try again."
    }
}

private fun Task.withEntry(entry: DocumentEntry): Task = copy(documents = documents + entry)

private fun Task.mapEntry(entryId: String, transform: (DocumentEntry) -> DocumentEntry): Task =
    copy(documents = documents.map { if (it.id == entryId) transform(it) else it })
