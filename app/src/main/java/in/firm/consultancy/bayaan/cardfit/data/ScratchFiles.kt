package `in`.firm.consultancy.bayaan.cardfit.data

import android.content.Context
import java.io.File

/**
 * The private working files of the document and photo flows: scans (`filesDir/scans`), the photo
 * being edited and its exports (`filesDir/photo`), camera captures (`cacheDir/camera`), export temp
 * pages (`cacheDir/doc-export`) and copies made for sharing (`cacheDir/shared`). They hold images of
 * identity documents, so nothing is kept longer than the work that needs it.
 *
 * History and application sets keep their own copies in their own folders; nothing here touches them.
 */
object ScratchFiles {

    private const val SCANS = "scans"
    private const val PHOTO = "photo"
    private const val CAMERA = "camera"
    private const val DOC_EXPORT = "doc-export"
    private const val SHARED = "shared"

    /** Share copies older than this are deleted; younger ones may still be read by the receiving app. */
    private const val SHARE_KEEP_MS = 24L * 60 * 60 * 1000

    /** The folder the photo flow keeps its source copy and edited exports in. */
    fun photoDir(context: Context): File = File(context.filesDir, PHOTO)

    /** Delete every scan of the document flow (after it's finished or added to a set). */
    fun discardScans(context: Context) {
        File(context.filesDir, SCANS).deleteRecursively()
    }

    /** Delete the photo flow's source copy, edited images and camera captures. */
    fun discardPhotoWork(context: Context) {
        photoDir(context).deleteRecursively()
        discardCameraCaptures(context)
    }

    /** Delete the camera app's original captures (the photo flow works on its own copy). */
    fun discardCameraCaptures(context: Context) {
        File(context.cacheDir, CAMERA).deleteRecursively()
    }

    /**
     * Run on a fresh start of the app (not a restore after Android stopped it): no flow is in
     * progress, so any working files left behind are deleted. Share copies are kept for a day,
     * because the app they were sent to may not have read them yet.
     */
    fun cleanUpAtLaunch(context: Context, nowMs: Long = System.currentTimeMillis()) {
        discardScans(context)
        discardPhotoWork(context)
        File(context.cacheDir, DOC_EXPORT).deleteRecursively()
        File(context.cacheDir, SHARED).listFiles()
            ?.filter { nowMs - it.lastModified() > SHARE_KEEP_MS }
            ?.forEach { it.deleteRecursively() }
    }
}
