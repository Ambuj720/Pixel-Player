package com.example.ui.viewmodel

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.audio.AudioEngine
import com.example.audio.PlaybackProgress
import com.example.audio.PlaybackState
import com.example.data.MusicRepository
import com.example.data.local.UserPreferences
import com.example.data.local.UserPreferencesRepository
import com.example.data.model.AlbumGroup
import com.example.data.model.ArtistGroup
import com.example.data.model.AtmosProfile
import com.example.data.model.ColorPreset
import com.example.data.model.EqPreset
import com.example.data.model.EqState
import com.example.data.model.FlacHardwareState
import com.example.data.model.LibraryTab
import com.example.data.model.NavDestination
import com.example.data.model.Playlist
import com.example.data.model.RepeatMode
import com.example.data.model.SleepTimerState
import com.example.data.model.SortOption
import com.example.data.model.SpatialAudioState
import com.example.data.model.ThemeMode
import com.example.data.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class LibraryUiFilters(
    val searchQuery: String = "",
    val activeTab: LibraryTab = LibraryTab.SONGS,
    val sortOption: SortOption = SortOption.DATE_ADDED,
    val isGridView: Boolean = false,
    val selectedGenre: String? = null,
    val selectedArtistFilter: String? = null,
    val selectedAlbumFilter: String? = null
)

/**
 * Precomputed, immutable library snapshot built off the main thread in a single pass
 * so Compose reads (albums, artists, shelves, track lookup, total duration) are O(1).
 */
data class LibrarySnapshot(
    val tracks: List<Track> = emptyList(),
    val tracksById: Map<String, Track> = emptyMap(),
    val recentlyPlayed: List<Track> = emptyList(),
    val mostPlayed: List<Track> = emptyList(),
    val recentlyAdded: List<Track> = emptyList(),
    val favorites: List<Track> = emptyList(),
    val genres: List<String> = emptyList(),
    val albums: List<AlbumGroup> = emptyList(),
    val artists: List<ArtistGroup> = emptyList(),
    val totalDurationMs: Long = 0L
)

data class PlayerUiState(
    val tracks: List<Track> = emptyList(),
    val tracksById: Map<String, Track> = emptyMap(),
    val recentlyPlayed: List<Track> = emptyList(),
    val mostPlayed: List<Track> = emptyList(),
    val recentlyAdded: List<Track> = emptyList(),
    val favorites: List<Track> = emptyList(),
    val genres: List<String> = emptyList(),
    val albums: List<AlbumGroup> = emptyList(),
    val artists: List<ArtistGroup> = emptyList(),
    val totalDurationMs: Long = 0L,
    val filteredTracks: List<Track> = emptyList(),
    val playlists: List<Playlist> = emptyList(),
    val playback: PlaybackState = PlaybackState(),
    val eqState: EqState = EqState(),
    val spatialAudio: SpatialAudioState = SpatialAudioState(),
    val flacHardware: FlacHardwareState = FlacHardwareState(),
    val preferences: UserPreferences = UserPreferences(),
    val sleepTimer: SleepTimerState = SleepTimerState(),
    val filters: LibraryUiFilters = LibraryUiFilters(),
    val activeDestination: NavDestination = NavDestination.HOME,
    val selectedPlaylistId: String? = null,
    val isNowPlayingExpanded: Boolean = false,
    val isImporting: Boolean = false,
    val isScanningDevice: Boolean = false,
    val preferencesLoaded: Boolean = false,
    val statusBanner: String? = null
)

private const val HOME_SHELF_LIMIT = 12

/**
 * Maintains a descending Top-K list in O(K) per insertion without allocating/sorting all N items.
 * For K = 12, total work across N tracks is strictly O(N) time and O(1) extra space.
 */
