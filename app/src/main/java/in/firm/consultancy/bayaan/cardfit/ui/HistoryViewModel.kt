package `in`.firm.consultancy.bayaan.cardfit.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import `in`.firm.consultancy.bayaan.cardfit.data.AndroidPrefs
import `in`.firm.consultancy.bayaan.cardfit.data.history.AndroidHistoryStore
import `in`.firm.consultancy.bayaan.cardfit.domain.history.HistoryItem
import `in`.firm.consultancy.bayaan.cardfit.domain.history.HistoryRetention
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * History (Phase 15): the list of recent documents and photos, and the actions on it. Reopening an
 * item is done by the navigation graph, which hands it to the document or photo flow.
 */
class HistoryViewModel(application: Application) : AndroidViewModel(application) {

    private val store = AndroidHistoryStore.get(application)

    /** Whether History is on (About > Keep history). Home hides Recent when it's off. */
    val historyEnabled: StateFlow<Boolean> = AndroidPrefs(application).prefs
        .map { it.historyEnabled }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    /** The keep period in days, or null when automatic deletion is off (About > History). */
    val retentionDays: StateFlow<Int?> = AndroidPrefs(application).prefs
        .map { HistoryRetention.days(it.historyAutoDelete, it.historyKeepPeriod) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HistoryRetention.DAYS)

    private val _items = MutableStateFlow<List<HistoryItem>>(emptyList())
    /** Every item, most recently used first. */
    val items: StateFlow<List<HistoryItem>> = _items.asStateFlow()

    /** Reload from disk; also deletes anything that has passed its keep period. */
    fun refresh() {
        viewModelScope.launch {
            store.purgeExpired()
            _items.value = store.loadAll()
        }
    }

    fun thumbnailUri(item: HistoryItem): String? = item.thumbnail?.let { store.imageUri(item.id, it) }

    fun imageUri(item: HistoryItem, file: String): String = store.imageUri(item.id, file)

    fun setPinned(item: HistoryItem, pinned: Boolean) = change { store.setPinned(item.id, pinned) }

    fun delete(item: HistoryItem) = change { store.delete(item.id) }

    fun clear() = change { store.clear() }

    /**
     * Get an item ready to reopen: check its images are all there and restart its keep period. Returns the
     * updated item, or null if it can't be reopened (the caller says so and offers to delete it).
     */
    suspend fun prepareToOpen(item: HistoryItem): HistoryItem? {
        if (!store.isComplete(item)) return null
        val touched = store.touch(item.id) ?: return null
        _items.value = store.loadAll()
        return touched
    }

    private fun change(block: suspend () -> Unit) {
        viewModelScope.launch {
            block()
            _items.value = store.loadAll()
        }
    }
}
