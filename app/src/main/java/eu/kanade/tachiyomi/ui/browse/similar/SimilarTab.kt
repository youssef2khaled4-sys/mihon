package eu.kanade.tachiyomi.ui.browse.similar

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.components.TabContent
import eu.kanade.presentation.manga.components.MangaCover
import mihon.core.navigation.LocalNavigator
import mihon.core.navigation.MangaRoute
import tachiyomi.i18n.MR

/**
 * A Browse section built from what he already reads: the genres his library is made of, and the
 * titles the sources that publish those genres return for them.
 */
@Composable
fun similarTab(): TabContent {
    val navigator = LocalNavigator.current
    val viewModel = metroViewModel<SimilarBrowseViewModel>()
    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) { viewModel.load() }

    return TabContent(
        titleRes = MR.strings.label_similar,
        content = { contentPadding, _ ->
            Column(modifier = Modifier.fillMaxSize().padding(contentPadding)) {
                if (state.genres.isNotEmpty()) {
                    Text(
                        text = "على أساس اللي بتقراه: " + state.genres.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
                when {
                    state.loading && state.items.isEmpty() -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(16.dp),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Text("بدوّر في المصادر اللي عندك...", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    state.items.isEmpty() -> {
                        Text(
                            text = state.note ?: "",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                    else -> {
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(minSize = 104.dp),
                            contentPadding = PaddingValues(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(state.items, key = { it.id }) { manga ->
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { navigator.push(MangaRoute(manga.id)) },
                                ) {
                                    MangaCover.Book(
                                        data = manga.thumbnailUrl,
                                        modifier = Modifier.fillMaxWidth(),
                                        contentDescription = manga.title,
                                    )
                                    Text(
                                        text = manga.title,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(top = 4.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
    )
}