private inline fun insertTopK(
    target: ArrayList<Track>,
    candidate: Track,
    limit: Int,
    crossinline keyOf: (Track) -> Long
) {
    val candidateKey = keyOf(candidate)
    if (target.size == limit && candidateKey <= keyOf(target[limit - 1])) return
    var insertPos = target.size
    while (insertPos > 0 && candidateKey > keyOf(target[insertPos - 1])) {
        insertPos--
    }
    if (insertPos < limit) {
        if (target.size == limit) {
            target.removeAt(limit - 1)
        }
        target.add(insertPos, candidate)
    }
}

private val CASE_INSENSITIVE_TRACK_TITLE = compareBy<Track, String>(String.CASE_INSENSITIVE_ORDER) { it.title }
private val CASE_INSENSITIVE_TRACK_ARTIST = compareBy<Track, String>(String.CASE_INSENSITIVE_ORDER) { it.artist }
private val CASE_INSENSITIVE_ALBUM_NAME = compareBy<AlbumGroup, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
private val CASE_INSENSITIVE_ARTIST_NAME = compareBy<ArtistGroup, String>(String.CASE_INSENSITIVE_ORDER) { it.name }

private fun buildLibrarySnapshot(tracks: List<Track>): LibrarySnapshot {
    if (tracks.isEmpty()) return LibrarySnapshot()

    val mapCapacity = ((tracks.size / 0.75f).toInt() + 1).coerceAtLeast(16)
    val tracksById = HashMap<String, Track>(mapCapacity)
    val favorites = ArrayList<Track>()
    val recentlyPlayed = ArrayList<Track>(HOME_SHELF_LIMIT)
    val mostPlayed = ArrayList<Track>(HOME_SHELF_LIMIT)
    val recentlyAdded = ArrayList<Track>(HOME_SHELF_LIMIT)
    val genreSet = HashSet<String>()
    val albumBuckets = LinkedHashMap<String, ArrayList<Track>>()
    val artistBuckets = LinkedHashMap<String, ArrayList<Track>>()
    var totalDuration = 0L

    for (track in tracks) {
        tracksById[track.id] = track
        totalDuration += track.durationMs
        if (track.isFavorite) favorites.add(track)
        if (track.lastPlayedAt != null) {
            insertTopK(recentlyPlayed, track, HOME_SHELF_LIMIT) { it.lastPlayedAt ?: 0L }
        }
        if (track.playCount > 0) {
            insertTopK(mostPlayed, track, HOME_SHELF_LIMIT) { it.playCount.toLong() }
        }
        insertTopK(recentlyAdded, track, HOME_SHELF_LIMIT) { it.dateAdded }
        genreSet.add(track.genre)
        albumBuckets.getOrPut(track.album) { ArrayList() }.add(track)
        artistBuckets.getOrPut(track.artist) { ArrayList() }.add(track)
    }

    val genres = genreSet.sortedWith(String.CASE_INSENSITIVE_ORDER)

    val albums = albumBuckets.entries.map { (albumName, albumTracks) ->
        val lead = albumTracks[0]
        AlbumGroup(
            name = albumName,
            artist = lead.artist,
            artworkPath = albumTracks.firstNotNullOfOrNull { it.artworkPath },
            seedColor = albumTracks.firstNotNullOfOrNull { it.artworkSeedColor },
            tracks = albumTracks
        )
    }.sortedWith(CASE_INSENSITIVE_ALBUM_NAME)

    val artists = artistBuckets.entries.map { (artistName, artistTracks) ->
        val albumNames = HashSet<String>(artistTracks.size)
        for (t in artistTracks) albumNames.add(t.album)
        ArtistGroup(
            name = artistName,
            artworkPath = artistTracks.firstNotNullOfOrNull { it.artworkPath },
            seedColor = artistTracks.firstNotNullOfOrNull { it.artworkSeedColor },
            tracks = artistTracks,
            albumCount = albumNames.size
        )
    }.sortedWith(CASE_INSENSITIVE_ARTIST_NAME)

    return LibrarySnapshot(
        tracks = tracks,
        tracksById = tracksById,
        recentlyPlayed = recentlyPlayed,
        mostPlayed = mostPlayed,
        recentlyAdded = recentlyAdded,
        favorites = favorites,
        genres = genres,
        albums = albums,
        artists = artists,
        totalDurationMs = totalDuration
    )
}

