package eu.kanade.presentation.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Verified
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import yomudoom.feature.characters.CharacterImage
import yomudoom.feature.characters.CharacterImageRepository
import yomudoom.feature.characters.CharacterNameMatcher
import yomudoom.feature.characters.CharacterWork
import yomudoom.feature.characters.WorkCharacter

/**
 * Reader tool: type the name of a character of the work being read and see only images of
 * that character. See [CharacterImageRepository] for how results are kept to that work.
 */
@Composable
fun CharacterImageSearchDialog(
    mangaId: Long,
    mangaTitle: String,
    onDismissRequest: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val state = remember(mangaId) { CharacterSearchState(mangaId, mangaTitle, scope) }
    LaunchedEffect(state) { state.start() }

    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize().systemBarsPadding()) {
                Header(state = state, onClose = onDismissRequest)
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    Body(state = state)
                }
            }
        }
    }

    state.viewerImage?.let { image ->
        ImageViewer(image = image, onDismissRequest = { state.viewerImage = null })
    }
}

private class CharacterSearchState(
    private val mangaId: Long,
    val mangaTitle: String,
    private val scope: CoroutineScope,
    private val repository: CharacterImageRepository = CharacterImageRepository(),
) {
    var loadingWork by mutableStateOf(true)
    var workCandidates by mutableStateOf<List<CharacterWork>>(emptyList())
    var work by mutableStateOf<CharacterWork?>(null)
    var pickingWork by mutableStateOf(false)
    var workQuery by mutableStateOf(mangaTitle)

    var loadingCharacters by mutableStateOf(false)
    var characters by mutableStateOf<List<WorkCharacter>>(emptyList())

    var query by mutableStateOf("")
    var matches by mutableStateOf<List<WorkCharacter>?>(null)
    var character by mutableStateOf<WorkCharacter?>(null)

    var loadingImages by mutableStateOf(false)
    var images by mutableStateOf<List<CharacterImage>>(emptyList())
    var viewerImage by mutableStateOf<CharacterImage?>(null)

    /** Anti-spoiler: only the main portrait is shown until the user reveals the others. */
    var revealedImages by mutableStateOf<Set<String>>(emptySet())
    var revealAll by mutableStateOf(false)

    fun isHidden(image: CharacterImage): Boolean = !image.primary && !revealAll && image.url !in revealedImages

    var error by mutableStateOf<String?>(null)

    private var job: Job? = null

    fun start() {
        if (work != null || workCandidates.isNotEmpty()) return
        job = scope.launch {
            loadingWork = true
            val candidates = runCatching { repository.resolveWorks(mangaId, mangaTitle) }.getOrDefault(emptyList())
            workCandidates = candidates
            loadingWork = false
            val best = candidates.firstOrNull()
            if (best != null && repository.isStrictMatch(mangaTitle, best)) {
                selectWork(best)
            } else {
                pickingWork = true
                if (candidates.isEmpty()) error = NO_CONNECTION_OR_WORK
            }
        }
    }

    fun searchWork() {
        val text = workQuery.trim()
        if (text.isEmpty()) return
        job?.cancel()
        job = scope.launch {
            loadingWork = true
            error = null
            workCandidates = runCatching { repository.searchWorks(text) }.getOrDefault(emptyList())
            loadingWork = false
            if (workCandidates.isEmpty()) error = "Nenhuma obra encontrada para \"$text\"."
        }
    }

    fun selectWork(selected: CharacterWork, fromUser: Boolean = false) {
        if (fromUser && mangaId > 0) {
            repository.saveSelectedWork(mangaId, selected)
        }
        work = selected.copy(confirmed = selected.confirmed || fromUser)
        pickingWork = false
        character = null
        matches = null
        images = emptyList()
        error = null
        job?.cancel()
        job = scope.launch {
            loadingCharacters = true
            val full = runCatching {
                repository.charactersOf(selected) { partial ->
                    withContext(Dispatchers.Main) {
                        characters = partial
                        if (query.isNotBlank()) {
                            matches = CharacterNameMatcher.search(query.trim(), partial)
                        }
                    }
                }
            }.getOrDefault(emptyList())
            if (full.isNotEmpty()) {
                characters = full
            }
            loadingCharacters = false
            if (characters.isEmpty()) {
                error = "Não foi possível carregar os personagens desta obra. Verifique a conexão."
            } else if (query.isNotBlank()) {
                matches = CharacterNameMatcher.search(query.trim(), characters)
            }
        }
    }

    fun onQueryChange(newQuery: String) {
        query = newQuery
        error = null
        val text = newQuery.trim()
        if (text.isEmpty()) {
            matches = null
        } else if (characters.isNotEmpty()) {
            matches = CharacterNameMatcher.search(text, characters)
        }
        if (character != null) {
            character = null
            images = emptyList()
        }
    }

    fun search() {
        val text = query.trim()
        if (text.isEmpty() || characters.isEmpty()) return
        error = null
        val found = CharacterNameMatcher.search(text, characters)
        matches = found
        character = null
        images = emptyList()
        if (found.size == 1) selectCharacter(found.first())
    }

    fun selectCharacter(selected: WorkCharacter) {
        character = selected
        images = emptyList()
        revealedImages = emptySet()
        revealAll = false
        job?.cancel()
        job = scope.launch {
            loadingImages = true
            images = runCatching { repository.imagesOf(selected, work) }.getOrDefault(emptyList())
            loadingImages = false
        }
    }

    fun back() {
        when {
            character != null -> {
                character = null
                images = emptyList()
            }
            pickingWork && work != null -> pickingWork = false
        }
    }

    val canGoBack: Boolean
        get() = character != null || (pickingWork && work != null)

    companion object {
        const val NO_CONNECTION_OR_WORK =
            "Não encontrei esta obra no AniList/MyAnimeList. Busque pelo nome original (ex.: em inglês ou romaji)."
    }
}

