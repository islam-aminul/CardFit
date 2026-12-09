package `in`.firm.consultancy.bayaan.cardfit.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import `in`.firm.consultancy.bayaan.cardfit.domain.history.HistoryItem
import `in`.firm.consultancy.bayaan.cardfit.domain.history.HistoryKind
import `in`.firm.consultancy.bayaan.cardfit.domain.history.HistoryRetention
import `in`.firm.consultancy.bayaan.cardfit.domain.history.lastUsedLabel
import `in`.firm.consultancy.bayaan.cardfit.domain.model.FitMode
import `in`.firm.consultancy.bayaan.cardfit.ui.theme.Midnight50
import `in`.firm.consultancy.bayaan.cardfit.ui.theme.Teal700
import `in`.firm.consultancy.bayaan.cardfit.ui.theme.TextHeading
import `in`.firm.consultancy.bayaan.cardfit.ui.theme.TextMuted
import java.util.TimeZone

/** Photos and cards fill the square thumbnail; whole pages (documents, receipts) are shown entire. */
private fun fillsThumbnail(item: HistoryItem): Boolean =
    item.kind == HistoryKind.PHOTO || item.document?.cardType?.fitMode == FitMode.ACTUAL_SIZE

/**
 * One History item: thumbnail, name (or its type when unnamed), and when it was last used. With
 * [showRetention] it also says how long until it is deleted ([retentionDays] null = never), or that it
 * is pinned. [actions] adds a row of buttons under the summary.
 */
@Composable
fun HistoryRow(
    item: HistoryItem,
    thumbnailUri: String?,
    nowMs: Long,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    showRetention: Boolean = false,
    retentionDays: Int? = HistoryRetention.DAYS,
    actions: (@Composable () -> Unit)? = null,
) {
    val title = item.name.ifBlank { item.typeLabel }
    val details = buildList {
        if (item.name.isNotBlank()) add(item.typeLabel)
        add(lastUsedLabel(item.lastUsedAt, nowMs, TimeZone.getDefault()))
        if (showRetention) {
            when {
                item.pinned -> add("pinned")
                retentionDays != null ->
                    HistoryRetention.daysLeft(item, nowMs, retentionDays)?.let { add(HistoryRetention.deletionLabel(it)) }
            }
        }
    }.joinToString(" · ")

    BayaanCard(onClick = onClick, modifier = modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Midnight50),
                    contentAlignment = Alignment.Center,
                ) {
                    if (thumbnailUri != null) {
                        AsyncImage(
                            model = thumbnailUri,
                            contentDescription = null,
                            // Photos and cards fill the square; a document page is shown whole so it stays recognisable.
                            contentScale = if (fillsThumbnail(item)) ContentScale.Crop else ContentScale.Fit,
                            modifier = Modifier.size(56.dp),
                        )
                    } else {
                        Icon(
                            if (item.kind == HistoryKind.PHOTO) Icons.Filled.Face else Icons.Filled.Description,
                            contentDescription = null,
                            tint = TextMuted,
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleSmall,
                        color = TextHeading,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        details,
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (item.pinned) {
                    Icon(Icons.Filled.PushPin, contentDescription = "Pinned", tint = Teal700, modifier = Modifier.size(18.dp))
                }
            }
            actions?.invoke()
        }
    }
}
