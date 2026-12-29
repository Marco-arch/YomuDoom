package eu.kanade.presentation.more.settings.screen.tracking

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FlipToBack
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.category.visualName
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.components.AppBarTitle
import eu.kanade.presentation.components.SearchToolbar
import eu.kanade.presentation.manga.components.MangaCover
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.track.acervo.AcervoExportJob
import kotlinx.coroutines.flow.update
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.LazyColumnWithAction
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.LoadingScreen
import tachiyomi.presentation.core.util.selectedBackground
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/** Where the user picks which library manga go to Acervo. */
class AcervoExportScreen : Screen() {

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val model = rememberScreenModel { AcervoExportScreenModel() }
        val state by model.state.collectAsState()
        val export by remember { AcervoExportJob.stateFlow(context) }.collectAsState(null)

        // Coming back to the choice, what was sent is no longer pending
        LaunchedEffect(export == null) {
            if (export == null) model.load()
        }
        export?.let {
            ExportStatus(it, navigator)
            return
        }

        val s = when (val current = state) {
            AcervoExportScreenModel.State.Loading -> {
                LoadingScreen()
                return
            }
            is AcervoExportScreenModel.State.Ready -> current
        }

        Scaffold(
            topBar = { scrollBehavior ->
                SearchToolbar(
                    titleContent = { AppBarTitle(stringResource(MR.strings.acervo_export)) },
                    searchQuery = s.query,
                    onChangeSearchQuery = model::search,
                    searchEnabled = s.items.isNotEmpty(),
                    navigateUp = navigator::pop,
                    actions = {
                        if (s.visible.isNotEmpty()) {
                            AppBarActions(
                                actions = listOf(
                                    AppBar.Action(
                                        title = stringResource(MR.strings.action_select_all),
                                        icon = Icons.Outlined.SelectAll,
                                        onClick = model::selectAll,
                                    ),
                                    AppBar.Action(
                                        title = stringResource(MR.strings.action_select_inverse),
                                        icon = Icons.Outlined.FlipToBack,
                                        onClick = model::invertSelection,
                                    ),
                                ),
                            )
                        }
                    },
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { contentPadding ->
            if (s.items.isEmpty()) {
                EmptyScreen(
                    message = stringResource(MR.strings.acervo_export_nothing_pending),
                    modifier = Modifier.padding(contentPadding),
                )
                return@Scaffold
            }
            LazyColumnWithAction(
                contentPadding = contentPadding,
                actionLabel = stringResource(MR.strings.acervo_export_start, s.selection.size),
                actionEnabled = s.selection.isNotEmpty(),
                onClickAction = {
                    AcervoExportJob.start(context, s.selection.map { AcervoExportJob.Choice(it) })
                },
            ) {
                item(key = "info") {
                    Text(
                        text = stringResource(MR.strings.acervo_export_info),
                        modifier = Modifier.padding(MaterialTheme.padding.medium),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (s.categories.size > 1) {
                    item(key = "categories") {
                        CategoryFilter(
                            categories = s.categories,
                            selectedId = s.categoryId,
                            onSelect = model::filterByCategory,
                        )
                    }
                }
                items(s.visible, key = { it.id }) { item ->
                    MangaItem(
                        item = item,
                        isSelected = item.id in s.selection,
                        onClick = { model.toggle(item.id) },
                    )
                }
                if (s.visible.isEmpty()) {
                    item(key = "empty") {
                        Text(
                            text = stringResource(MR.strings.no_results_found),
                            modifier = Modifier.padding(MaterialTheme.padding.medium),
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun ExportStatus(export: AcervoExportJob.State, navigator: Navigator) {
        val context = LocalContext.current
        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(MR.strings.acervo_export),
                    navigateUp = navigator::pop,
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { contentPadding ->
            when (export) {
                is AcervoExportJob.State.Running -> ExportProgress(
                    state = export,
                    onStop = { AcervoExportJob.stop(context) },
                    modifier = Modifier.padding(contentPadding),
                )
                is AcervoExportJob.State.Finished -> ExportReport(
                    report = export.report,
                    contentPadding = contentPadding,
                    onPickWork = { navigator.push(AcervoWorkScreen(it.mangaId, it.title)) },
                    onSend = { AcervoExportJob.start(context, it, isFollowUp = true) },
                    onFinish = { AcervoExportJob.clearReport(context) },
                )
            }
        }
    }

    @Composable
    private fun ExportProgress(state: AcervoExportJob.State.Running, onStop: () -> Unit, modifier: Modifier) {
        Column(
            modifier = modifier
                .fillMaxSize()
                .padding(MaterialTheme.padding.large),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.medium, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(MR.strings.acervo_export_running),
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
            )
            if (state.total > 0) {
                LinearProgressIndicator(
                    progress = { state.done / state.total.toFloat() },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(text = stringResource(MR.strings.acervo_export_progress, state.done + 1, state.total))
                Text(
                    text = state.title,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            Text(
                text = stringResource(MR.strings.acervo_export_running_hint),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
            )
            OutlinedButton(onClick = onStop) {
                Text(text = stringResource(MR.strings.action_cancel))
            }
        }
    }

    @Composable
    private fun ExportReport(
        report: AcervoExportJob.Report,
        contentPadding: PaddingValues,
        onPickWork: (AcervoExportJob.LeftOut) -> Unit,
        onSend: (List<AcervoExportJob.Choice>) -> Unit,
        onFinish: () -> Unit,
    ) {
        val (unknown, failed) = report.leftOut.partition { it.unknownWork }
        LazyColumnWithAction(
            contentPadding = contentPadding,
            actionLabel = stringResource(MR.strings.acervo_export_finish),
            onClickAction = onFinish,
        ) {
            item(key = "summary") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(MaterialTheme.padding.medium),
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                ) {
                    val isClean = report.error == null && report.leftOut.isEmpty()
                    Icon(
                        imageVector = if (isClean) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline,
                        contentDescription = null,
                        tint = if (isClean) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(40.dp),
                    )
                    Text(
                        text = stringResource(
                            when {
                                report.error != null -> MR.strings.acervo_export_stopped
                                report.sent == 0 -> MR.strings.acervo_export_none_sent
                                else -> MR.strings.acervo_export_done
                            },
                        ),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    report.error?.let { Text(text = it, color = MaterialTheme.colorScheme.error) }
                    Text(text = stringResource(MR.strings.acervo_export_result, report.sent, report.leftOut.size))
                    if (unknown.isNotEmpty()) {
                        Text(
                            text = stringResource(MR.strings.acervo_export_unknown_info),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (failed.isNotEmpty()) {
                        Button(onClick = { onSend(failed.map { AcervoExportJob.Choice(it.mangaId) }) }) {
                            Text(text = stringResource(MR.strings.acervo_export_retry, failed.size))
                        }
                    }
                    if (unknown.size > 1) {
                        OutlinedButton(
                            onClick = { onSend(unknown.map { AcervoExportJob.Choice(it.mangaId, titleOnly = true) }) },
                        ) {
                            Text(text = stringResource(MR.strings.acervo_export_all_title_only, unknown.size))
                        }
                    }
                }
            }
            items(report.leftOut, key = { it.mangaId }) { item ->
                Column(
                    modifier = Modifier.padding(
                        horizontal = MaterialTheme.padding.medium,
                        vertical = MaterialTheme.padding.small,
                    ),
                ) {
                    Text(text = item.title, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = item.reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (item.unknownWork) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small)) {
                            TextButton(onClick = { onPickWork(item) }) {
                                Text(text = stringResource(MR.strings.acervo_export_pick))
                            }
                            TextButton(
                                onClick = { onSend(listOf(AcervoExportJob.Choice(item.mangaId, titleOnly = true))) },
                            ) {
                                Text(text = stringResource(MR.strings.acervo_export_title_only))
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun CategoryFilter(categories: List<Category>, selectedId: Long?, onSelect: (Long?) -> Unit) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = MaterialTheme.padding.medium),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
        ) {
            FilterChip(
                selected = selectedId == null,
                onClick = { onSelect(null) },
                label = { Text(text = stringResource(MR.strings.all)) },
            )
            categories.forEach { category ->
                FilterChip(
                    selected = selectedId == category.id,
                    onClick = { onSelect(category.id) },
                    label = { Text(text = category.visualName) },
                )
            }
        }
    }

    @Composable
    private fun MangaItem(item: LibraryManga, isSelected: Boolean, onClick: () -> Unit) {
        Row(
            modifier = Modifier
                .selectedBackground(isSelected)
                .clickable(onClick = onClick)
                .padding(horizontal = MaterialTheme.padding.medium, vertical = MaterialTheme.padding.extraSmall)
                .height(56.dp),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.medium),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MangaCover.Square(
                modifier = Modifier.fillMaxHeight(),
                data = item.manga,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.manga.title,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = stringResource(MR.strings.acervo_export_read_count, item.readCount, item.totalChapters),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Checkbox(checked = isSelected, onCheckedChange = { onClick() })
        }
    }
}

private class AcervoExportScreenModel : StateScreenModel<AcervoExportScreenModel.State>(State.Loading) {

    fun load() {
        screenModelScope.launchIO {
            val items = AcervoExportJob.pendingManga().sortedBy { it.manga.title.lowercase() }
            val used = items.flatMap { it.categoryIds }.toSet()
            val categories = Injekt.get<GetCategories>().await().filter { it.id in used }
            mutableState.update { State.Ready(items, categories) }
        }
    }

    fun search(query: String?) = updateReady { it.copy(query = query) }

    fun filterByCategory(id: Long?) = updateReady { it.copy(categoryId = id) }

    fun toggle(id: Long) = updateReady {
        it.copy(selection = if (id in it.selection) it.selection - id else it.selection + id)
    }

    /** Only what the filters show; what was chosen under another filter stays chosen. */
    fun selectAll() = updateReady { state -> state.copy(selection = state.selection + state.visible.map { it.id }) }

    fun invertSelection() = updateReady { state ->
        val shown = state.visible.map { it.id }.toSet()
        state.copy(selection = (state.selection - shown) + (shown - state.selection))
    }

    private fun updateReady(change: (State.Ready) -> State.Ready) =
        mutableState.update { if (it is State.Ready) change(it) else it }

    sealed interface State {
        @Immutable
        data object Loading : State

        @Immutable
        data class Ready(
            val items: List<LibraryManga>,
            val categories: List<Category>,
            val selection: Set<Long> = emptySet(),
            val query: String? = null,
            val categoryId: Long? = null,
        ) : State {
            val visible: List<LibraryManga> = items.filter { item ->
                (categoryId == null || categoryId in item.categoryIds) &&
                    (query.isNullOrBlank() || item.manga.title.contains(query.trim(), ignoreCase = true))
            }
        }
    }
}

private val LibraryManga.categoryIds: List<Long>
    get() = categories.ifEmpty { listOf(Category.UNCATEGORIZED_ID) }
