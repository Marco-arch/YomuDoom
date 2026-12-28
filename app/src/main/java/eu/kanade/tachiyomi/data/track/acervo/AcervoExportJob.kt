package eu.kanade.tachiyomi.data.track.acervo

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import eu.kanade.domain.source.service.NsfwContentFilter
import eu.kanade.domain.track.model.toDomainTrack
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.util.lang.convertEpochMillisZone
import eu.kanade.tachiyomi.util.storage.getUriCompat
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.createFileInCacheDir
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notify
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.interactor.InsertTrack
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import yomudoom.feature.characters.CharacterImageRepository
import java.io.File
import java.io.IOException
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.seconds

/**
 * Sends the chosen library manga to Acervo. A manga whose work is not certain is left out and listed
 * at the end. If the system restarts it, it continues from what is missing.
 */
class AcervoExportJob(private val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    private val acervo = Injekt.get<TrackerManager>().acervo
    private val getTracks: GetTracks = Injekt.get()
    private val getChapters: GetChaptersByMangaId = Injekt.get()
    private val getHistory: GetHistory = Injekt.get()
    private val insertTrack: InsertTrack = Injekt.get()
    private val hideContent = Injekt.get<SecurityPreferences>().hideNotificationContent.get()
    private val works = CharacterImageRepository(unattended = true)

    private val leftOut = mutableListOf<String>()
    private var sent = 0

    override suspend fun doWork(): Result {
        setForegroundSafely()
        return try {
            withIOContext { exportLibrary() }
            showResult(context.stringResource(MR.strings.acervo_export_done))
            Result.success(workDataOf(KEY_SENT to sent, KEY_LEFT_OUT to leftOut.size))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            showResult(context.stringResource(MR.strings.acervo_export_stopped), reasonOf(e))
            Result.failure(workDataOf(KEY_SENT to sent, KEY_LEFT_OUT to leftOut.size))
        } finally {
            context.cancelNotification(Notifications.ID_ACERVO_EXPORT_PROGRESS)
        }
    }

    private suspend fun exportLibrary() {
        val chosen = chosenFile(context).readLines().mapNotNull { it.toLongOrNull() }.toSet()
        val queue = pendingManga().map { it.manga }.filter { it.id in chosen }
        var failuresInARow = 0

        queue.forEachIndexed { index, manga ->
            setProgress(workDataOf(KEY_DONE to index, KEY_TOTAL to queue.size))
            context.notify(
                Notifications.ID_ACERVO_EXPORT_PROGRESS,
                progressNotification(index, queue.size, manga.title).build(),
            )
            try {
                if (retrying { export(manga) }) {
                    sent++
                } else {
                    leftOut += "${manga.title}: ${context.stringResource(MR.strings.acervo_export_no_match)}"
                }
                failuresInARow = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The code was replaced or the service is out: the next ones would fail the same way.
                if (e is HttpException && e.code == 401) throw e
                logcat(LogPriority.WARN, e) { "Could not export manga ${manga.id} to Acervo" }
                leftOut += "${manga.title}: ${reasonOf(e)}"
                if (++failuresInARow == MAX_FAILURES_IN_A_ROW) throw e
            }
        }
    }

    /** False when the work is not certain or Acervo does not have it. */
    private suspend fun export(manga: Manga): Boolean {
        val anilistId = getTracks.await(manga.id)
            .firstOrNull { it.trackerId == TrackerManager.ANILIST && it.remoteId > 0 }
            ?.remoteId
            ?: works.findExactWork(manga.id, manga.title, manga.description)?.anilistId
            ?: return false

        val track = Track.create(acervo.id).apply {
            manga_id = manga.id
            remote_id = anilistId
            title = manga.title
            tracking_url = AcervoApi.SHELF_URL
        }
        try {
            acervo.export(track, readingOf(manga))
        } catch (e: HttpException) {
            if (e.code == 404) return false
            throw e
        }
        insertTrack.await(track.toDomainTrack(idRequired = false)!!)
        return true
    }

    private suspend fun readingOf(manga: Manga): LocalReading? {
        val read = getChapters.await(manga.id).filter { it.read }
        if (read.isEmpty()) return null
        val dates = getHistory.await(manga.id).mapNotNull { it.readAt?.time }.filter { it > 0 }
        fun Long?.toUtcDay() = this?.convertEpochMillisZone(ZoneOffset.systemDefault(), ZoneOffset.UTC) ?: 0L
        return LocalReading(
            lastChapter = read.maxOf { it.chapterNumber }.coerceAtLeast(0.0),
            startedAt = dates.minOrNull().toUtcDay(),
            lastReadAt = dates.maxOrNull().toUtcDay(),
        )
    }

    /** Acervo asks AniList for each new manga, so it can be told to slow down too. */
    private suspend fun <T> retrying(block: suspend () -> T): T {
        for (wait in RETRY_WAITS) {
            try {
                return block()
            } catch (e: IOException) {
                logcat(LogPriority.WARN, e)
            } catch (e: HttpException) {
                if (e.code != 429 && e.code < 500) throw e
            }
            delay(wait)
        }
        return block()
    }

    private fun reasonOf(e: Exception): String = when {
        e is HttpException && e.code == 401 -> context.stringResource(MR.strings.acervo_invalid_code)
        e is HttpException || e is IOException -> context.stringResource(MR.strings.acervo_export_no_answer)
        else -> e.message ?: e.javaClass.simpleName
    }

    override suspend fun getForegroundInfo() = ForegroundInfo(
        Notifications.ID_ACERVO_EXPORT_PROGRESS,
        progressNotification(0, 0, "").build(),
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
    )

    private fun progressNotification(done: Int, total: Int, title: String): NotificationCompat.Builder =
        context.notificationBuilder(Notifications.CHANNEL_LIBRARY_PROGRESS) {
            setSmallIcon(R.drawable.ic_yomudoom)
            setContentTitle(context.stringResource(MR.strings.acervo_export_running))
            if (!hideContent) setContentText(title)
            setProgress(total, done, total == 0)
            setOngoing(true)
            setOnlyAlertOnce(true)
            addAction(
                R.drawable.ic_close_24dp,
                context.stringResource(MR.strings.action_cancel),
                context.workManager.createCancelPendingIntent(id),
            )
        }

    private fun showResult(title: String, reason: String? = null) {
        val summary = context.stringResource(MR.strings.acervo_export_result, sent, leftOut.size)
        val text = listOfNotNull(reason, summary).joinToString("\n")
        val notification = context.notificationBuilder(Notifications.CHANNEL_COMMON) {
            setSmallIcon(R.drawable.ic_yomudoom)
            setContentTitle(title)
            setContentText(text)
            setStyle(NotificationCompat.BigTextStyle().bigText(text))
            setAutoCancel(true)
            if (leftOut.isNotEmpty()) {
                val file = context.createFileInCacheDir("yomudoom_acervo_export.txt")
                file.writeText(leftOut.joinToString("\n"))
                val openList = NotificationReceiver.openErrorLogPendingActivity(context, file.getUriCompat(context))
                setContentIntent(openList)
                addAction(
                    R.drawable.ic_folder_24dp,
                    context.stringResource(MR.strings.acervo_export_show_left_out),
                    openList,
                )
            }
        }
        context.notify(Notifications.ID_ACERVO_EXPORT_COMPLETE, notification.build())
    }

    sealed interface State {
        data class Running(val done: Int, val total: Int) : State
        data class Finished(val sent: Int, val leftOut: Int) : State
    }

    companion object {
        private const val TAG = "AcervoExport"
        private const val KEY_DONE = "done"
        private const val KEY_TOTAL = "total"
        private const val KEY_SENT = "sent"
        private const val KEY_LEFT_OUT = "left_out"
        private const val MAX_FAILURES_IN_A_ROW = 3
        private val RETRY_WAITS = listOf(15.seconds, 45.seconds)

        /** Library manga that are not tracked in Acervo yet. */
        suspend fun pendingManga(): List<LibraryManga> {
            val nsfwContentFilter = Injekt.get<NsfwContentFilter>()
            val getTracks = Injekt.get<GetTracks>()
            val acervoId = Injekt.get<TrackerManager>().acervo.id
            return Injekt.get<GetLibraryManga>().await()
                .distinctBy { it.id }
                .filter { nsfwContentFilter.isMangaAllowed(it.manga) }
                .filter { item -> getTracks.await(item.id).none { it.trackerId == acervoId } }
        }

        // The ids of a large library do not fit in the input data of a worker.
        private fun chosenFile(context: Context) = File(context.filesDir, "acervo_export_queue")

        fun start(context: Context, mangaIds: Collection<Long>) {
            chosenFile(context).writeText(mangaIds.joinToString("\n"))
            val request = OneTimeWorkRequestBuilder<AcervoExportJob>().addTag(TAG).build()
            context.workManager.enqueueUniqueWork(TAG, ExistingWorkPolicy.KEEP, request)
        }

        fun stop(context: Context) {
            context.workManager.cancelUniqueWork(TAG)
        }

        /** Null when it never ran or was cancelled. */
        fun stateFlow(context: Context): Flow<State?> =
            context.workManager.getWorkInfosForUniqueWorkFlow(TAG).map { infos ->
                val info = infos.firstOrNull() ?: return@map null
                when (info.state) {
                    WorkInfo.State.CANCELLED -> null
                    WorkInfo.State.SUCCEEDED, WorkInfo.State.FAILED ->
                        State.Finished(info.outputData.getInt(KEY_SENT, 0), info.outputData.getInt(KEY_LEFT_OUT, 0))
                    else -> State.Running(info.progress.getInt(KEY_DONE, 0), info.progress.getInt(KEY_TOTAL, 0))
                }
            }
    }
}
