package `in`.firm.consultancy.bayaan.cardfit.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import java.io.IOException

/**
 * The single process-wide DataStore for CardFit preferences. Shared by [AndroidPrefs] and
 * [AndroidExportSettingsStore] — `preferencesDataStore` requires exactly one delegate per file name,
 * so every consumer must go through this property.
 */
internal val Context.cardFitDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "cardfit_prefs",
    // A damaged file (cut off by a full disk or a crash mid-write) falls back to the defaults
    // instead of failing every launch until the user clears the app's storage.
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * The stored preferences, read safely: a read error (storage being cleared, a full or failing disk)
 * gives the defaults instead of crashing the screen that collects it. Readers use this, not `.data`.
 */
internal val Context.cardFitPrefsData: Flow<Preferences>
    get() = cardFitDataStore.data.catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
