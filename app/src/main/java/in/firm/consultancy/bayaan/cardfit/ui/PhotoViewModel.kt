package `in`.firm.consultancy.bayaan.cardfit.ui

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import `in`.firm.consultancy.bayaan.cardfit.data.AndroidExportSettingsStore
import `in`.firm.consultancy.bayaan.cardfit.data.AndroidFileSaver
import `in`.firm.consultancy.bayaan.cardfit.data.AndroidPrefs
import `in`.firm.consultancy.bayaan.cardfit.data.ExportSettingsStore
import `in`.firm.consultancy.bayaan.cardfit.data.ScratchFiles
import `in`.firm.consultancy.bayaan.cardfit.data.export.ExportedFile
import `in`.firm.consultancy.bayaan.cardfit.data.export.ShareItem
import `in`.firm.consultancy.bayaan.cardfit.data.history.AndroidHistoryStore
import `in`.firm.consultancy.bayaan.cardfit.data.photo.AndroidPhotoProcessor
import `in`.firm.consultancy.bayaan.cardfit.data.photo.MlKitBackgroundSegmenter
import `in`.firm.consultancy.bayaan.cardfit.data.photo.PhotoExporter
import `in`.firm.consultancy.bayaan.cardfit.data.render.decodeSampledBitmap
import `in`.firm.consultancy.bayaan.cardfit.domain.CopiesResult
import `in`.firm.consultancy.bayaan.cardfit.domain.CropFraction
import `in`.firm.consultancy.bayaan.cardfit.domain.CropRect
import `in`.firm.consultancy.bayaan.cardfit.domain.Defaults
import `in`.firm.consultancy.bayaan.cardfit.domain.FileTimestamp
import `in`.firm.consultancy.bayaan.cardfit.domain.PhotoEditParams
import `in`.firm.consultancy.bayaan.cardfit.domain.PhotoExportSettings
import `in`.firm.consultancy.bayaan.cardfit.domain.PhotoGrid
import `in`.firm.consultancy.bayaan.cardfit.domain.PhotoPaper
import `in`.firm.consultancy.bayaan.cardfit.domain.PhotoSize
import `in`.firm.consultancy.bayaan.cardfit.domain.ResolvedPhotoSize
import `in`.firm.consultancy.bayaan.cardfit.domain.gridLayout
import `in`.firm.consultancy.bayaan.cardfit.domain.history.HistoryItem
import `in`.firm.consultancy.bayaan.cardfit.domain.history.PhotoRecord
import `in`.firm.consultancy.bayaan.cardfit.domain.model.OutputMode
import `in`.firm.consultancy.bayaan.cardfit.domain.resolveCopies
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlinx.serialization.Serializable
import java.util.Calendar

