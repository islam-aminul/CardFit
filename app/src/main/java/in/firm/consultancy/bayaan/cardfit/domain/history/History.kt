package `in`.firm.consultancy.bayaan.cardfit.domain.history

import `in`.firm.consultancy.bayaan.cardfit.domain.CardExportSettings
import `in`.firm.consultancy.bayaan.cardfit.domain.PhotoEditParams
import `in`.firm.consultancy.bayaan.cardfit.domain.PhotoExportSettings
import `in`.firm.consultancy.bayaan.cardfit.domain.PhotoSize
import `in`.firm.consultancy.bayaan.cardfit.domain.model.CardType
import `in`.firm.consultancy.bayaan.cardfit.domain.model.DocumentPage
import `in`.firm.consultancy.bayaan.cardfit.domain.model.ScanSession
import `in`.firm.consultancy.bayaan.cardfit.domain.model.ScannedSide
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.text.Normalizer
import java.util.Locale

/**
 * History (Phase 15): recent documents and photos, kept on the device so they can be reopened,
 * changed and exported again without re-scanning. Pure Kotlin + kotlinx-serialization, so the model,
 * retention and search rules are JVM-testable.
 *
 * Each item lives in its own private folder with its images; records name those images by bare
 * filename, never by absolute path. Nothing here stores identity numbers: only the name the user
 * typed (or accepted from OCR) and the settings they chose.
 *
 * COMPATIBILITY: saved as JSON. Every new field needs a default that suits items saved earlier.
 */
@Serializable
enum class HistoryKind { DOCUMENT, PHOTO }

/** One stored image: a filename in the item's folder plus its pixel size (0 = unknown). */
@Serializable
data class HistoryImage(val file: String, val widthPx: Int = 0, val heightPx: Int = 0)

/** A document page as the user left it: its scan, receipt width and edits. */
@Serializable
data class HistoryPage(
    val image: HistoryImage,
    val widthMm: Double? = null,
    val edit: PhotoEditParams = PhotoEditParams(),
)

/**
 * A document or card. Cards use [front]/[back]; documents and receipts use [pages], whose first
 * page is also the session's front (as in the capture flow).
 */
@Serializable
data class DocumentRecord(
    val cardType: CardType,
    val front: HistoryImage? = null,
    val back: HistoryImage? = null,
    val pages: List<HistoryPage> = emptyList(),
    val customWidthMm: Double? = null,
    val customHeightMm: Double? = null,
    val settings: CardExportSettings = CardExportSettings(),
)

/** A photo: the original image, the non-destructive edits, the size and the export settings. */
@Serializable
data class PhotoRecord(
    val source: HistoryImage,
    val edit: PhotoEditParams = PhotoEditParams(),
    val size: PhotoSize = PhotoSize.PASSPORT_INDIA,
    val customWidthMm: Double? = null,
    val customHeightMm: Double? = null,
    val settings: PhotoExportSettings = PhotoExportSettings(),
)

@Serializable
data class HistoryItem(
    val id: String,
    val kind: HistoryKind,
    val name: String = "",
    val createdAt: Long,
    /** Last export or reopen. Retention counts from here. */
    val lastUsedAt: Long,
    val pinned: Boolean = false,
    val exportCount: Int = 0,
    val lastExportedAt: Long? = null,
    /** Small preview image in the item's folder, with the edits applied. */
    val thumbnail: String? = null,
    val document: DocumentRecord? = null,
    val photo: PhotoRecord? = null,
) {
    /** Every image filename the item references (for keeping its folder tidy). */
    fun imageFiles(): Set<String> = buildSet {
        thumbnail?.let(::add)
        document?.let { d ->
            d.front?.let { add(it.file) }
            d.back?.let { add(it.file) }
            d.pages.forEach { add(it.image.file) }
        }
        photo?.let { add(it.source.file) }
    }

    /** What to call the item when it has no name: the card type or the photo size. */
    val typeLabel: String
        get() = when (kind) {
            HistoryKind.DOCUMENT -> document?.cardType?.label ?: "Document"
            HistoryKind.PHOTO -> photo?.size?.let { "Photo · ${it.label}" } ?: "Photo"
        }
}

object HistoryJson {
    private val format: Json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(item: HistoryItem): String = format.encodeToString(HistoryItem.serializer(), item)

    fun decode(json: String): HistoryItem = format.decodeFromString(HistoryItem.serializer(), json)
}

/**
 * How long History keeps an item after it was last used, when automatic deletion is on (About >
 * History). [days] are calendar-free whole days: a month counts as 30.
 */
enum class KeepPeriod(val days: Int, val label: String) {
    ONE_MONTH(30, "1 month"),
    THREE_MONTHS(90, "3 months"),
    SIX_MONTHS(180, "6 months"),
    ONE_YEAR(365, "1 year"),
    TWO_YEARS(730, "2 years"),
    ;

