package `in`.firm.consultancy.bayaan.cardfit.domain.history

import `in`.firm.consultancy.bayaan.cardfit.domain.CardExportSettings
import `in`.firm.consultancy.bayaan.cardfit.domain.CropFraction
import `in`.firm.consultancy.bayaan.cardfit.domain.PhotoEditParams
import `in`.firm.consultancy.bayaan.cardfit.domain.PhotoExportSettings
import `in`.firm.consultancy.bayaan.cardfit.domain.PhotoPaper
import `in`.firm.consultancy.bayaan.cardfit.domain.PhotoSize
import `in`.firm.consultancy.bayaan.cardfit.domain.SizeOverride
import `in`.firm.consultancy.bayaan.cardfit.domain.model.CardType
import `in`.firm.consultancy.bayaan.cardfit.domain.model.OutputFormat
import `in`.firm.consultancy.bayaan.cardfit.domain.model.OutputMode
import `in`.firm.consultancy.bayaan.cardfit.domain.model.PaperSize
import `in`.firm.consultancy.bayaan.cardfit.domain.model.ScannedSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryTest {

    private val day = 24L * 60 * 60 * 1000
    private val now = 1_800_000_000_000L

    private val card = HistoryItem(
        id = "card",
        kind = HistoryKind.DOCUMENT,
        name = "Riya Sen",
        createdAt = now - 3 * day,
        lastUsedAt = now - 2 * day,
        exportCount = 2,
        lastExportedAt = now - 2 * day,
        thumbnail = "thumb-1.jpg",
        document = DocumentRecord(
            cardType = CardType.PAN,
            front = HistoryImage("f.jpg", 1712, 1080),
            back = HistoryImage("b.jpg", 1712, 1080),
            settings = CardExportSettings(
                modes = setOf(OutputMode.PRINT, OutputMode.UPLOAD),
                papers = setOf(PaperSize.A4),
                formats = setOf(OutputFormat.PDF),
                roundCorners = false,
                maxFileSizeKb = 200,
                sizeOverride = SizeOverride.FORCE_CR80,
            ),
        ),
    )

    private val receipt = HistoryItem(
        id = "receipt",
        kind = HistoryKind.DOCUMENT,
        createdAt = now,
        lastUsedAt = now,
        document = DocumentRecord(
            cardType = CardType.RECEIPT,
            pages = listOf(
                HistoryPage(HistoryImage("p1.jpg", 800, 1600), 80.0, PhotoEditParams(rotationDegrees = 90)),
                HistoryPage(HistoryImage("p2.jpg", 800, 1200), 57.0),
            ),
        ),
    )

    private val photo = HistoryItem(
        id = "photo",
        kind = HistoryKind.PHOTO,
        name = "José",
        createdAt = now - 40 * day,
        lastUsedAt = now - 40 * day,
        pinned = true,
        thumbnail = "thumb-2.jpg",
        photo = PhotoRecord(
            source = HistoryImage("src.jpg", 3000, 4000),
            edit = PhotoEditParams(
                rotationDegrees = 270,
                cropNorm = CropFraction(0.1f, 0.2f, 0.7f, 0.9f),
                brightnessPercent = -15,
                contrastPercent = 20,
                saturationPercent = 5,
                autoEnhance = true,
                removeBackground = true,
            ),
            size = PhotoSize.CUSTOM,
            customWidthMm = 40.0,
            customHeightMm = 50.0,
            settings = PhotoExportSettings(
                modes = setOf(OutputMode.PRINT),
                uploadMaxKb = 50,
                printPaper = PhotoPaper.POSTCARD_4X6,
                requestedCopies = 6,
                cutMarks = false,
            ),
        ),
    )

    // --- saving ---

    @Test
    fun everyFieldSurvivesSavingAndLoading() {
        for (item in listOf(card, receipt, photo)) {
            assertEquals(item, HistoryJson.decode(HistoryJson.encode(item)))
        }
    }

    @Test
    fun loadsItemsWithMissingOrUnknownFields() {
        val minimal = """{"id":"x","kind":"PHOTO","createdAt":1,"lastUsedAt":2,
            "photo":{"source":{"file":"a.jpg"}},"addedByALaterVersion":true}"""
        val item = HistoryJson.decode(minimal)
        assertEquals("", item.name)
        assertFalse(item.pinned)
        assertEquals(PhotoEditParams(), item.photo!!.edit)
        assertEquals(PhotoSize.PASSPORT_INDIA, item.photo.size)
        assertEquals(PhotoExportSettings(), item.photo.settings)
    }

    @Test
    fun savedFileHoldsNoPaths() {
        val json = HistoryJson.encode(card) + HistoryJson.encode(receipt) + HistoryJson.encode(photo)
        assertFalse(json.contains("/"))
        assertFalse(json.contains("\\\\"))
        assertFalse(json.contains("file:"))
    }

    @Test
    fun listsEveryImageItUses() {
        assertEquals(setOf("thumb-1.jpg", "f.jpg", "b.jpg"), card.imageFiles())
        assertEquals(setOf("p1.jpg", "p2.jpg"), receipt.imageFiles())
        assertEquals(setOf("thumb-2.jpg", "src.jpg"), photo.imageFiles())
    }

    // --- retention ---

    @Test
    fun deletesAfter30DaysUnused_unlessPinned() {
        fun usedDaysAgo(days: Long, pinned: Boolean = false) =
            card.copy(lastUsedAt = now - days * day, pinned = pinned)
        assertFalse(HistoryRetention.isExpired(usedDaysAgo(29), now))
        assertFalse(HistoryRetention.isExpired(card.copy(lastUsedAt = now - 30 * day + 1), now))
        assertTrue(HistoryRetention.isExpired(usedDaysAgo(30), now))
        assertTrue(HistoryRetention.isExpired(usedDaysAgo(400), now))
        assertFalse(HistoryRetention.isExpired(usedDaysAgo(400, pinned = true), now))
        assertEquals(listOf("card"), HistoryRetention.expired(listOf(usedDaysAgo(31), photo, receipt), now).map { it.id })
    }

    @Test
    fun countsDaysLeft() {
        assertEquals(30, HistoryRetention.daysLeft(card.copy(lastUsedAt = now), now))
        assertEquals(28, HistoryRetention.daysLeft(card, now)) // used 2 days ago
        assertEquals(1, HistoryRetention.daysLeft(card.copy(lastUsedAt = now - 30 * day + 1), now))
        assertEquals(0, HistoryRetention.daysLeft(card.copy(lastUsedAt = now - 45 * day), now))
        assertNull(HistoryRetention.daysLeft(photo, now))
    }

    @Test
    fun keepPeriodControlsWhenItemsExpire() {
        val used100DaysAgo = card.copy(lastUsedAt = now - 100 * day)
        assertTrue(HistoryRetention.isExpired(used100DaysAgo, now, KeepPeriod.THREE_MONTHS.days))
        assertFalse(HistoryRetention.isExpired(used100DaysAgo, now, KeepPeriod.SIX_MONTHS.days))
        assertEquals(80, HistoryRetention.daysLeft(used100DaysAgo, now, KeepPeriod.SIX_MONTHS.days))
        assertEquals(listOf(30, 90, 180, 365, 730), KeepPeriod.entries.map { it.days })
    }

    @Test
    fun nothingExpiresWhenAutoDeleteIsOff() {
        val days = HistoryRetention.days(autoDelete = false, period = KeepPeriod.ONE_MONTH)
        assertNull(days)
        val ancient = card.copy(lastUsedAt = now - 5000 * day)
        assertFalse(HistoryRetention.isExpired(ancient, now, days))
        assertTrue(HistoryRetention.expired(listOf(ancient, photo, receipt), now, days).isEmpty())
        assertNull(HistoryRetention.daysLeft(ancient, now, days))
        assertEquals(180, HistoryRetention.days(autoDelete = true, period = KeepPeriod.SIX_MONTHS))
    }

    @Test
    fun keepPeriodReadsBackByNameWithSafeFallback() {
        assertEquals(KeepPeriod.ONE_YEAR, KeepPeriod.fromName("ONE_YEAR"))
        assertEquals(KeepPeriod.ONE_MONTH, KeepPeriod.fromName(null))
        assertEquals(KeepPeriod.ONE_MONTH, KeepPeriod.fromName("FOREVER_AND_EVER"))
    }

    @Test
    fun deletionLabelSwitchesToMonthsForLongPeriods() {
        assertEquals("deleted within a day", HistoryRetention.deletionLabel(0))
        assertEquals("deleted within a day", HistoryRetention.deletionLabel(1))
        assertEquals("deleted in 12 days", HistoryRetention.deletionLabel(12))
        assertEquals("deleted in 59 days", HistoryRetention.deletionLabel(59))
        assertEquals("deleted in 2 months", HistoryRetention.deletionLabel(60))
        assertEquals("deleted in 12 months", HistoryRetention.deletionLabel(365))
    }

    // --- listing and search ---

    @Test
    fun mostRecentlyUsedFirst() {
        assertEquals(listOf("receipt", "card", "photo"), listOf(photo, card, receipt).recentFirst().map { it.id })
    }

    @Test
    fun searchesNamesAndTypes_ignoringCaseAndAccents() {
        val all = listOf(card, receipt, photo)
        fun ids(kind: HistoryKind?, query: String) = filterHistory(all, kind, query).map { it.id }
        assertEquals(listOf("card", "receipt", "photo"), ids(null, ""))
        assertEquals(listOf("card", "receipt"), ids(HistoryKind.DOCUMENT, "  "))
        assertEquals(listOf("photo"), ids(HistoryKind.PHOTO, ""))
        assertEquals(listOf("card"), ids(null, "riya"))
        assertEquals(listOf("card"), ids(null, "SEN pan"))
        assertEquals(listOf("photo"), ids(null, "jose"))
        assertEquals(listOf("receipt"), ids(null, "receipt"))
        assertEquals(emptyList<String>(), ids(HistoryKind.PHOTO, "riya"))
    }

    @Test
    fun namelessItemsAreCalledByTheirType() {
        assertEquals("Receipt", receipt.typeLabel)
        assertEquals("Photo · Custom", photo.typeLabel)
        assertEquals("PAN", card.typeLabel)
    }

    // --- reopening ---

    private val uri: (String) -> String = { "file:///history/x/$it" }

    @Test
    fun cardReopensWithBothSides() {
        val session = card.document!!.toScanSession(uri)
        assertEquals(CardType.PAN, session.cardType)
        assertEquals(ScannedSide("file:///history/x/f.jpg", 1712, 1080), session.front)
        assertEquals(ScannedSide("file:///history/x/b.jpg", 1712, 1080), session.back)
        assertTrue(session.documentPages.isEmpty())
    }

    @Test
    fun documentReopensWithItsPagesWidthsAndEdits_andPageOneAsFront() {
        val session = receipt.document!!.copy(front = HistoryImage("stale.jpg")).toScanSession(uri)
        assertEquals(listOf("file:///history/x/p1.jpg", "file:///history/x/p2.jpg"), session.documentPages.map { it.side.imageUri })
        assertEquals(listOf(80.0, 57.0), session.documentPages.map { it.widthMm })
        assertEquals(90, session.documentPages[0].edit.rotationDegrees)
        assertEquals(session.documentPages[0].side, session.front)
        assertNull(session.back)
        assertEquals(session.documentPages[0], session.firstScan)
    }

    // --- "last used" labels ---

    @Test
    fun labelsUseCalendarDaysInTheLocalTimeZone() {
        val ist = java.util.TimeZone.getTimeZone("Asia/Kolkata")
        val utc = java.util.TimeZone.getTimeZone("UTC")
        // 2026-12-08 00:00 IST = 2026-12-07 18:30 UTC.
        val midnightIst = 1_796_668_200_000L
        val oneHourEarlier = midnightIst - 60 * 60 * 1000
        assertEquals("Yesterday", lastUsedLabel(oneHourEarlier, midnightIst, ist))
        assertEquals("Today", lastUsedLabel(oneHourEarlier, midnightIst, utc))
        assertEquals("Today", lastUsedLabel(midnightIst, midnightIst, ist))
        assertEquals("3 days ago", lastUsedLabel(midnightIst - 3 * day, midnightIst, ist))
        assertEquals("Today", lastUsedLabel(midnightIst + day, midnightIst, ist)) // clock moved back
    }

    @Test
    fun customCardKeepsItsSize() {
        val custom = DocumentRecord(CardType.CUSTOM, front = HistoryImage("f.jpg"), customWidthMm = 100.0, customHeightMm = 70.0)
        val session = custom.toScanSession(uri)
        assertEquals(100.0, session.customWidthMm!!, 0.0)
        assertEquals(70.0, session.customHeightMm!!, 0.0)
    }
}
