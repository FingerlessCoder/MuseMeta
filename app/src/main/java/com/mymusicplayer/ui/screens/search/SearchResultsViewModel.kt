package com.mymusicplayer.ui.screens.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mymusicplayer.data.audio.MusicPlayerController
import com.mymusicplayer.domain.model.Album
import com.mymusicplayer.domain.model.Artist
import com.mymusicplayer.domain.model.Track
import com.mymusicplayer.domain.repository.MusicRepository
import com.mymusicplayer.domain.search.SearchMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

enum class SearchTab { ALL, TRACKS, ALBUMS, ARTISTS }

data class SearchResultsUiState(
    val isSearching: Boolean = false,
    val tracks: List<Track> = emptyList(),
    val albums: List<Album> = emptyList(),
    val artists: List<Artist> = emptyList(),
    val selectedTab: SearchTab = SearchTab.ALL,
    val currentQuery: String = "",
    val error: String? = null
) {
    val hasResults: Boolean get() = tracks.isNotEmpty() || albums.isNotEmpty() || artists.isNotEmpty()
}

/**
 * One consistent read of the whole library, used to rank a query against
 * tracks, albums and artists without three separate database round-trips.
 */
private data class LibrarySnapshot(
    val tracks: List<Track>,
    val albums: List<Album>,
    val artists: List<Artist>
)

class SearchResultsViewModel(
    private val query: String,
    private val musicRepository: MusicRepository,
    private val musicPlayerController: MusicPlayerController
) : ViewModel() {

    private val _uiState = MutableStateFlow(SearchResultsUiState())
    val uiState: StateFlow<SearchResultsUiState> = _uiState.asStateFlow()

    /**
     * Whole-library snapshot, awaited by [search].
     *
     * This used to be three separate `stateIn(..., emptyList())` caches that
     * [search] read with `first()`. A StateFlow replays its *initial* value to
     * the first collector without suspending, so the first search of every
     * ViewModel instance ranked against three empty lists and always showed
     * "No results found" — only a later query (e.g. after another debounce
     * tick) read the now-populated flows and worked. Combining the sources and
     * awaiting the first *real* emission (`filterNotNull`) fixes that without
     * re-querying the database on every search.
     */
    private val library: StateFlow<LibrarySnapshot?> = combine(
        musicRepository.getAllTracks("name"),
        musicRepository.getAllAlbums(),
        musicRepository.getAllArtists()
    ) { tracks, albums, artists -> LibrarySnapshot(tracks, albums, artists) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private var searchJob: Job? = null
    private var manualTab = false

    init {
        if (query.isNotBlank()) {
            search(query)
        }
    }

    fun selectTab(tab: SearchTab) {
        manualTab = true
        _uiState.value = _uiState.value.copy(selectedTab = tab)
    }

    fun updateQuery(newQuery: String) {
        if (newQuery.isNotBlank()) {
            search(newQuery)
        }
    }

    private fun search(query: String) {
        searchJob?.cancel()
        _uiState.value = SearchResultsUiState(
            isSearching = true,
            selectedTab = _uiState.value.selectedTab,
            currentQuery = query
        )
        searchJob = viewModelScope.launch {
            try {
                val tokens = SearchMatcher.tokenize(query)
                if (tokens.isEmpty()) {
                    _uiState.value = _uiState.value.copy(isSearching = false)
                    return@launch
                }

                val snapshot = library.filterNotNull().first()
                val albumsSnapshot = snapshot.albums
                val artistsSnapshot = snapshot.artists
                val tracksSnapshot = snapshot.tracks

                val matchedAlbums = SearchMatcher.rank(albumsSnapshot, query) {
                    "${it.title} ${it.albumArtist ?: ""}"
                }
                val matchedArtists = SearchMatcher.rank(artistsSnapshot, query) { it.name }
                val matchedTracks = SearchMatcher.rank(tracksSnapshot, query) { trackSearchText(it) }

                val normalizedQuery = SearchMatcher.normalize(query)
                val targetTab = if (manualTab) {
                    _uiState.value.selectedTab
                } else {
                    when {
                        matchedArtists.isNotEmpty() &&
                            matchedArtists.any { SearchMatcher.normalize(it.name) == normalizedQuery } -> SearchTab.ARTISTS
                        matchedAlbums.isNotEmpty() &&
                            matchedAlbums.any { SearchMatcher.normalize(it.title) == normalizedQuery } -> SearchTab.ALBUMS
                        else -> SearchTab.ALL
                    }
                }

                _uiState.value = _uiState.value.copy(
                    albums = matchedAlbums,
                    artists = matchedArtists,
                    tracks = matchedTracks,
                    selectedTab = targetTab,
                    isSearching = false
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isSearching = false, error = e.message)
            }
        }
    }

    /**
     * Searchable text for a track. Kept in sync with the identical builder in
     * MusicRepositoryImpl so repository and in-memory results match identically.
     */
    private fun trackSearchText(track: Track): String = buildString {
        append(track.title)
        if (track.artists.isNotEmpty()) {
            append(' ')
            append(track.artists.joinToString(" ") { it.name })
        }
        track.album?.let {
            append(' ')
            append(it.title)
        }
        track.album?.albumArtist?.let {
            append(' ')
            append(it)
        }
        track.rawArtistTag?.let {
            append(' ')
            append(it)
        }
    }

    fun playTrack(track: Track) {
        musicPlayerController.initialize()
        val queue = _uiState.value.tracks
        val trackIndex = queue.indexOfFirst { it.id == track.id }
        if (trackIndex >= 0 && queue.size > 1) {
            musicPlayerController.playFromQueue(
                trackPaths = queue.map { it.filePath },
                startIndex = trackIndex,
                trackIds = queue.map { it.id },
                titles = queue.map { it.title },
                artists = queue.map { it.artists.joinToString(" · ") { artist -> artist.name } },
                albumArtPaths = queue.map { it.album?.artPath },
                albums = queue.map { it.album?.title }
            )
        } else {
            musicPlayerController.play(
                track.filePath, track.id,
                title = track.title,
                artist = track.artists.joinToString(" · ") { it.name },
                albumArtPath = track.album?.artPath,
                album = track.album?.title
            )
        }
    }
}
