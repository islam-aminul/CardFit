package `in`.firm.consultancy.bayaan.cardfit.data.export

import `in`.firm.consultancy.bayaan.cardfit.data.FileSaver
import `in`.firm.consultancy.bayaan.cardfit.data.JpegRenderer
import `in`.firm.consultancy.bayaan.cardfit.data.MimeTypes
import `in`.firm.consultancy.bayaan.cardfit.data.PdfRenderer
import `in`.firm.consultancy.bayaan.cardfit.domain.FileTimestamp
import `in`.firm.consultancy.bayaan.cardfit.domain.FilenameBuilder
import `in`.firm.consultancy.bayaan.cardfit.domain.model.OutputFormat
import `in`.firm.consultancy.bayaan.cardfit.domain.model.RenderConfig
import `in`.firm.consultancy.bayaan.cardfit.domain.model.ScanSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * One saved file in an export. [detail] is an optional human note (e.g. the photo count for a print
 * grid). [uri] and [mimeType] drive the post-save Open/Print/Share actions — [uri] is null when the
 * saver couldn't produce a content URI, in which case those actions are hidden.
 */
data class ExportedFile(
    val fileName: String,
    val savedLocation: String?,
    val warning: String?,
    val detail: String? = null,
    val uri: String? = null,
    val mimeType: String? = null,
)

/** One file prepared for sharing (FileProvider content-URI string + MIME type). */
data class ShareItem(val uri: String, val mimeType: String)

/**
 * Orchestrates export from a single [ScanSession] (CLAUDE.md sections 8–9, 11.5): renders one file
 * per selected [RenderConfig], names it with the section-9 template (collision-safe via the saver),
 * and saves or share-caches it. Pure of Android types (renderers/saver/clock are injected), so it is
 * unit-testable with fakes; the same [ScanSession] can be re-exported to other modes without
 * re-scanning by calling [export] again with different configs.
 */
class Exporter(
    private val pdfRenderer: PdfRenderer,
    private val jpegRenderer: JpegRenderer,
    private val documentPdfRenderer: PdfRenderer,
    private val documentJpegRenderer: JpegRenderer,
    private val fileSaver: FileSaver,
    private val clock: () -> FileTimestamp,
) {
    suspend fun export(
        session: ScanSession,
        name: String,
        configs: List<RenderConfig>,
    ): List<ExportedFile> = withContext(Dispatchers.Default) {
        configs.map { config ->
            val output = rendererFor(session, config).render(session, config)
            val mimeType = MimeTypes.forFormat(config.format)
            val fileName = FilenameBuilder.build(
                name = name,
                cardTypeSlug = session.cardType.slug,
                paperSlug = config.paper.name.lowercase(),
                mode = config.mode,
                format = config.format,
                timestamp = clock(),
                exists = fileSaver::exists,
            )
            val saved = fileSaver.save(fileName, mimeType, output.bytes)
            ExportedFile(
                fileName = fileName,
                savedLocation = saved.displayLocation,
                warning = output.sizeWarning,
                uri = saved.uri,
                mimeType = mimeType,
            )
        }
    }

    suspend fun prepareShare(
        session: ScanSession,
        name: String,
        configs: List<RenderConfig>,
    ): List<ShareItem> = withContext(Dispatchers.Default) {
        configs.map { config ->
            val output = rendererFor(session, config).render(session, config)
            val mimeType = MimeTypes.forFormat(config.format)
            val fileName = FilenameBuilder.build(
                name = name,
                cardTypeSlug = session.cardType.slug,
                paperSlug = config.paper.name.lowercase(),
                mode = config.mode,
                format = config.format,
                timestamp = clock(),
            )
            ShareItem(fileSaver.cacheForShare(fileName, mimeType, output.bytes), mimeType)
        }
    }

    /** Render a lightweight JPEG preview of one config for on-screen display. */
    suspend fun preview(session: ScanSession, config: RenderConfig): ByteArray =
        withContext(Dispatchers.Default) {
            val previewConfig = previewConfig(config)
            rendererFor(session, previewConfig).render(session, previewConfig).bytes
        }

    /**
     * Preview every output page as it will be laid out: one JPEG per document page (each page alone,
     * at its real place on the paper), or the single page of a card. [onPage] gets each page as soon
     * as it's ready, in order, so the first can be shown while the rest render.
     */
    suspend fun previewPages(session: ScanSession, config: RenderConfig, onPage: (ByteArray) -> Unit) =
        withContext(Dispatchers.Default) {
            val previewConfig = previewConfig(config)
            if (session.documentPages.size <= 1) {
                onPage(rendererFor(session, previewConfig).render(session, previewConfig).bytes)
                return@withContext
            }
            for (page in session.documentPages) {
                val single = session.copy(front = page.side, back = null, documentPages = listOf(page))
                onPage(documentJpegRenderer.render(single, previewConfig).bytes)
            }
        }

    private fun previewConfig(config: RenderConfig) = config.copy(
        format = OutputFormat.JPEG,
        dpi = PREVIEW_DPI,
        maxFileSizeKb = null,
        searchableText = false,
    )

    /**
     * Pick the renderer for [session]/[config]. A standalone multi-page document (documentPages set)
     * uses the document renderers (multi-page PDF; single-page JPEG); cards use the existing renderers.
     */
    private fun rendererFor(session: ScanSession, config: RenderConfig): `in`.firm.consultancy.bayaan.cardfit.data.Renderer {
        val isDocument = session.documentPages.isNotEmpty()
        return when {
            config.format == OutputFormat.PDF -> if (isDocument) documentPdfRenderer else pdfRenderer
            else -> if (isDocument) documentJpegRenderer else jpegRenderer
        }
    }

    private companion object {
        const val PREVIEW_DPI = 110
    }
}
