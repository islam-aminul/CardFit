package `in`.firm.consultancy.bayaan.cardfit.ui

import androidx.core.os.bundleOf
import androidx.lifecycle.SavedStateHandle
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json

/**
 * Keeps a flow's work in progress across process death (CLAUDE.md section 12): Android may stop the
 * app while it is in the background (for example while the scanner or camera is open), and brings the
 * user back to the same screen. The state is written as JSON into the saved instance state only when
 * Android asks for it, so ordinary state changes cost nothing. It holds what the state already holds:
 * names, settings and private image URIs; never ID numbers.
 */
private val draftJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = false
}

private const val JSON_KEY = "json"

/** The value saved under [key] before the process was stopped, or null (fresh start or unreadable). */
internal fun <T> SavedStateHandle.restoreDraft(key: String, serializer: KSerializer<T>): T? {
    val json = get<android.os.Bundle>(key)?.getString(JSON_KEY) ?: return null
    return runCatching { draftJson.decodeFromString(serializer, json) }.getOrNull()
}

/** Save [current] under [key] whenever Android saves the instance state. */
internal fun <T> SavedStateHandle.saveDraft(key: String, serializer: KSerializer<T>, current: () -> T) {
    setSavedStateProvider(key) { bundleOf(JSON_KEY to draftJson.encodeToString(serializer, current())) }
}
