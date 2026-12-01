package org.vander.spotify.android.internal.remote

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.vander.spotify.SpotifyError
import org.vander.spotify.android.NowPlaying
import org.vander.spotify.android.PlayerConnection
import org.vander.spotify.android.RepeatMode
import org.vander.spotify.android.SpotifyPlayer
import org.vander.spotify.model.Album
import org.vander.spotify.model.Artist
import org.vander.spotify.model.Playlist
import org.vander.spotify.model.TrackId
import kotlin.coroutines.resume

internal class DefaultSpotifyPlayer(
    private val clientId: String,
    private val redirectUri: String,
    private val connector: RemoteConnector,
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
) : SpotifyPlayer {
    private val _connection = MutableStateFlow<PlayerConnection>(PlayerConnection.NotConnected)
    override val connection: StateFlow<PlayerConnection> = _connection.asStateFlow()

    private val _nowPlaying = MutableStateFlow<NowPlaying?>(null)
    override val nowPlaying: StateFlow<NowPlaying?> = _nowPlaying.asStateFlow()

    private var handle: RemoteHandle? = null
    private var subscription: RemoteSubscription? = null

    /** Empêche deux connexions concurrentes de laisser une liaison orpheline. */
    private val connectMutex = Mutex()

    override suspend fun connect(): Result<Unit> =
        connectMutex.withLock {
            if (handle != null) return@withLock Result.success(Unit)

            _connection.value = PlayerConnection.Connecting

            val connected =
                try {
                    // Au retour d'arrière-plan, le SDK peut ne jamais rappeler : sans borne, le mutex
                    // reste pris et l'état reste à `Connecting` jusqu'à la mort du processus.
                    withTimeoutOrNull(CONNECT_TIMEOUT_MS) { openRemote() }
                        ?: Result.failure(IllegalStateException("aucune réponse de l'application Spotify"))
                } catch (cancellation: CancellationException) {
                    _connection.value = PlayerConnection.NotConnected
                    throw cancellation
                }

            connected.fold(
                onSuccess = { opened ->
                    handle = opened
                    // L'abonnement est (re)posé à chaque connexion. C'est ce qui rend
                    // `connect()` après `disconnect()` réellement fonctionnel : un drapeau
                    // « déjà abonné » qui survivrait à la déconnexion laisserait l'état du
                    // lecteur muet jusqu'à la mort du processus.
                    subscription = opened.subscribe(::publish)
                    _connection.value = PlayerConnection.Connected
                    Result.success(Unit)
                },
                onFailure = { error ->
                    val wrapped = error.asSpotifyError()
                    _connection.value = PlayerConnection.Failed(wrapped)
                    Result.failure(wrapped)
                },
            )
        }

    /** Une tentative de connexion ; le listener reste attaché à la liaison qu'elle a livrée. */
    private suspend fun openRemote(): Result<RemoteHandle> =
        suspendCancellableCoroutine { continuation ->
            var delivered: RemoteHandle? = null
            connector.connect(
                clientId,
                redirectUri,
                object : RemoteConnector.Listener {
                    override fun onConnected(handle: RemoteHandle) {
                        if (!continuation.isActive) {
                            // Tentative abandonnée entre-temps : la liaison ne servirait à personne.
                            handle.disconnect()
                            return
                        }
                        delivered = handle
                        continuation.resume(Result.success(handle)) { _, _, _ -> handle.disconnect() }
                    }

                    override fun onFailure(error: Throwable) {
                        // Le SDK Spotify rappelle ce listener quand la liaison est coupée *après*
                        // la connexion (ex. l'app Spotify est fermée). Reprendre deux fois la
                        // coroutine ferait planter l'appli (IllegalStateException).
                        if (continuation.isActive) {
                            continuation.resume(Result.failure(error))
                        } else if (delivered != null && delivered === handle) {
                            // L'échec tardif d'une autre tentative ne doit pas couper la liaison courante.
                            onConnectionLost(error)
                        }
                    }
                },
            )
        }

    /**
     * La liaison a été coupée de l'extérieur. On abandonne ce qui en dépendait et on publie l'échec :
     * `handle` redevient nul, donc un prochain `connect()` rouvre une liaison au lieu de renvoyer
     * un succès sur une liaison morte.
     */
    private fun onConnectionLost(error: Throwable) {
        subscription?.cancel()
        subscription = null
        handle = null
        _nowPlaying.value = null
        _connection.value = PlayerConnection.Failed(error.asSpotifyError())
    }

    override fun disconnect() {
        // Annuler l'abonnement d'abord : le SDK peut pousser un dernier état pendant la
        // fermeture, et il arriverait sur une liaison déjà rendue.
        subscription?.cancel()
        subscription = null
        handle?.disconnect()
        handle = null
        _nowPlaying.value = null
        _connection.value = PlayerConnection.NotConnected
    }

    override suspend fun play(track: TrackId): Result<Unit> = onHandle { play(track.uri) }

    // `play(uri)` poursuivrait le titre en cours quand le contexte est déjà chargé.
    override suspend fun playAlbum(
        album: Album,
        startIndex: Int,
    ): Result<Unit> = onHandle { skipToIndex(album.uri, startIndex) }

    override suspend fun playPlaylist(
        playlist: Playlist,
        startIndex: Int,
    ): Result<Unit> = onHandle { skipToIndex(playlist.uri, startIndex) }

    override suspend fun playArtist(artist: Artist): Result<Unit> = onHandle { play(artist.uri) }

    override suspend fun playLikedTracks(startIndex: Int): Result<Unit> = onHandle { playLikedFrom(startIndex) }

    private suspend fun RemoteHandle.playLikedFrom(index: Int): Result<Unit> {
        val context = MutableStateFlow<String?>(null)
        // Un contexte vide accompagne les transitions : il ne désigne rien.
        val watch = subscribeContext { uri -> if (uri.isNotBlank()) context.value = uri }
        try {
            val before = withTimeoutOrNull(CONTEXT_TIMEOUT_MS) { context.first { it != null } }
            play(LIKED_TRACKS_URI).onFailure { return Result.failure(it) }
            // Sans changement, la collection était déjà le contexte en cours.
            val opened = withTimeoutOrNull(CONTEXT_TIMEOUT_MS) { context.first { it != null && it != before } } ?: before
            // Se placer dans un album resté en contexte lancerait tout autre chose.
            if (opened == null || !opened.isLikedTracksContext()) {
                return Result.failure(SpotifyError.Network(IllegalStateException("contexte des titres likés introuvable")))
            }
            return skipToIndex(opened, index)
        } finally {
            watch.cancel()
        }
    }

    /** Spotify présente la collection comme une playlist, dont l'identifiant dépend du compte. */
    private fun String.isLikedTracksContext(): Boolean = startsWith("spotify:playlist:") || endsWith(":collection")

    override suspend fun resume(): Result<Unit> = onHandle { resume() }

    override suspend fun pause(): Result<Unit> = onHandle { pause() }

    override suspend fun skipNext(): Result<Unit> = onHandle { skipNext() }

    override suspend fun skipPrevious(): Result<Unit> = onHandle { skipPrevious() }

    override suspend fun seekTo(positionMs: Long): Result<Unit> = onHandle { seekTo(positionMs) }

    override suspend fun setShuffle(enabled: Boolean): Result<Unit> = onHandle { setShuffle(enabled) }

    override suspend fun setRepeat(mode: RepeatMode): Result<Unit> = onHandle { setRepeat(mode) }

    /**
     * Toute commande sans liaison ouverte échoue explicitement.
     *
     * L'alternative — ignorer silencieusement — rend un bouton inerte impossible à
     * diagnostiquer : l'appel réussit, et rien ne se passe.
     */
    private suspend fun onHandle(command: suspend RemoteHandle.() -> Result<Unit>): Result<Unit> {
        val open = handle ?: return Result.failure(SpotifyError.NotSignedIn())
        return runCatching { open.command() }.getOrElse { Result.failure(it.asSpotifyError()) }
    }

    private fun publish(snapshot: PlayerSnapshot) {
        _nowPlaying.value =
            NowPlaying(
                track = snapshot.trackId?.takeIf { it.isNotBlank() }?.let(::TrackId),
                title = snapshot.title,
                artist = snapshot.artist,
                album = snapshot.album,
                coverImageUri = snapshot.coverImageUri,
                durationMs = snapshot.durationMs,
                positionMs = snapshot.positionMs,
                isPaused = snapshot.isPaused,
                shuffle = snapshot.shuffle,
                repeat = RepeatMode.fromSdk(snapshot.repeatSdkValue),
                emittedAtElapsedMs = elapsedRealtime(),
                artistId = snapshot.artistId,
                albumId = snapshot.albumId,
            )
    }

    private fun Throwable.asSpotifyError(): SpotifyError =
        this as? SpotifyError ?: SpotifyError.Network(this)

    private companion object {
        const val CONNECT_TIMEOUT_MS = 10_000L
        const val CONTEXT_TIMEOUT_MS = 3_000L
        const val LIKED_TRACKS_URI = "spotify:collection"
    }
}
