package tachiyomi.domain.release.interactor

import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.release.model.Release
import tachiyomi.domain.release.service.ReleaseService
import java.time.LocalDate

class GetApplicationRelease(
    private val service: ReleaseService,
    private val preferenceStore: PreferenceStore,
) {

    private val mutedDay: Preference<Long> by lazy {
        preferenceStore.getLong(Preference.appStateKey("app_update_muted_day"), 0)
    }

    /** Automatic checks stay quiet until tomorrow. */
    fun muteToday() = mutedDay.set(LocalDate.now().toEpochDay())

    suspend fun await(arguments: Arguments): Result {
        if (!arguments.forceCheck && mutedDay.get() == LocalDate.now().toEpochDay()) {
            return Result.NoNewUpdate
        }

        val release = service.latest(arguments) ?: return Result.NoNewUpdate

        // Check if latest version is different from current version
        val isNewVersion = isNewVersion(
            arguments.isPreview,
            arguments.commitCount,
            arguments.versionName,
            release.version,
        )
        return when {
            isNewVersion -> Result.NewUpdate(release)
            else -> Result.NoNewUpdate
        }
    }

    private fun isNewVersion(
        isPreview: Boolean,
        commitCount: Int,
        versionName: String,
        versionTag: String,
    ): Boolean {
        // Removes prefixes like "r" or "v"
        val newVersion = versionTag.replace("[^\\d.]".toRegex(), "")
        return if (isPreview) {
            // Preview builds use the YomuDoom GitHub repository and include prereleases.
            // tagged as something like "r1234"
            newVersion.toInt() > commitCount
        } else {
            // Release builds use the latest stable YomuDoom release.
            // tagged as something like "v0.1.2"
            val oldVersion = versionName.replace("[^\\d.]".toRegex(), "")

            val newSemVer = newVersion.split(".").map { it.toInt() }
            val oldSemVer = oldVersion.split(".").map { it.toInt() }

            // The first part that differs decides: 0.22.0 is newer than 0.21.31, and 0.21.31 is not newer than 0.22.0
            (0 until maxOf(newSemVer.size, oldSemVer.size))
                .map { newSemVer.getOrElse(it) { 0 } - oldSemVer.getOrElse(it) { 0 } }
                .firstOrNull { it != 0 }
                .let { it != null && it > 0 }
        }
    }

    data class Arguments(
        val isFoss: Boolean,
        val isPreview: Boolean,
        val commitCount: Int,
        val versionName: String,
        val repository: String,
        val forceCheck: Boolean = false,
    )

    sealed interface Result {
        data class NewUpdate(val release: Release) : Result
        data object NoNewUpdate : Result
        data object OsTooOld : Result
    }
}