    companion object {
        val DEFAULT: KeepPeriod = ONE_MONTH

        /** Stored by name; an unknown or renamed value falls back to [DEFAULT]. */
        fun fromName(name: String?): KeepPeriod = entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}

/**
 * Items unused for `days` days are deleted, unless pinned. `days` null means automatic deletion is
 * off: nothing expires.
 */
object HistoryRetention {
    /** The default keep period, in days. */
    val DAYS: Int = KeepPeriod.DEFAULT.days
    private const val DAY_MS: Long = 24L * 60 * 60 * 1000

    /** The keep period in days, or null when automatic deletion is off. */
    fun days(autoDelete: Boolean, period: KeepPeriod): Int? = if (autoDelete) period.days else null

    fun isExpired(item: HistoryItem, nowMs: Long, days: Int? = DAYS): Boolean =
        days != null && !item.pinned && nowMs - item.lastUsedAt >= days * DAY_MS

    fun expired(items: List<HistoryItem>, nowMs: Long, days: Int? = DAYS): List<HistoryItem> =
        items.filter { isExpired(it, nowMs, days) }

    /** Whole days left before [item] is deleted (0 = due now); null when it is pinned or never deleted. */
    fun daysLeft(item: HistoryItem, nowMs: Long, days: Int? = DAYS): Int? {
        if (item.pinned || days == null) return null
        val leftMs = item.lastUsedAt + days * DAY_MS - nowMs
        return if (leftMs <= 0) 0 else ((leftMs + DAY_MS - 1) / DAY_MS).toInt()
    }

    /** "deleted within a day", "deleted in 12 days" or, from two months on, "deleted in 5 months". */
    fun deletionLabel(daysLeft: Int): String = when {
        daysLeft <= 1 -> "deleted within a day"
        daysLeft < 60 -> "deleted in $daysLeft days"
        else -> "deleted in ${daysLeft / 30} months"
    }
}

/** Most recently used first; pinned items don't jump the queue (they are only exempt from deletion). */
fun List<HistoryItem>.recentFirst(): List<HistoryItem> = sortedByDescending { it.lastUsedAt }

/**
 * Items of [kind] (null = all) whose name or type matches every word of [query], ignoring case and
 * accents. Only names and type labels are searched: History holds no other text.
 */
fun filterHistory(items: List<HistoryItem>, kind: HistoryKind?, query: String): List<HistoryItem> {
    val words = fold(query).split(' ').filter { it.isNotEmpty() }
    return items.filter { item ->
        (kind == null || item.kind == kind) &&
            fold("${item.name} ${item.typeLabel}").let { text -> words.all { it in text } }
    }
}

private fun fold(text: String): String =
    Normalizer.normalize(text, Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")
        .lowercase(Locale.ROOT)
        .replace(Regex("\\s+"), " ")
        .trim()

/**
 * The scan session a [DocumentRecord] reopens to. [uriOf] turns a stored filename into the URI the
 * renderers read. A document's front is its first page, as the capture flow sets it.
 */
fun DocumentRecord.toScanSession(uriOf: (String) -> String): ScanSession {
    fun side(image: HistoryImage) = ScannedSide(uriOf(image.file), image.widthPx, image.heightPx)
    val documentPages = pages.map { DocumentPage(side(it.image), it.widthMm, it.edit) }
    return ScanSession(
        cardType = cardType,
        front = documentPages.firstOrNull()?.side ?: front?.let(::side),
        back = if (documentPages.isEmpty()) back?.let(::side) else null,
        customWidthMm = customWidthMm,
        customHeightMm = customHeightMm,
        documentPages = documentPages,
    )
}

/**
 * Calendar days between [thenMs] and [nowMs] in [timeZone] (0 = same day), so "yesterday" means the
 * previous calendar day, not 24 hours ago. Uses offsets rather than java.time, which needs API 26.
 */
fun calendarDaysBetween(thenMs: Long, nowMs: Long, timeZone: java.util.TimeZone): Int {
    val day = 24L * 60 * 60 * 1000
    fun dayNumber(ms: Long) = Math.floorDiv(ms + timeZone.getOffset(ms), day)
    return (dayNumber(nowMs) - dayNumber(thenMs)).toInt()
}

/** "Today", "Yesterday" or "N days ago" for when an item was last used. */
fun lastUsedLabel(lastUsedAtMs: Long, nowMs: Long, timeZone: java.util.TimeZone): String =
    when (val days = calendarDaysBetween(lastUsedAtMs, nowMs, timeZone)) {
        in Int.MIN_VALUE..0 -> "Today"
        1 -> "Yesterday"
        else -> "$days days ago"
    }
