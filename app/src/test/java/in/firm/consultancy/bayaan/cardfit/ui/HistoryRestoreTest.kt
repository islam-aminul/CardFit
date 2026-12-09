package `in`.firm.consultancy.bayaan.cardfit.ui

import androidx.lifecycle.SavedStateHandle
import `in`.firm.consultancy.bayaan.cardfit.domain.CardExportSettings
import `in`.firm.consultancy.bayaan.cardfit.domain.CropFraction
import `in`.firm.consultancy.bayaan.cardfit.domain.PhotoEditParams
import `in`.firm.consultancy.bayaan.cardfit.domain.PhotoExportSettings
import `in`.firm.consultancy.bayaan.cardfit.domain.PhotoPaper
import `in`.firm.consultancy.bayaan.cardfit.domain.PhotoSize
import `in`.firm.consultancy.bayaan.cardfit.domain.SizeOverride
import `in`.firm.consultancy.bayaan.cardfit.domain.history.HistoryImage
import `in`.firm.consultancy.bayaan.cardfit.domain.history.PhotoRecord
import `in`.firm.consultancy.bayaan.cardfit.domain.model.CardType
import `in`.firm.consultancy.bayaan.cardfit.domain.model.DocumentPage
import `in`.firm.consultancy.bayaan.cardfit.domain.model.OutputFormat
import `in`.firm.consultancy.bayaan.cardfit.domain.model.OutputMode
import `in`.firm.consultancy.bayaan.cardfit.domain.model.PageOrientation
import `in`.firm.consultancy.bayaan.cardfit.domain.model.PaperSize
import `in`.firm.consultancy.bayaan.cardfit.domain.model.ScanSession
import `in`.firm.consultancy.bayaan.cardfit.domain.model.ScannedSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** Reopening from History must bring back exactly what was exported. */
class HistoryRestoreTest {

    private val card = ScanSession(CardType.PAN, ScannedSide("f", 1712, 1080), ScannedSide("b", 1712, 1080))
    private val settings = CardExportSettings(
        modes = setOf(OutputMode.UPLOAD),
        papers = setOf(PaperSize.LETTER),
        formats = setOf(OutputFormat.JPEG, OutputFormat.PDF),
        grayscale = true,
        cropMarks = true,
        roundCorners = false,
        maxFileSizeKb = 150,
        sizeOverride = SizeOverride.FORCE_CR80,
    )

    @Test
    fun documentReopensWithItsSettingsNameAndHistoryId() {
        val vm = AppViewModel(SavedStateHandle())
        vm.selectCardType(CardType.AADHAAR) // something else was in progress
        vm.setName("Someone else")
        vm.restoreFromHistory(card, settings, "Riya Sen", "item-1")

        val s = vm.state.value
        assertEquals(card, s.session)
        assertEquals("Riya Sen", s.name)
        assertFalse(s.nameAutoFilled)
        assertEquals("item-1", s.historyId)
        assertEquals(setOf(OutputMode.UPLOAD), s.selectedModes)
        assertEquals(setOf(PaperSize.LETTER), s.selectedPapers)
        assertEquals(setOf(OutputFormat.JPEG, OutputFormat.PDF), s.selectedFormats)
        assertEquals(true, s.grayscale)
        assertEquals(false, s.roundCorners)
        assertEquals(150, s.maxFileSizeKb)
        assertEquals(SizeOverride.FORCE_CR80, s.sizeOverride)
        assertEquals(settings, s.toCardExportSettings().copy(customWidthMm = null, customHeightMm = null))
    }

    /** Configure applies the type's remembered settings on entry; that must not undo a reopen. */
    @Test
    fun configureDoesNotOverwriteAReopenedDocument() {
        val vm = AppViewModel(SavedStateHandle())
        vm.restoreFromHistory(card, settings, "Riya", "item-1")
        vm.applyPersistedSettings(CardType.PAN, CardExportSettings(modes = setOf(OutputMode.PRINT), papers = setOf(PaperSize.A5)))
        assertEquals(setOf(OutputMode.UPLOAD), vm.state.value.selectedModes)
        assertEquals(setOf(PaperSize.LETTER), vm.state.value.selectedPapers)
    }

    @Test
    fun multiPageDocumentStillExportsAsOnePdf() {
        val pages = listOf(DocumentPage(ScannedSide("p1")), DocumentPage(ScannedSide("p2")))
        val doc = ScanSession(CardType.FULL_PAGE_DOCUMENT, pages[0].side, null, documentPages = pages)
        val vm = AppViewModel(SavedStateHandle())
        vm.restoreFromHistory(doc, settings.copy(pageOrientation = PageOrientation.LANDSCAPE), "", "item-2")
        assertEquals(setOf(OutputFormat.PDF), vm.state.value.selectedFormats)
        assertEquals(PageOrientation.LANDSCAPE, vm.state.value.pageOrientation)
    }

    @Test
    fun startingAfreshForgetsTheHistoryItem() {
        val vm = AppViewModel(SavedStateHandle())
        vm.restoreFromHistory(card, settings, "Riya", "item-1")
        vm.reset()
        assertNull(vm.state.value.historyId)
        vm.selectCardType(CardType.PAN)
        vm.setHistoryId("item-9")
        assertEquals("item-9", vm.state.value.historyId)
    }

    @Test
    fun photoReopensWithEveryEditAndSetting() {
        val record = PhotoRecord(
            source = HistoryImage("src.jpg", 3000, 4000),
            edit = PhotoEditParams(
                rotationDegrees = 90,
                cropNorm = CropFraction(0.1f, 0.2f, 0.6f, 0.8f),
                brightnessPercent = 10,
                contrastPercent = -5,
                saturationPercent = 20,
                autoEnhance = true,
                removeBackground = true,
            ),
            size = PhotoSize.CUSTOM,
            customWidthMm = 40.0,
            customHeightMm = 50.0,
            settings = PhotoExportSettings(
                modes = setOf(OutputMode.PRINT, OutputMode.UPLOAD),
                uploadMaxKb = 60,
                printPaper = PhotoPaper.A5,
                requestedCopies = 8,
                cutMarks = false,
            ),
        )
        val s = photoStateFromHistory(record, "José", "item-3", "file:///h/src.jpg", 3000, 4000)
        assertEquals("file:///h/src.jpg", s.sourceUri)
        assertEquals(NormCrop(0.1f, 0.2f, 0.6f, 0.8f), s.cropNorm)
        // The pipeline gets back exactly what was exported.
        assertEquals(record.edit, s.editParams())
        assertEquals(record.settings, s.toPhotoExportSettings().copy(customWidthMm = null, customHeightMm = null))
        assertEquals(PhotoSize.CUSTOM, s.size)
        assertEquals(40.0, s.resolvedSize!!.widthMm, 0.0)
        assertEquals("José", s.name)
        assertEquals("item-3", s.historyId)
    }
}