@Composable
private fun Header(state: CharacterSearchState, onClose: () -> Unit) {
    Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (state.canGoBack) {
                IconButton(onClick = state::back) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Voltar")
                }
            }
            Text(
                text = "Personagens",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f).padding(start = 8.dp),
            )
            IconButton(onClick = onClose) {
                Icon(Icons.Outlined.Close, contentDescription = "Fechar")
            }
        }

        val work = state.work
        if (work != null && !state.pickingWork) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (work.confirmed) {
                    Icon(
                        Icons.Outlined.Verified,
                        contentDescription = "Obra confirmada pelo rastreador",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                }
                Text(
                    text = "Obra: ${work.title}",
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { state.pickingWork = true }) { Text("Trocar") }
            }

            OutlinedTextField(
                value = state.query,
                onValueChange = state::onQueryChange,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                singleLine = true,
                placeholder = { Text("Filtrar personagem pelo nome") },
                trailingIcon = {
                    IconButton(onClick = state::search) {
                        Icon(Icons.Outlined.Search, contentDescription = "Buscar")
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { state.search() }),
            )
            if (state.loadingCharacters) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun Body(state: CharacterSearchState) {
    val character = state.character
    val matches = state.matches
    val isFiltering = state.query.isNotBlank()
    when {
        state.loadingWork && !state.pickingWork -> Loading("Identificando a obra…")
        state.pickingWork -> WorkPicker(state)
        state.error != null && state.characters.isEmpty() -> Message(state.error!!)
        character != null -> CharacterImages(state, character)
        state.loadingCharacters && state.characters.isEmpty() -> Loading("Carregando personagens…")
        isFiltering && matches.orEmpty().isEmpty() ->
            Message("Nenhum personagem chamado \"${state.query.trim()}\" nesta obra.")
        else -> {
            val displayed = if (isFiltering) matches.orEmpty() else state.characters
            val header = if (isFiltering) {
                "${displayed.size} encontrados"
            } else {
                "Personagens de ${state.work?.title ?: "esta obra"} (${displayed.size})"
            }
            CharacterList(displayed, header = header, onClick = state::selectCharacter)
        }
    }
}

@Composable
private fun WorkPicker(state: CharacterSearchState) {
    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Text(
            text = "Qual destas é a obra que você está lendo?",
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(vertical = 8.dp),
        )
        OutlinedTextField(
            value = state.workQuery,
            onValueChange = { state.workQuery = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            placeholder = { Text("Nome da obra") },
            trailingIcon = {
                IconButton(onClick = state::searchWork) {
                    Icon(Icons.Outlined.Search, contentDescription = "Buscar obra")
                }
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { state.searchWork() }),
        )
        Spacer(Modifier.height(8.dp))
        when {
            state.loadingWork -> Loading("Buscando obras…")
            state.workCandidates.isEmpty() -> Message(state.error ?: CharacterSearchState.NO_CONNECTION_OR_WORK)
            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.workCandidates, key = { "${it.anilistId}:${it.malId}" }) { work ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { state.selectWork(work, fromUser = true) }
                            .padding(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AsyncImage(
                            model = work.coverUrl,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.width(48.dp).aspectRatio(0.7f).clip(RoundedCornerShape(4.dp)),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(work.title, style = MaterialTheme.typography.bodyLarge, maxLines = 2)
                            val subtitle = listOfNotNull(
                                work.format,
                                work.altTitles.firstOrNull { it != work.title },
                            ).joinToString(" · ")
                            if (subtitle.isNotEmpty()) {
                                Text(
                                    subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CharacterList(
    characters: List<WorkCharacter>,
    header: String,
    onClick: (WorkCharacter) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Text(
                header,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(vertical = 8.dp),
            )
        }
        items(characters, key = { "${it.anilistId}:${it.malId}:${it.name}" }) { character ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { onClick(character) }
                    .padding(vertical = 6.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Initial monogram avoids loading/exposing character portraits before selection (spoiler guard).
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = character.name.firstOrNull()?.uppercaseChar()?.toString() ?: "?",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(12.dp))
                CharacterTitle(character)
            }
        }
    }
}

@Composable
private fun CharacterTitle(character: WorkCharacter) {
    Column {
        Text(character.name, style = MaterialTheme.typography.titleMedium)
        val details = listOfNotNull(character.nativeName, roleLabel(character.role)).joinToString(" · ")
        if (details.isNotEmpty()) Text(details, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun CharacterImages(state: CharacterSearchState, character: WorkCharacter) {
    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Box(modifier = Modifier.padding(vertical = 8.dp)) { CharacterTitle(character) }
        character.description?.let { desc ->
            var expanded by remember(character.anilistId, character.malId) { mutableStateOf(false) }
            var hasOverflow by remember(character.anilistId, character.malId) { mutableStateOf(false) }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                    .clickable(enabled = hasOverflow || expanded) { expanded = !expanded }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    text = desc,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = if (expanded) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = { result ->
                        if (!expanded) hasOverflow = result.hasVisualOverflow
                    },
                )
                if (hasOverflow || expanded) {
                    Text(
                        text = if (expanded) "Ver menos" else "Ver mais",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }
        when {
            state.loadingImages -> Loading("Buscando imagens…")
            state.images.isEmpty() -> Message("Nenhuma imagem cadastrada para este personagem.")
            else -> {
                val hiddenCount = state.images.count(state::isHidden)
                if (hiddenCount > 0) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "$hiddenCount imagens ocultas: podem ter spoiler. Toque para revelar.",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { state.revealAll = true }) { Text("Mostrar todas") }
                    }
                }
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(110.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(state.images, key = { it.url }) { image ->
                        val tileModifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(0.7f)
                            .clip(RoundedCornerShape(6.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                        if (state.isHidden(image)) {
                            // The image is not even loaded until revealed, so nothing can leak through.
                            Column(
                                modifier = tileModifier.clickable {
                                    state.revealedImages = state.revealedImages + image.url
                                },
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                Icon(Icons.Outlined.VisibilityOff, contentDescription = null)
                                Spacer(Modifier.height(4.dp))
                                Text("Pode ter spoiler", style = MaterialTheme.typography.labelSmall)
                            }
                        } else {
                            AsyncImage(
                                model = image.url,
                                contentDescription = character.name,
                                contentScale = ContentScale.Crop,
                                modifier = tileModifier.clickable { state.viewerImage = image },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ImageViewer(image: CharacterImage, onDismissRequest: () -> Unit) {
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .clickable(onClick = onDismissRequest),
            contentAlignment = Alignment.Center,
        ) {
            AsyncImage(
                model = image.url,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
            Text(
                text = "Fonte: ${image.source}",
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp).systemBarsPadding(),
            )
        }
    }
}

@Composable
private fun Loading(text: String) {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator()
        Spacer(Modifier.height(12.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Message(text: String) {
    Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

private fun roleLabel(role: String?): String? = when (role?.uppercase()) {
    "MAIN" -> "Principal"
    "SUPPORTING" -> "Secundário"
    "BACKGROUND" -> "Figurante"
    else -> null
}
