package eu.kanade.presentation.manga.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import tachiyomi.domain.manga.model.Manga

/** What the "like this" row has: the titles found, whether it is still looking, and why it is empty. */
@Immutable
data class SimilarState(
    val items: List<Manga> = emptyList(),
    val loading: Boolean = false,
    val note: String? = null,
)

/**
 * Titles that share a genre with the one on screen, found through the genres the installed sources
 * publish themselves. Nothing is shown when there is nothing to show and nothing to explain.
 */
@Composable
fun SimilarTitlesRow(
    state: SimilarState,
    onOpen: (Manga) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state.items.isEmpty() && !state.loading && state.note == null) return

    Column(modifier = modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp)) {
        Text(
            text = "زي ده",
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        when {
            state.loading && state.items.isEmpty() -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text("بدوّر على حاجة شبهه في المصادر اللي عندك...", style = MaterialTheme.typography.bodySmall)
                }
            }
            state.items.isEmpty() -> {
                state.note?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
            else -> {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(state.items, key = { it.id }) { manga ->
                        Column(
                            modifier = Modifier
                                .width(96.dp)
                                .clickable { onOpen(manga) },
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
}