private fun computeFilteredTracks(tracks: List<Track>, filters: LibraryUiFilters): List<Track> {
    if (tracks.isEmpty()) return emptyList()
    val q = filters.searchQuery.trim()
    val hasQuery = q.isNotEmpty()
    val favOnly = filters.activeTab == LibraryTab.FAVORITES
    val genre = filters.selectedGenre
    val artist = filters.selectedArtistFilter
    val album = filters.selectedAlbumFilter

    val base = if (!hasQuery && !favOnly && genre == null && artist == null && album == null) {
        tracks
    } else {
        tracks.filter { track ->
            (!favOnly || track.isFavorite) &&
                (genre == null || track.genre == genre) &&
                (artist == null || track.artist == artist) &&
                (album == null || track.album == album) &&
                (!hasQuery ||
                    track.title.contains(q, ignoreCase = true) ||
                    track.artist.contains(q, ignoreCase = true) ||
                    track.album.contains(q, ignoreCase = true) ||
                    track.genre.contains(q, ignoreCase = true))
        }
    }

    return when (filters.sortOption) {
        SortOption.TITLE -> base.sortedWith(CASE_INSENSITIVE_TRACK_TITLE)
        SortOption.ARTIST -> base.sortedWith(CASE_INSENSITIVE_TRACK_ARTIST)
        SortOption.DATE_ADDED -> base.sortedByDescending { it.dateAdded }
        SortOption.DURATION -> base.sortedByDescending { it.durationMs }
        SortOption.MOST_PLAYED -> base.sortedByDescending { it.playCount }
    }
}

class PlayerViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = MusicRepository(application)
    private val preferencesRepo = UserPreferencesRepository(application)
    private val audioEngine = AudioEngine(application)

    /** High-frequency playback progress isolated from PlayerUiState to prevent 4Hz full-tree recompositions. */
    val playbackProgress: StateFlow<PlaybackProgress> = audioEngine.playbackProgress

    private val _filters = MutableStateFlow(LibraryUiFilters())
    private val _activeDestination = MutableStateFlow(NavDestination.HOME)
    private val _selectedPlaylistId = MutableStateFlow<String?>(null)
    private val _isNowPlayingExpanded = MutableStateFlow(false)
    private val _isImporting = MutableStateFlow(false)
    private val _isScanningDevice = MutableStateFlow(false)
    private val _preferencesLoaded = MutableStateFlow(false)
    private val _statusBanner = MutableStateFlow<String?>(null)
    private val _sleepTimer = MutableStateFlow(SleepTimerState())

    private var sleepTimerJob: Job? = null
    private var sessionRestored = false

    private data class UiNavOverlay(
        val filters: LibraryUiFilters,
        val destination: NavDestination,
        val playlistId: String?,
        val expanded: Boolean,
        val importing: Boolean,
        val scanning: Boolean,
        val prefsLoaded: Boolean,
        val banner: String?
    )

    // Single shared upstream Room track flow eliminates duplicate SQLite queries & entity-to-domain mappings
    private val sharedTracksFlow = repository.tracks
        .flowOn(Dispatchers.Default)
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), replay = 1)

    private val librarySnapshotFlow = sharedTracksFlow
        .map(::buildLibrarySnapshot)
        .flowOn(Dispatchers.Default)
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), replay = 1)

    private val filteredTracksFlow = combine(
        sharedTracksFlow,
        _filters,
        ::computeFilteredTracks
    ).flowOn(Dispatchers.Default)

    private val navOverlayFlow = combine(
        _filters,
        _activeDestination,
        _selectedPlaylistId,
        _isNowPlayingExpanded,
        _isImporting,
        _isScanningDevice,
        _preferencesLoaded,
        _statusBanner
    ) { arr ->
        UiNavOverlay(
            filters = arr[0] as LibraryUiFilters,
            destination = arr[1] as NavDestination,
            playlistId = arr[2] as String?,
            expanded = arr[3] as Boolean,
            importing = arr[4] as Boolean,
            scanning = arr[5] as Boolean,
            prefsLoaded = arr[6] as Boolean,
            banner = arr[7] as String?
        )
    }

    private data class AudioAndPrefsBundle(
        val playback: PlaybackState,
        val eqState: EqState,
        val spatialAudio: SpatialAudioState,
        val flacHardware: FlacHardwareState,
        val prefs: UserPreferences,
        val sleep: SleepTimerState
    )

    private val dspControllersFlow = combine(
        audioEngine.equalizerController.state,
        audioEngine.spatialAudioController.state,
        audioEngine.flacHardwareController.state
    ) { eq, spatial, flac -> Triple(eq, spatial, flac) }

    private val audioAndPrefsFlow = combine(
        audioEngine.playbackState,
        dspControllersFlow,
        preferencesRepo.preferences,
        _sleepTimer
    ) { playback, dsp, prefs, sleep ->
        AudioAndPrefsBundle(playback, dsp.first, dsp.second, dsp.third, prefs, sleep)
    }

    val uiState: StateFlow<PlayerUiState> = combine(
        librarySnapshotFlow,
        filteredTracksFlow,
        repository.playlists,
        audioAndPrefsFlow,
        navOverlayFlow
    ) { snapshot, filtered, playlists, audioPrefs, overlay ->
        PlayerUiState(
            tracks = snapshot.tracks,
            tracksById = snapshot.tracksById,
            recentlyPlayed = snapshot.recentlyPlayed,
            mostPlayed = snapshot.mostPlayed,
            recentlyAdded = snapshot.recentlyAdded,
            favorites = snapshot.favorites,
            genres = snapshot.genres,
            albums = snapshot.albums,
            artists = snapshot.artists,
            totalDurationMs = snapshot.totalDurationMs,
            filteredTracks = filtered,
            playlists = playlists,
            playback = audioPrefs.playback,
            eqState = audioPrefs.eqState,
            spatialAudio = audioPrefs.spatialAudio,
            flacHardware = audioPrefs.flacHardware,
            preferences = audioPrefs.prefs,
            sleepTimer = audioPrefs.sleep,
            filters = overlay.filters,
            activeDestination = overlay.destination,
            selectedPlaylistId = overlay.playlistId,
            isNowPlayingExpanded = overlay.expanded,
            isImporting = overlay.importing,
            isScanningDevice = overlay.scanning,
            preferencesLoaded = overlay.prefsLoaded,
            statusBanner = overlay.banner
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = PlayerUiState()
    )

    init {
        audioEngine.onTrackStarted = { track ->
            viewModelScope.launch {
                repository.recordPlayback(track.id)
            }
        }
        audioEngine.onSessionCheckpoint = { trackId, positionMs, queueIds ->
            viewModelScope.launch {
                preferencesRepo.savePlaybackSession(trackId, positionMs, queueIds)
            }
        }

        // Apply saved preferences & restore last session cleanly
        viewModelScope.launch {
            val prefs = preferencesRepo.preferences.first()
            audioEngine.setPlaybackSpeed(prefs.playbackSpeed)
            audioEngine.setRepeatMode(prefs.repeatMode)
            audioEngine.setShuffleEnabled(prefs.shuffleEnabled)
            audioEngine.setVolume(prefs.volume)
            audioEngine.equalizerController.applySavedState(
                enabled = prefs.eqEnabled,
                presetName = prefs.eqPreset,
                bandLevelsMb = prefs.eqBandsMb
            )
            audioEngine.spatialAudioController.applySavedState(
                enabled = prefs.dolbyAtmosEnabled,
                profile = prefs.atmosProfile,
                virtualizerStrength = prefs.spatialVirtualizerStrength,
                bassBoostStrength = prefs.bassBoostStrength
            )
            audioEngine.setHardwareFlacEnabled(prefs.hardwareFlacEnabled)
            audioEngine.setSpatializationEnabled(prefs.dolbyAtmosEnabled)
            _preferencesLoaded.value = true
        }

        // Sync Room metadata updates (like favorite / lyrics changes) into active queue & restore last session
        // Reuses precomputed snapshot.tracksById instead of rebuilding duplicate HashMaps on Main thread
        viewModelScope.launch {
            librarySnapshotFlow.collect { snapshot ->
                audioEngine.updateTrackMetadataInQueue(snapshot.tracksById)
                if (!sessionRestored && snapshot.tracks.isNotEmpty()) {
                    sessionRestored = true
                    restoreLastPlaybackSession(snapshot.tracks, snapshot.tracksById)
                }
            }
        }
    }

    private suspend fun restoreLastPlaybackSession(tracks: List<Track>, byId: Map<String, Track>) {
        if (audioEngine.playbackState.value.queue.isNotEmpty()) return
        val prefs = preferencesRepo.preferences.first()
        val savedQueue = prefs.lastQueueIds.mapNotNull { byId[it] }
        val queueToLoad = if (savedQueue.isNotEmpty()) savedQueue else tracks
        val targetIdx = prefs.lastTrackId?.let { id ->
            queueToLoad.indexOfFirst { it.id == id }
        }?.takeIf { it >= 0 } ?: 0

        val targetTrack = queueToLoad[targetIdx]
        val accessible = repository.verifyTrackAvailable(targetTrack.uriString)
        if (accessible) {
            audioEngine.playQueue(
                tracks = queueToLoad,
                startIndex = targetIdx,
                startPositionMs = prefs.lastPositionMs.coerceAtMost(targetTrack.durationMs),
                autoPlay = false
            )
        }
    }

    // --- Navigation ---
    fun selectDestination(dest: NavDestination) {
        _activeDestination.value = dest
        if (dest != NavDestination.PLAYLISTS) {
            _selectedPlaylistId.value = null
        }
    }

    fun openPlaylist(playlistId: String) {
        _selectedPlaylistId.value = playlistId
        _activeDestination.value = NavDestination.PLAYLISTS
    }

    fun closePlaylistDetail() {
        _selectedPlaylistId.value = null
    }

    fun openNowPlaying() {
        _isNowPlayingExpanded.value = true
    }

    fun collapseNowPlaying() {
        _isNowPlayingExpanded.value = false
    }

    fun openLibraryFilteredByArtist(artist: String) {
        _filters.update {
            it.copy(
                activeTab = LibraryTab.SONGS,
                selectedArtistFilter = artist,
                selectedAlbumFilter = null,
                selectedGenre = null
            )
        }
        _activeDestination.value = NavDestination.LIBRARY
    }

    fun openLibraryFilteredByAlbum(album: String) {
        _filters.update {
            it.copy(
                activeTab = LibraryTab.SONGS,
                selectedAlbumFilter = album,
                selectedArtistFilter = null,
                selectedGenre = null
            )
        }
        _activeDestination.value = NavDestination.LIBRARY
    }

    // --- Importing & Local Demo Samples ---
    fun importAudioUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _isImporting.value = true
            val added = repository.importUris(uris)
            _isImporting.value = false
            showBanner(
                if (added > 0) "Imported $added audio ${if (added == 1) "track" else "tracks"} to your local library"
                else "Selected files are already in your library or unsupported"
            )
        }
    }

    fun generateLocalDemoTracks() {
        viewModelScope.launch {
            _isImporting.value = true
            val count = repository.generateLocalDemoTracks()
            _isImporting.value = false
            showBanner("Created $count local studio WAV tracks ready for playback")
        }
    }

    fun scanDeviceAudio(isAutomatic: Boolean = false) {
        if (_isScanningDevice.value) return
        viewModelScope.launch {
            _isScanningDevice.value = true
            val added = repository.scanDeviceAudio()
            preferencesRepo.setInitialAutoScanCompleted(true)
            _isScanningDevice.value = false
            when {
                added > 0 -> showBanner(
                    "Found $added supported audio ${if (added == 1) "file" else "files"} on your device"
                )
                !isAutomatic -> showBanner("Library is up to date — no new supported audio files found")
            }
        }
    }

    fun markInitialAutoScanHandled() {
        viewModelScope.launch {
            preferencesRepo.setInitialAutoScanCompleted(true)
        }
    }

    // --- Playback Controls ---
    fun playTrack(track: Track, contextList: List<Track> = uiState.value.tracks) {
        viewModelScope.launch {
            val available = repository.verifyTrackAvailable(track.uriString)
            if (!available) {
                showBanner("\"${track.title}\" is no longer accessible on device storage")
                return@launch
            }
            val foundIndex = contextList.indexOfFirst { it.id == track.id }
            val list = if (foundIndex >= 0) contextList else listOf(track)
            val index = if (foundIndex >= 0) foundIndex else 0
            audioEngine.playQueue(list, index, autoPlay = true)
        }
    }

    fun playAll(tracks: List<Track>, shuffle: Boolean = false) {
        if (tracks.isEmpty()) return
        val ordered = if (shuffle) tracks.shuffled() else tracks
        viewModelScope.launch {
            if (shuffle) {
                audioEngine.setShuffleEnabled(true)
                preferencesRepo.setShuffleEnabled(true)
            }
            audioEngine.playQueue(ordered, 0, autoPlay = true)
        }
    }

    fun togglePlayPause() = audioEngine.togglePlayPause()
    fun nextTrack() = audioEngine.next()
    fun previousTrack() = audioEngine.previous()
    fun seekTo(positionMs: Long) = audioEngine.seekTo(positionMs)
    fun seekBy(deltaMs: Long) = audioEngine.seekBy(deltaMs)
    fun jumpToQueueIndex(index: Int) = audioEngine.jumpToQueueIndex(index)
    fun addToQueue(track: Track) {
        audioEngine.addToQueue(track)
        showBanner("Added \"${track.title}\" to queue")
    }

    fun playNextInQueue(track: Track) {
        audioEngine.playNextInQueue(track)
        showBanner("\"${track.title}\" will play next")
    }

    fun removeFromQueue(index: Int) = audioEngine.removeFromQueue(index)
    fun moveQueueItem(from: Int, to: Int) = audioEngine.moveQueueItem(from, to)

    fun toggleShuffle() {
        val next = !uiState.value.playback.shuffleEnabled
        audioEngine.setShuffleEnabled(next)
        viewModelScope.launch { preferencesRepo.setShuffleEnabled(next) }
    }

    fun cycleRepeatMode() {
        val next = when (uiState.value.playback.repeatMode) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        audioEngine.setRepeatMode(next)
        viewModelScope.launch { preferencesRepo.setRepeatMode(next) }
    }

    fun setPlaybackSpeed(speed: Float) {
        audioEngine.setPlaybackSpeed(speed)
        viewModelScope.launch { preferencesRepo.setPlaybackSpeed(speed) }
    }

    fun setVolume(volume: Float) {
        audioEngine.setVolume(volume)
        viewModelScope.launch { preferencesRepo.setVolume(volume) }
    }

    fun toggleMute() = audioEngine.toggleMute()

    fun clearPlaybackError() = audioEngine.clearError()

    // --- Track Actions ---
    fun toggleFavorite(track: Track) {
        viewModelScope.launch {
            repository.toggleFavorite(track.id, track.isFavorite)
        }
    }

    fun updateTrackLyrics(trackId: String, lyrics: String) {
        viewModelScope.launch {
            repository.updateLyrics(trackId, lyrics)
            showBanner("Lyrics saved")
        }
    }

    fun deleteTrack(track: Track) {
        viewModelScope.launch {
            val queueIdx = uiState.value.playback.queue.indexOfFirst { it.id == track.id }
            if (queueIdx >= 0) {
                audioEngine.removeFromQueue(queueIdx)
            }
            repository.deleteTrack(track.id)
            showBanner("Removed \"${track.title}\" from library")
        }
    }

    // --- Playlists ---
    fun createPlaylist(name: String, description: String, initialTrackId: String? = null) {
        viewModelScope.launch {
            repository.createPlaylist(
                name = name,
                description = description,
                initialTrackIds = listOfNotNull(initialTrackId)
            )
            showBanner("Created playlist \"$name\"")
        }
    }

    fun renamePlaylist(playlistId: String, name: String, description: String) {
        viewModelScope.launch {
            repository.renamePlaylist(playlistId, name, description)
            showBanner("Updated playlist")
        }
    }

    fun deletePlaylist(playlistId: String) {
        viewModelScope.launch {
            if (_selectedPlaylistId.value == playlistId) {
                _selectedPlaylistId.value = null
            }
            repository.deletePlaylist(playlistId)
            showBanner("Playlist deleted")
        }
    }

    fun addTrackToPlaylist(playlistId: String, trackId: String) {
        viewModelScope.launch {
            repository.addTrackToPlaylist(playlistId, trackId)
            showBanner("Added track to playlist")
        }
    }

    fun removeTrackFromPlaylist(playlistId: String, trackId: String) {
        viewModelScope.launch {
            repository.removeTrackFromPlaylist(playlistId, trackId)
        }
    }

    fun moveTrackInPlaylist(playlistId: String, fromIndex: Int, toIndex: Int) {
        val playlist = uiState.value.playlists.firstOrNull { it.id == playlistId } ?: return
        if (fromIndex !in playlist.trackIds.indices || toIndex !in playlist.trackIds.indices) return
        val updated = playlist.trackIds.toMutableList()
        val item = updated.removeAt(fromIndex)
        updated.add(toIndex, item)
        viewModelScope.launch {
            repository.reorderPlaylistTracks(playlistId, updated)
        }
    }

    // --- Search, Sort & Filters ---
    fun updateSearchQuery(query: String) {
        _filters.update { it.copy(searchQuery = query) }
    }

    fun setLibraryTab(tab: LibraryTab) {
        _filters.update { it.copy(activeTab = tab) }
    }

    fun setSortOption(sort: SortOption) {
        _filters.update { it.copy(sortOption = sort) }
    }

    fun toggleGridView() {
        _filters.update { it.copy(isGridView = !it.isGridView) }
    }

    fun setGenreFilter(genre: String?) {
        _filters.update { it.copy(selectedGenre = if (it.selectedGenre == genre) null else genre) }
    }

    fun clearActiveFilters() {
        _filters.update {
            it.copy(
                selectedGenre = null,
                selectedArtistFilter = null,
                selectedAlbumFilter = null
            )
        }
    }

    // --- Equalizer ---
    fun setEqEnabled(enabled: Boolean) {
        audioEngine.equalizerController.setEnabled(enabled)
        audioEngine.syncAudioOffloadPolicy()
        persistEq()
    }

    fun setEqBandLevel(bandIndex: Int, levelMb: Int) {
        audioEngine.equalizerController.setBandLevel(bandIndex, levelMb)
        persistEq()
    }

    fun applyEqPreset(preset: EqPreset) {
        audioEngine.equalizerController.applyPreset(preset)
        persistEq()
    }

    private fun persistEq() {
        val eq = audioEngine.equalizerController.state.value
        viewModelScope.launch {
            preferencesRepo.setEqSettings(
                enabled = eq.isEnabled,
                preset = eq.activePreset,
                bandsMb = eq.bands.map { it.levelMb }
            )
        }
    }

    // --- Hardware FLAC Lossless Engine ---
    fun setHardwareFlacEnabled(enabled: Boolean) {
        audioEngine.setHardwareFlacEnabled(enabled)
        viewModelScope.launch { preferencesRepo.setHardwareFlacEnabled(enabled) }
        val hwAvailable = audioEngine.flacHardwareController.state.value.hasHardwareFlacDecoder
        showBanner(
            when {
                enabled && hwAvailable -> "Hardware FLAC decoding & Hi-Res output enabled"
                enabled -> "Hi-Res FLAC output enabled (using software fallback decoder)"
                else -> "Hardware FLAC preference turned off (standard decoding)"
            }
        )
    }

    // --- Dolby Atmos & Spatial Audio ---
    fun setDolbyAtmosEnabled(enabled: Boolean) {
        audioEngine.setSpatializationEnabled(enabled)
        persistSpatialAudio()
        showBanner(
            if (enabled) "Dolby Atmos & Spatial Audio enabled"
            else "Spatial Audio turned off (Standard Stereo)"
        )
    }

    fun setAtmosProfile(profile: AtmosProfile) {
        audioEngine.spatialAudioController.applyProfile(profile)
        persistSpatialAudio()
    }

    fun setSpatialVirtualizerStrength(strength: Int) {
        audioEngine.spatialAudioController.setVirtualizerStrength(strength)
        persistSpatialAudio()
    }

    fun setBassBoostStrength(strength: Int) {
        audioEngine.spatialAudioController.setBassBoostStrength(strength)
        persistSpatialAudio()
    }

    private fun persistSpatialAudio() {
        val sp = audioEngine.spatialAudioController.state.value
        viewModelScope.launch {
            preferencesRepo.setDolbyAtmosSettings(
                enabled = sp.isEnabled,
                profile = sp.profile,
                virtualizerStrength = sp.virtualizerStrength,
                bassBoostStrength = sp.bassBoostStrength
            )
        }
    }

    // --- Sleep Timer ---
    fun startSleepTimer(minutes: Int) {
        sleepTimerJob?.cancel()
        if (minutes <= 0) {
            _sleepTimer.value = SleepTimerState()
            return
        }
        val totalMs = minutes * 60_000L
        _sleepTimer.value = SleepTimerState(isActive = true, remainingMs = totalMs, totalMs = totalMs)
        showBanner("Sleep timer set for $minutes min")
        sleepTimerJob = viewModelScope.launch {
            var remaining = totalMs
            while (isActive && remaining > 0L) {
                delay(1000L)
                remaining = (remaining - 1000L).coerceAtLeast(0L)
                _sleepTimer.update { it.copy(remainingMs = remaining) }
            }
            if (isActive) {
                _sleepTimer.value = SleepTimerState()
                audioEngine.fadeOutAndPause()
                showBanner("Sleep timer finished — playback paused")
            }
        }
    }

    fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        _sleepTimer.value = SleepTimerState()
        showBanner("Sleep timer cancelled")
    }

    // --- Settings & Theme ---
    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { preferencesRepo.setThemeMode(mode) }
    }

    fun setColorPreset(preset: ColorPreset) {
        viewModelScope.launch { preferencesRepo.setColorPreset(preset) }
    }

    fun setDynamicAlbumColors(enabled: Boolean) {
        viewModelScope.launch { preferencesRepo.setDynamicAlbumColors(enabled) }
    }

    fun setGaplessEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesRepo.setGaplessEnabled(enabled) }
    }

    fun setReducedMotion(enabled: Boolean) {
        viewModelScope.launch { preferencesRepo.setReducedMotion(enabled) }
    }

    fun showBanner(message: String) {
        _statusBanner.value = message
    }

    fun dismissBanner() {
        _statusBanner.value = null
    }

    override fun onCleared() {
        super.onCleared()
        sleepTimerJob?.cancel()
        audioEngine.releaseListener()
    }
}
