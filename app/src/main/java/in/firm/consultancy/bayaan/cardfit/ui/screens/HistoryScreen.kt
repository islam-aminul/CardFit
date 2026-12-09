package `in`.firm.consultancy.bayaan.cardfit.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import `in`.firm.consultancy.bayaan.cardfit.domain.history.HistoryItem
import `in`.firm.consultancy.bayaan.cardfit.domain.history.HistoryKind
import `in`.firm.consultancy.bayaan.cardfit.domain.history.filterHistory
import `in`.firm.consultancy.bayaan.cardfit.ui.HistoryViewModel
import `in`.firm.consultancy.bayaan.cardfit.ui.SettingsViewModel
import `in`.firm.consultancy.bayaan.cardfit.ui.components.BayaanCard
import `in`.firm.consultancy.bayaan.cardfit.ui.components.BayaanTextField
import `in`.firm.consultancy.bayaan.cardfit.ui.components.GhostButton
import `in`.firm.consultancy.bayaan.cardfit.ui.components.GhostButtonSmall
import `in`.firm.consultancy.bayaan.cardfit.ui.components.HelpText
import `in`.firm.consultancy.bayaan.cardfit.ui.components.HistoryRow
import `in`.firm.consultancy.bayaan.cardfit.ui.components.PrimaryButton
import `in`.firm.consultancy.bayaan.cardfit.ui.components.ScreenScaffold
import `in`.firm.consultancy.bayaan.cardfit.ui.components.SelectableCard
import `in`.firm.consultancy.bayaan.cardfit.ui.theme.Ink
import `in`.firm.consultancy.bayaan.cardfit.ui.theme.TextHeading
import kotlinx.coroutines.launch

/**
 * History (Phase 15): documents and photos exported recently, kept on the phone so they can be
 * reopened, changed and exported again. Items unused for the chosen keep period are deleted unless
 * pinned (About > History; automatic deletion can be turned off).
 * [onOpen] reopens an item in its flow and returns false if it can't (its images are missing).
 */
@Composable
fun HistoryScreen(
    viewModel: HistoryViewModel,
    onOpen: suspend (HistoryItem) -> Boolean,
    onOpenSets: () -> Unit,
    onBack: () -> Unit,
    settingsViewModel: SettingsViewModel = viewModel(),
) {
    val items by viewModel.items.collectAsStateWithLifecycle()
    val enabled by settingsViewModel.historyEnabled.collectAsStateWithLifecycle()
    val retentionDays by viewModel.retentionDays.collectAsStateWithLifecycle()
    val keepPeriod by settingsViewModel.keepPeriod.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }
    var kind by rememberSaveable { mutableStateOf<HistoryKind?>(null) }
    var pendingDelete by remember { mutableStateOf<HistoryItem?>(null) }
    var broken by remember { mutableStateOf<HistoryItem?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var opening by remember { mutableStateOf(false) }
    val now = remember(items) { System.currentTimeMillis() }

    LaunchedEffect(Unit) { viewModel.refresh() }

    ScreenScaffold(title = "History", onBack = onBack) {
        if (!enabled) {
            BayaanCard(modifier = Modifier.fillMaxWidth()) {
                Text("History is off. Exports aren't kept, and nothing is stored for later.", color = Ink)
            }
            PrimaryButton(onClick = { settingsViewModel.setHistoryEnabled(true) }, modifier = Modifier.fillMaxWidth()) {
                Text("Turn on History")
            }
            return@ScreenScaffold
        }

        HelpText(
            "Documents and photos you've exported, kept privately on this phone so you can change them " +
                "and export again. " +
                if (retentionDays != null) {
                    "Anything you don't use for ${keepPeriod.label} is deleted automatically, unless you " +
                        "pin it. Change this in About."
                } else {
                    "Nothing is deleted automatically; change this in About."
                },
        )

        BayaanTextField(
            value = query,
            onValueChange = { query = it },
            label = "Search by name",
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            SelectableCard(label = "All", selected = kind == null, onClick = { kind = null })
            SelectableCard(label = "Documents", selected = kind == HistoryKind.DOCUMENT, onClick = { kind = HistoryKind.DOCUMENT })
            SelectableCard(label = "Photos", selected = kind == HistoryKind.PHOTO, onClick = { kind = HistoryKind.PHOTO })
        }

        val shown = filterHistory(items, kind, query)
        when {
            items.isEmpty() -> HelpText("Nothing here yet. Documents and photos appear after you export them.")
            shown.isEmpty() -> HelpText("Nothing matches.")
        }
        shown.forEach { item ->
            HistoryRow(
                item = item,
                thumbnailUri = viewModel.thumbnailUri(item),
                nowMs = now,
                showRetention = true,
                retentionDays = retentionDays,
                onClick = {
                    if (!opening) {
                        opening = true
                        scope.launch {
                            try {
                                if (!onOpen(item)) broken = item
                            } finally {
                                opening = false
                            }
                        }
                    }
                },
                actions = {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                    ) {
                        GhostButtonSmall(onClick = { viewModel.setPinned(item, !item.pinned) }) {
                            Text(if (item.pinned) "Unpin" else "Pin")
                        }
                        GhostButtonSmall(onClick = { pendingDelete = item }) { Text("Delete") }
                    }
                },
            )
        }

        GhostButton(onClick = onOpenSets, modifier = Modifier.fillMaxWidth()) { Text("Application sets") }
        if (items.isNotEmpty()) {
            GhostButton(onClick = { confirmClear = true }, modifier = Modifier.fillMaxWidth()) { Text("Clear history") }
        }
    }

    pendingDelete?.let { item ->
        ConfirmDialog(
            title = "Delete from History?",
            text = "This removes it and its images from the phone. Files you exported stay in Downloads.",
            confirm = "Delete",
            onConfirm = { viewModel.delete(item); pendingDelete = null },
            onDismiss = { pendingDelete = null },
        )
    }
    broken?.let { item ->
        ConfirmDialog(
            title = "Can't reopen this",
            text = "Some of its images are missing from the phone. Delete it from History?",
            confirm = "Delete",
            onConfirm = { viewModel.delete(item); broken = null },
            onDismiss = { broken = null },
        )
    }
    if (confirmClear) {
        ConfirmDialog(
            title = "Clear history?",
            text = "This removes every item and its images from the phone, pinned ones too. " +
                "Files you exported stay in Downloads.",
            confirm = "Clear",
            onConfirm = { viewModel.clear(); confirmClear = false },
            onDismiss = { confirmClear = false },
        )
    }
}

@Composable
internal fun ConfirmDialog(
    title: String,
    text: String,
    confirm: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(16.dp),
        containerColor = Color.White,
        titleContentColor = TextHeading,
        textContentColor = Ink,
        title = { Text(title, style = MaterialTheme.typography.titleMedium) },
        text = { Text(text) },
        confirmButton = { PrimaryButton(onClick = onConfirm) { Text(confirm) } },
        dismissButton = { GhostButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
