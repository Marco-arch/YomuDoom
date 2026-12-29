package eu.kanade.presentation.more.settings.screen.tracking

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.track.TrackerSearch
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.acervo.AcervoExportJob
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.update
import tachiyomi.core.common.util.lang.launchIO
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/** Where the user points to the Acervo work of a manga that was left out. */
class AcervoWorkScreen(private val mangaId: Long, private val title: String) : Screen() {

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val model = rememberScreenModel { AcervoWorkScreenModel(title) }
        val state by model.state.collectAsState()

        TrackerSearch(
            state = model.query,
            onDispatchQuery = model::search,
            queryResult = state.result,
            selected = state.selected,
            onSelectedChange = model::select,
            onConfirmSelection = {
                state.selected?.let {
                    val choice = AcervoExportJob.Choice(mangaId, workId = it.remote_id)
                    AcervoExportJob.start(context, listOf(choice), isFollowUp = true)
                    navigator.pop()
                }
            },
            onDismissRequest = navigator::pop,
            supportsPrivateTracking = false,
        )
    }
}

private class AcervoWorkScreenModel(title: String) :
    StateScreenModel<AcervoWorkScreenModel.State>(State()) {

    val query = TextFieldState(title)
    private var search: Job? = null

    init {
        search()
    }

    fun search() {
        search?.cancel()
        mutableState.update { State() }
        search = screenModelScope.launchIO {
            val result = try {
                Result.success(Injekt.get<TrackerManager>().acervo.search(query.text.toString()))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            mutableState.update { it.copy(result = result) }
        }
    }

    fun select(work: TrackSearch) = mutableState.update { it.copy(selected = work) }

    @Immutable
    data class State(
        val result: Result<List<TrackSearch>>? = null,
        val selected: TrackSearch? = null,
    )
}
