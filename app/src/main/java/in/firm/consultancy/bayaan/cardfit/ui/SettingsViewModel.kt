package `in`.firm.consultancy.bayaan.cardfit.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import `in`.firm.consultancy.bayaan.cardfit.data.AndroidPrefs
import `in`.firm.consultancy.bayaan.cardfit.data.history.AndroidHistoryStore
import `in`.firm.consultancy.bayaan.cardfit.data.UserPrefs
import `in`.firm.consultancy.bayaan.cardfit.domain.DimensionUnit
import `in`.firm.consultancy.bayaan.cardfit.domain.history.HistoryRetention
import `in`.firm.consultancy.bayaan.cardfit.domain.history.KeepPeriod
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Exposes persisted preferences (DataStore) for the UI: the searchable-PDF toggle, the cm/inch
 * unit shared by every size input and dimension readout, and the History settings.
 */
class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = AndroidPrefs(application)
    private val history = AndroidHistoryStore.get(application)

    /**
     * The saved searchable-PDF choice; null until it has been read. Never seeded with a guess: a
     * screen that copies it must wait for the real value, or it could turn the text layer on when the
     * user turned it off (it's off by default, for privacy).
     */
    val searchableText: StateFlow<Boolean?> = prefs.prefs
        .map<UserPrefs, Boolean?> { it.searchableText }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Seeded with the same default as [UserPrefs.unit] so the first frame doesn't show a stale unit. */
    val unit: StateFlow<DimensionUnit> = prefs.prefs
        .map { it.unit }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DimensionUnit.CM)

    val historyEnabled: StateFlow<Boolean> = prefs.prefs
        .map { it.historyEnabled }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    /** Whether History deletes items unused for [keepPeriod] (About > History). */
    val autoDelete: StateFlow<Boolean> = prefs.prefs
        .map { it.historyAutoDelete }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val keepPeriod: StateFlow<KeepPeriod> = prefs.prefs
        .map { it.historyKeepPeriod }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), KeepPeriod.DEFAULT)

    /**
     * How many History items would be deleted at once if automatic deletion were [autoDelete] with
     * [period], so the screen can ask before deleting anything.
     */
    suspend fun countDeletedBy(autoDelete: Boolean, period: KeepPeriod): Int =
        history.countExpired(HistoryRetention.days(autoDelete, period))

    /** Save the History deletion settings, then delete anything already past the new period. */
    fun setRetention(autoDelete: Boolean, period: KeepPeriod) {
        viewModelScope.launch {
            prefs.update { it.copy(historyAutoDelete = autoDelete, historyKeepPeriod = period) }
            history.purgeExpired()
        }
    }

    /** Turning History off also deletes everything it holds, so nothing is kept that isn't shown. */
    fun setHistoryEnabled(value: Boolean) {
        viewModelScope.launch {
            prefs.update { it.copy(historyEnabled = value) }
            if (!value) history.clear()
        }
    }

    fun setSearchableText(value: Boolean) {
        viewModelScope.launch {
            prefs.update { it.copy(searchableText = value) }
        }
    }

    fun setUnit(value: DimensionUnit) {
        viewModelScope.launch {
            prefs.update { it.copy(unit = value) }
        }
    }
}