/** A crop rectangle in fractions of the (rotated) source, 0..1. Null = full frame (free, no crop). */
@Serializable
data class NormCrop(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

/**
 * UI state for the Phase 13 photo flow: source image, non-destructive edit params, the selected
 * size, and the upload/print export settings. The original image URI is never overwritten — every
 * preview/export re-derives from it, so edits are always revertible.
 */
@Serializable
data class PhotoState(
    val sourceUri: String? = null,
    val sourceWidthPx: Int = 0,
    val sourceHeightPx: Int = 0,
    // Edit params (crop held separately as a normalized rect for the overlay).
    val rotationDegrees: Int = 0,
    val cropNorm: NormCrop? = null,
    val aspectLocked: Boolean = false,
    val brightnessPercent: Int = 0,
    val contrastPercent: Int = 0,
    val saturationPercent: Int = 0,
    val autoEnhance: Boolean = false,
    val removeBackground: Boolean = false,
    // Size + export.
    val size: PhotoSize = PhotoSize.PASSPORT_INDIA,
    val customWidthMm: Double? = null,
    val customHeightMm: Double? = null,
    val name: String = "",
    val modes: Set<OutputMode> = emptySet(),
    val uploadDpi: Int = 300,
    val uploadMaxKb: Int? = null,
    val printPaper: PhotoPaper = PhotoPaper.A4,
    val requestedCopies: Int = 4,
    val cutMarks: Boolean = true,
    // The History item this photo was reopened from or last recorded as (null = not yet in History).
    val historyId: String? = null,
) {
    val resolvedSize: ResolvedPhotoSize?
        get() = runCatching { ResolvedPhotoSize.of(size, customWidthMm, customHeightMm) }.getOrNull()

    /** Displayed aspect (w/h) of the rotated source, for sizing the crop-overlay container. */
    fun previewAspect(): Float {
        if (sourceWidthPx <= 0 || sourceHeightPx <= 0) return 1f
        val swap = rotationDegrees % 180 != 0
        val w = if (swap) sourceHeightPx else sourceWidthPx
        val h = if (swap) sourceWidthPx else sourceHeightPx
        return w.toFloat() / h.toFloat()
    }

    /** Build the pure edit params; rotation/crop applied first, then colour/segmentation. The crop is
     *  carried as fractions of the rotated frame (resolution-independent) so it lands correctly on the
     *  export bitmap regardless of decode downsampling. */
    fun editParams(): PhotoEditParams = PhotoEditParams(
        rotationDegrees = rotationDegrees,
        cropNorm = cropNorm?.let { CropFraction(it.left, it.top, it.right, it.bottom) },
        brightnessPercent = brightnessPercent,
        contrastPercent = contrastPercent,
        saturationPercent = saturationPercent,
        autoEnhance = autoEnhance,
        removeBackground = removeBackground,
    )

    /** Convert the normalized crop to pixels in the rotated source's space. Retained for reference/tests. */
    fun cropPx(): CropRect? {
        val c = cropNorm ?: return null
        if (sourceWidthPx <= 0 || sourceHeightPx <= 0) return null
        val swap = rotationDegrees % 180 != 0
        val rW = if (swap) sourceHeightPx else sourceWidthPx
        val rH = if (swap) sourceWidthPx else sourceHeightPx
        val x = (c.left * rW).toInt().coerceIn(0, rW - 1)
        val y = (c.top * rH).toInt().coerceIn(0, rH - 1)
        val w = (c.width * rW).toInt().coerceIn(1, rW - x)
        val h = (c.height * rH).toInt().coerceIn(1, rH - y)
        return CropRect(x, y, w, h)
    }

    fun grid(): PhotoGrid? {
        val s = resolvedSize ?: return null
        return gridLayout(
            s.widthMm,
            s.heightMm,
            printPaper.widthMm,
            printPaper.heightMm,
            marginMm = Defaults.PHOTO_PRINT_MARGIN_MM,
        )
    }

    fun copies(): CopiesResult? {
        val g = grid() ?: return null
        return resolveCopies(requestedCopies, g, printPaper.label)
    }
}

sealed interface PhotoExportState {
    data object Idle : PhotoExportState
    data object Working : PhotoExportState
    data class Saved(val files: List<ExportedFile>) : PhotoExportState
    data class Failed(val message: String) : PhotoExportState
}

/**
 * Drives the photo flow: source selection, live edit preview (including opt-in background removal),
 * and upload/print export from a single edited image. The Android-backed processor/segmenter/exporter
 * live here so the rest of the UI stays declarative.
 */
class PhotoViewModel(
    application: Application,
    // Keeps the photo and its edits across process death (the camera can push the app out of memory).
    private val savedState: SavedStateHandle,
) : AndroidViewModel(application) {

    private val segmenter = MlKitBackgroundSegmenter()
    private val processor = AndroidPhotoProcessor(application, segmenter)
    private val exporter = PhotoExporter(application, AndroidFileSaver(application), ::now)
    private val exportSettings: ExportSettingsStore = AndroidExportSettingsStore(application)
    private val prefs = AndroidPrefs(application)
    private val history = AndroidHistoryStore.get(application)

    // The photo size whose persisted export settings have been applied (seed-once per size; saves
    // are gated on it so the defaults never race the seed and wipe a stored blob).
    private var settingsSeededFor: PhotoSize? = null

    private val _state = MutableStateFlow(PhotoState())
    val state: StateFlow<PhotoState> = _state.asStateFlow()

    /** Edited preview bitmap (after all edits) and the untouched original, for before/after. */
    private val _preview = MutableStateFlow<Bitmap?>(null)
    val preview: StateFlow<Bitmap?> = _preview.asStateFlow()

    private val _original = MutableStateFlow<Bitmap?>(null)
    val original: StateFlow<Bitmap?> = _original.asStateFlow()

    /** The initial photo with rotation applied but no other edits — shown while "Compare" is held. */
    private val _comparePreview = MutableStateFlow<Bitmap?>(null)
    val comparePreview: StateFlow<Bitmap?> = _comparePreview.asStateFlow()

    private val _previewBusy = MutableStateFlow(false)
    val previewBusy: StateFlow<Boolean> = _previewBusy.asStateFlow()

    private val _exportState = MutableStateFlow<PhotoExportState>(PhotoExportState.Idle)
    val exportState: StateFlow<PhotoExportState> = _exportState.asStateFlow()

    private val _pendingShare = MutableStateFlow<List<ShareItem>?>(null)
    val pendingShare: StateFlow<List<ShareItem>?> = _pendingShare.asStateFlow()

    private var previewJob: Job? = null

    init {
        savedState.restoreDraft(KEY_STATE, PhotoState.serializer())?.let { restored ->
            // Its settings were already applied before the app was stopped.
            settingsSeededFor = restored.size
            _state.value = restored
            restored.sourceUri?.let { uri ->
                viewModelScope.launch {
                    loadOriginal(uri)
                    refreshPreview()
                    refreshComparePreview()
                }
            }
        }
        savedState.saveDraft(KEY_STATE, PhotoState.serializer()) { _state.value }
    }

    /**
     * Start editing [picked] (from the photo picker or the camera). The flow works on a private copy:
     * the picker's permission ends when the app is stopped, and the camera's file is in the cache.
     */
    fun setSource(picked: String) {
        viewModelScope.launch {
            val uri = keepPrivateCopy(picked)
            val size = processor.sourceSize(uri)
            // The crop frame (pan/zoom) is owned by the edit screen, which pushes the resulting crop
            // via [setCropNorm]; we only record the source + its dimensions here.
            settingsSeededFor = null
            // Prefill the last-used custom mm so the edit screen's Custom dialog opens on them.
            val rememberedCustom = exportSettings.photoSettings(PhotoSize.CUSTOM).first()
            _state.value = PhotoState(
                sourceUri = uri,
                sourceWidthPx = size?.first ?: 0,
                sourceHeightPx = size?.second ?: 0,
                customWidthMm = rememberedCustom?.customWidthMm,
                customHeightMm = rememberedCustom?.customHeightMm,
            )
            seedPhotoSettings(_state.value.size)
            loadOriginal(uri)
            refreshPreview()
            refreshComparePreview()
        }
    }

    /** Copy [uri] into the photo folder; on failure keep using [uri] as it is. */
    private suspend fun keepPrivateCopy(uri: String): String = withContext(Dispatchers.IO) {
        val context = getApplication<Application>()
        val dir = ScratchFiles.photoDir(context).apply { mkdirs() }
        val dest = File(dir, "source-${System.currentTimeMillis()}.jpg")
        val copied = try {
            context.contentResolver.openInputStream(uri.toUri())?.use { input ->
                dest.outputStream().use { input.copyTo(it) }
            } != null
        } catch (e: IOException) {
            false
        } catch (e: SecurityException) {
            false
        }
        if (!copied || dest.length() <= 0L) {
            dest.delete()
            return@withContext uri
        }
        // The camera app's original is no longer needed.
        ScratchFiles.discardCameraCaptures(context)
        Uri.fromFile(dest).toString()
    }

    private suspend fun loadOriginal(uri: String) {
        _original.value?.recycle()
        _original.value = withContext(Dispatchers.IO) {
            decodeSampledBitmap(getApplication(), uri, PREVIEW_MAX_DIM)
        }
    }

    // --- edit mutations ---

    fun rotateClockwise() {
        _state.update { it.copy(rotationDegrees = (it.rotationDegrees + 90) % 360) }
        refreshPreview()
        refreshComparePreview()
    }

    fun setBrightness(v: Int) = mutate { it.copy(brightnessPercent = v) }
    fun setContrast(v: Int) = mutate { it.copy(contrastPercent = v) }
    fun setSaturation(v: Int) = mutate { it.copy(saturationPercent = v) }
    fun setAutoEnhance(v: Boolean) = mutate { it.copy(autoEnhance = v) }
    fun setRemoveBackground(v: Boolean) = mutate { it.copy(removeBackground = v) }

    /** Set the crop (in normalized rotated-source space). The preview shows the full frame, so this
     *  does not re-render the preview — it only records what export should crop to. */
    fun setCropNorm(crop: NormCrop?) = _state.update { it.copy(cropNorm = crop) }

    /** Reset all edits to the untouched original. The crop frame re-centres itself in the UI. */
    fun revertEdits() {
        _state.update {
            it.copy(
                rotationDegrees = 0, cropNorm = null,
                brightnessPercent = 0, contrastPercent = 0, saturationPercent = 0,
                autoEnhance = false, removeBackground = false,
            )
        }
        refreshPreview()
        refreshComparePreview()
    }

    private inline fun mutate(crossinline transform: (PhotoState) -> PhotoState) {
        _state.update(transform)
        refreshPreview()
    }

    /** Re-run the edit pipeline for the live preview, cancelling any in-flight render. */
    private fun refreshPreview() {
        val s = _state.value
        val uri = s.sourceUri ?: return
        previewJob?.cancel()
        previewJob = viewModelScope.launch {
            _previewBusy.value = true
            // The crop is shown as an overlay rectangle, so the preview renders the full (uncropped)
            // frame; the crop is applied only at export time.
            val params = s.editParams().copy(crop = null, cropNorm = null)
            val result = processor.process(uri, params, PREVIEW_MAX_DIM)
            val old = _preview.value
            _preview.value = result
            if (old !== result) old?.recycle()
            _previewBusy.value = false
        }
    }

    /** Render the "before" image: the source with only the current rotation applied (no other edits). */
    private fun refreshComparePreview() {
        val s = _state.value
        val uri = s.sourceUri ?: return
        viewModelScope.launch {
            val params = PhotoEditParams(rotationDegrees = s.rotationDegrees)
            val result = processor.process(uri, params, PREVIEW_MAX_DIM)
            val old = _comparePreview.value
            _comparePreview.value = result
            if (old !== result) old?.recycle()
        }
    }

    // --- size + export config ---

    /** Pick a size; the edit screen re-centres its crop frame to the new aspect (no preview re-render). */
    fun selectSize(size: PhotoSize) {
        _state.update { it.copy(size = size) }
        seedPhotoSettings(size)
    }

    fun setCustomSizeMm(widthMm: Double, heightMm: Double) {
        _state.update {
            it.copy(size = PhotoSize.CUSTOM, customWidthMm = widthMm, customHeightMm = heightMm)
        }
        // Remember the dimensions immediately (merged into the stored blob — the export-settings
        // save below may not run until the CUSTOM seed lands).
        viewModelScope.launch {
            val stored = exportSettings.photoSettings(PhotoSize.CUSTOM).first()
            exportSettings.savePhotoSettings(
                PhotoSize.CUSTOM,
                (stored ?: PhotoExportSettings()).copy(customWidthMm = widthMm, customHeightMm = heightMm),
            )
        }
        seedPhotoSettings(PhotoSize.CUSTOM)
    }

    fun setName(name: String) = _state.update { it.copy(name = name) }
    fun toggleMode(mode: OutputMode) {
        _state.update {
            val modes = if (mode in it.modes) it.modes - mode else it.modes + mode
            it.copy(modes = modes)
        }
        persistPhotoSettings()
    }
    fun setUploadMaxKb(kb: Int?) {
        _state.update { it.copy(uploadMaxKb = kb) }
        persistPhotoSettings()
    }
    fun setPrintPaper(paper: PhotoPaper) {
        _state.update { it.copy(printPaper = paper) }
        persistPhotoSettings()
    }
    fun setRequestedCopies(n: Int) {
        _state.update { it.copy(requestedCopies = n) }
        persistPhotoSettings()
    }
    fun setCutMarks(v: Boolean) {
        _state.update { it.copy(cutMarks = v) }
        persistPhotoSettings()
    }

    /**
     * Apply the persisted export settings for [size] (seed-once per size). A missing blob resets the
     * export fields to their defaults so nothing leaks from the previously selected size. The stale
     * guard skips the update when the user has already switched sizes again mid-load.
     */
    private fun seedPhotoSettings(size: PhotoSize) {
        if (settingsSeededFor == size) return
        viewModelScope.launch {
            val stored = exportSettings.photoSettings(size).first()
            _state.update { cur ->
                if (cur.size != size) return@update cur
                settingsSeededFor = size
                if (stored == null) {
                    cur.copy(
                        modes = emptySet(),
                        uploadMaxKb = null,
                        printPaper = PhotoPaper.A4,
                        requestedCopies = 4,
                        cutMarks = true,
                    )
                } else {
                    cur.copy(
                        modes = stored.modes,
                        uploadMaxKb = stored.uploadMaxKb,
                        printPaper = stored.printPaper,
                        requestedCopies = stored.requestedCopies,
                        cutMarks = stored.cutMarks,
                    )
                }
            }
        }
    }

    /** Persist the current export settings under the current size, once that size has been seeded. */
    private fun persistPhotoSettings() {
        val s = _state.value
        if (settingsSeededFor != s.size) return
        viewModelScope.launch { exportSettings.savePhotoSettings(s.size, s.toPhotoExportSettings()) }
    }

    // --- save / share ---

    fun save() = runExport { editedUri, s, size ->
        val files = mutableListOf<ExportedFile>()
        if (OutputMode.UPLOAD in s.modes) {
            files += exporter.saveUpload(editedUri, size, s.name, s.uploadDpi, s.uploadMaxKb)
        }
        if (OutputMode.PRINT in s.modes) {
            val grid = s.grid()
            val copies = s.copies()
            if (grid != null && copies is CopiesResult.Ok) {
                files += exporter.savePrint(editedUri, size, s.name, grid, copies.finalCount, s.cutMarks)
            }
        }
        recordInHistory(editedUri, s)
        _exportState.value = PhotoExportState.Saved(files)
    }

    fun share() = runExport { editedUri, s, size ->
        val items = mutableListOf<ShareItem>()
        if (OutputMode.UPLOAD in s.modes) {
            items += exporter.shareUpload(editedUri, size, s.name, s.uploadDpi, s.uploadMaxKb)
        }
        if (OutputMode.PRINT in s.modes) {
            val grid = s.grid()
            val copies = s.copies()
            if (grid != null && copies is CopiesResult.Ok) {
                items += exporter.sharePrint(editedUri, size, s.name, grid, copies.finalCount, s.cutMarks)
            }
        }
        recordInHistory(editedUri, s)
        _pendingShare.value = items
        _exportState.value = PhotoExportState.Idle
    }

    private fun runExport(block: suspend (editedUri: String, state: PhotoState, size: ResolvedPhotoSize) -> Unit) {
        val s = _state.value
        val uri = s.sourceUri ?: return
        val size = s.resolvedSize ?: return
        if (s.modes.isEmpty()) return
        viewModelScope.launch {
            _exportState.value = PhotoExportState.Working
            try {
                // Process once at full resolution, persist, then export both selected modes from it.
                val edited = processor.process(uri, s.editParams(), EXPORT_MAX_DIM)
                    ?: error("Could not process the photo.")
                val editedUri = exporter.persistEdited(edited)
                edited.recycle()
                block(editedUri, s, size)
            } catch (e: Exception) {
                _exportState.value = PhotoExportState.Failed(e.message ?: "Couldn't export the photo.")
            }
        }
    }

    /**
     * Record this export in History (when it's on), keeping the original image and the edits so the
     * photo can be changed later. A History failure never fails the export.
     */
    private suspend fun recordInHistory(editedUri: String, s: PhotoState) {
        val source = s.sourceUri ?: return
        if (!prefs.prefs.first().historyEnabled) return
        val item = try {
            history.recordPhoto(
                existingId = s.historyId,
                sourceUri = source,
                edit = s.editParams(),
                size = s.size,
                customWidthMm = s.customWidthMm,
                customHeightMm = s.customHeightMm,
                settings = s.toPhotoExportSettings(),
                name = s.name,
                editedUri = editedUri,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        }
        _state.update { it.copy(historyId = item.id) }
    }

    /**
     * Reopen a photo from History with its edits, size and export settings. Suspends until the state
     * is ready: the crop frame reads the saved crop only when it first appears. Returns false if the
     * image can't be read.
     */
    suspend fun restoreFromHistory(item: HistoryItem, sourceUri: String): Boolean {
        val record = item.photo ?: return false
        val dims = processor.sourceSize(sourceUri) ?: return false
        previewJob?.cancel()
        // Seeded already: the saved settings must win over the size's remembered defaults.
        settingsSeededFor = record.size
        _state.value = photoStateFromHistory(record, item.name, item.id, sourceUri, dims.first, dims.second)
        _exportState.value = PhotoExportState.Idle
        _pendingShare.value = null
        loadOriginal(sourceUri)
        refreshPreview()
        refreshComparePreview()
        return true
    }

    /**
     * Process the current source at full resolution, persist the edited image, and return its URI —
     * used by task mode to capture this photo as a task entry. Returns null if there's nothing to do.
     */
    suspend fun produceEditedImage(): String? {
        val s = _state.value
        val uri = s.sourceUri ?: return null
        val edited = processor.process(uri, s.editParams(), EXPORT_MAX_DIM) ?: return null
        val out = exporter.persistEdited(edited)
        edited.recycle()
        return out
    }

    fun shareHandled() { _pendingShare.value = null }
    fun clearExportResult() { _exportState.value = PhotoExportState.Idle }

    /** Clear everything for a fresh photo and delete cached edited images. */
    fun reset() {
        settingsSeededFor = null
        previewJob?.cancel()
        _preview.value?.recycle(); _preview.value = null
        _original.value?.recycle(); _original.value = null
        _comparePreview.value?.recycle(); _comparePreview.value = null
        _state.value = PhotoState()
        _exportState.value = PhotoExportState.Idle
        _pendingShare.value = null
        viewModelScope.launch(Dispatchers.IO) { ScratchFiles.discardPhotoWork(getApplication()) }
    }

    override fun onCleared() {
        previewJob?.cancel()
        _preview.value?.recycle()
        _original.value?.recycle()
        _comparePreview.value?.recycle()
        segmenter.close()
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

    private companion object {
        const val KEY_STATE = "photo_draft"
        const val PREVIEW_MAX_DIM = 1200
        const val EXPORT_MAX_DIM = 2400
    }
}

/** The photo state a History [record] reopens to (pure, so it is JVM-testable). */
fun photoStateFromHistory(
    record: PhotoRecord,
    name: String,
    historyId: String,
    sourceUri: String,
    widthPx: Int,
    heightPx: Int,
): PhotoState = PhotoState(
    sourceUri = sourceUri,
    sourceWidthPx = widthPx,
    sourceHeightPx = heightPx,
    rotationDegrees = record.edit.rotationDegrees,
    cropNorm = record.edit.cropNorm?.let { NormCrop(it.left, it.top, it.right, it.bottom) },
    brightnessPercent = record.edit.brightnessPercent,
    contrastPercent = record.edit.contrastPercent,
    saturationPercent = record.edit.saturationPercent,
    autoEnhance = record.edit.autoEnhance,
    removeBackground = record.edit.removeBackground,
    size = record.size,
    customWidthMm = record.customWidthMm,
    customHeightMm = record.customHeightMm,
    name = name,
    modes = record.settings.modes,
    uploadMaxKb = record.settings.uploadMaxKb,
    printPaper = record.settings.printPaper,
    requestedCopies = record.settings.requestedCopies,
    cutMarks = record.settings.cutMarks,
    historyId = historyId,
)

/** Snapshot of the photo export settings as this size's persistable blob. */
fun PhotoState.toPhotoExportSettings(): PhotoExportSettings = PhotoExportSettings(
    modes = modes,
    uploadMaxKb = uploadMaxKb,
    printPaper = printPaper,
    requestedCopies = requestedCopies,
    cutMarks = cutMarks,
    customWidthMm = customWidthMm,
    customHeightMm = customHeightMm,
)
