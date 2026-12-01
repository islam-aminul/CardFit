package `in`.firm.consultancy.bayaan.cardfit.domain.task

import `in`.firm.consultancy.bayaan.cardfit.domain.SizeOverride
import `in`.firm.consultancy.bayaan.cardfit.domain.model.CardType
import `in`.firm.consultancy.bayaan.cardfit.domain.model.PaperSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Task metadata (de)serialization round-trip (CLAUDE.md Phase 14 tests). */
class TaskJsonTest {

    private val task = Task(
        id = "t-1",
        name = "Scholarship 2026",
        createdAt = 1_700_000_000_000L,
        defaultMaxFileSizeKb = 200,
        documents = listOf(
            DocumentEntry(
                id = "e-1",
                personName = "Aminul Islam",
                kind = EntryKind.DOCUMENT,
                cardType = CardType.PAN,
                frontImage = "e-1-front.jpg",
                frontWidthPx = 1011,
                frontHeightPx = 638,
                backImage = "e-1-back.jpg",
                backWidthPx = 1011,
                backHeightPx = 638,
                sizeOverride = SizeOverride.FORCE_CR80,
                maxFileSizeKbOverride = 150,
            ),
            DocumentEntry(
                id = "e-2",
                personName = "Sister",
                kind = EntryKind.PHOTO,
                frontImage = "e-2-photo.jpg",
                frontWidthPx = 413,
                frontHeightPx = 531,
                photoWidthMm = 35.0,
                photoHeightMm = 45.0,
            ),
        ),
    )

    @Test
    fun roundTrip_preservesEverything() {
        val json = TaskJson.encode(task)
        val decoded = TaskJson.decode(json)
        assertEquals(task, decoded)
    }

    @Test
    fun roundTrip_emptyTask() {
        val empty = Task(id = "t-0", name = "", createdAt = 0L)
        assertEquals(empty, TaskJson.decode(TaskJson.encode(empty)))
    }

    @Test
    fun docSlug_byKind() {
        assertEquals("pan", task.documents[0].docSlug)
        assertEquals("photo", task.documents[1].docSlug)
    }

    @Test
    fun ignoresUnknownKeys() {
        // Forward-compat: an unknown field from a newer version is tolerated.
        val withExtra = """{"id":"t-9","name":"x","createdAt":5,"futureField":true}"""
        val decoded = TaskJson.decode(withExtra)
        assertEquals("t-9", decoded.id)
        assertEquals(0, decoded.documents.size)
    }

    @Test
    fun roundTrip_keepsReceiptWidthAndCornerTrim() {
        val set = Task(
            id = "t-2",
            name = "n",
            createdAt = 1L,
            documents = listOf(
                receipt(widthMm = 57.0),
                DocumentEntry(id = "v", kind = EntryKind.DOCUMENT, cardType = CardType.VOTER_ID, roundCorners = false),
            ),
        )
        val decoded = TaskJson.decode(TaskJson.encode(set))
        assertEquals(set, decoded)
        assertEquals(57.0, decoded.documents[0].receiptWidthMm)
        assertEquals(false, decoded.documents[1].roundCorners)
    }

    /** Sets saved by version 1.0 have none of the newer fields; they must load and still make sense. */
    @Test
    fun setsSavedByVersion1StillLoad() {
        val saved = """{"id":"old","name":"x","createdAt":1,"documents":[
            {"id":"a","kind":"DOCUMENT","cardType":"PAN","frontImage":"a.jpg","frontWidthPx":1712,
             "frontHeightPx":1080,"backImage":null,"sizeOverride":"AUTOMATIC","maxFileSizeKbOverride":null},
            {"id":"b","kind":"DOCUMENT","cardType":"RECEIPT","frontImage":"b.jpg","frontWidthPx":800,
             "frontHeightPx":1600},
            {"id":"c","kind":"PHOTO","frontImage":"c.jpg","photoWidthMm":35.0,"photoHeightMm":45.0}]}"""
        val (pan, receipt, photo) = TaskJson.decode(saved).documents
        assertTrue(pan.trimCorners)
        // No width was recorded, so the receipt keeps its old layout rather than a guessed size.
        assertNull(receipt.trueSizeReceiptWidthMm(PaperSize.A4))
        assertFalse(receipt.receiptTooBigFor(PaperSize.A4))
        assertFalse(photo.trimCorners)
        assertNull(photo.trueSizeReceiptWidthMm(PaperSize.A4))
    }

    @Test
    fun cornerTrim_followsTheTypeDefault_unlessRemembered() {
        fun trims(type: CardType, remembered: Boolean? = null) =
            DocumentEntry(id = "e", kind = EntryKind.DOCUMENT, cardType = type, roundCorners = remembered).trimCorners
        for (type in listOf(CardType.PAN, CardType.AADHAAR, CardType.VOTER_ID)) {
            assertTrue("$type", trims(type))
            assertFalse("$type", trims(type, remembered = false))
        }
        assertFalse(trims(CardType.CUSTOM))
        assertTrue(trims(CardType.CUSTOM, remembered = true))
        // Pages and receipts have no corners to trim, whatever was stored for them.
        assertFalse(trims(CardType.FULL_PAGE_DOCUMENT, remembered = true))
        assertFalse(trims(CardType.RECEIPT, remembered = true))
    }

    @Test
    fun receiptThatFitsIsPlacedAtItsChosenWidth() {
        assertEquals(80.0, receipt(widthMm = 80.0).trueSizeReceiptWidthMm(PaperSize.A4))
        assertFalse(receipt(widthMm = 80.0).receiptTooBigFor(PaperSize.A4))
    }

    /** At true size these would lose their ends, so they must use the ordinary layout instead. */
    @Test
    fun receiptTooBigForThePaperIsNeverPlacedAtTrueSize() {
        val tooLong = receipt(widthMm = 80.0, widthPx = 600, heightPx = 3600) // 480 mm long
        val tooWide = receipt(widthMm = 215.9, widthPx = 1000, heightPx = 500)
        for (entry in listOf(tooLong, tooWide)) {
            assertNull(entry.trueSizeReceiptWidthMm(PaperSize.A4))
            assertTrue(entry.receiptTooBigFor(PaperSize.A4))
        }
        // 80 x 320 mm is too long for A4 but fits Legal.
        val fitsLegal = receipt(widthMm = 80.0, widthPx = 600, heightPx = 2400)
        assertNull(fitsLegal.trueSizeReceiptWidthMm(PaperSize.A4))
        assertEquals(80.0, fitsLegal.trueSizeReceiptWidthMm(PaperSize.LEGAL))
    }

    @Test
    fun widthIsIgnoredForAnythingButAReceipt() {
        val page = receipt(widthMm = 80.0).copy(cardType = CardType.FULL_PAGE_DOCUMENT)
        assertNull(page.trueSizeReceiptWidthMm(PaperSize.A4))
        assertFalse(page.copy(receiptWidthMm = 500.0).receiptTooBigFor(PaperSize.A4))
    }

    private fun receipt(widthMm: Double?, widthPx: Int = 800, heightPx: Int = 1600) = DocumentEntry(
        id = "r",
        kind = EntryKind.DOCUMENT,
        cardType = CardType.RECEIPT,
        frontImage = "r.jpg",
        frontWidthPx = widthPx,
        frontHeightPx = heightPx,
        receiptWidthMm = widthMm,
    )

    @Test
    fun imageFiles_listsBothSides() {
        assertEquals(listOf("e-1-front.jpg", "e-1-back.jpg"), task.documents[0].imageFiles())
        assertEquals(listOf("e-2-photo.jpg"), task.documents[1].imageFiles())
    }
}
