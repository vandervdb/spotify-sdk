package org.vander.spotify.android

import app.cash.turbine.test
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.vander.spotify.SpotifyError
import org.vander.spotify.android.internal.remote.DefaultSpotifyPlayer
import org.vander.spotify.model.Album
import org.vander.spotify.model.Artist
import org.vander.spotify.model.Playlist
import org.vander.spotify.model.PlaylistId
import org.vander.spotify.model.TrackId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpotifyPlayerTest {
    private fun player(connector: FakeRemoteConnector) =
        DefaultSpotifyPlayer(
            clientId = "client-abc",
            redirectUri = "app://callback",
            connector = connector,
            elapsedRealtime = { 1_000L },
        )

    @Test
    fun `connect passe par Connecting puis Connected`() =
        runTest {
            val connector = FakeRemoteConnector()
            val subject = player(connector)

            subject.connection.test {
                assertEquals(PlayerConnection.NotConnected, awaitItem())
                subject.connect().getOrThrow()
                assertEquals(PlayerConnection.Connecting, awaitItem())
                assertEquals(PlayerConnection.Connected, awaitItem())
            }
        }

    @Test
    fun `un echec de connexion est publie et rendu`() =
        runTest {
            val connector = FakeRemoteConnector(failWith = IllegalStateException("Spotify absent"))
            val subject = player(connector)

            val error = subject.connect().exceptionOrNull()

            assertIs<SpotifyError.Network>(error)
            assertIs<PlayerConnection.Failed>(subject.connection.value)
        }

    @Test
    fun `se reconnecter apres disconnect retablit l'abonnement`() =
        runTest {
            // C'est le défaut exact relevé dans l'implémentation d'origine : un drapeau
            // « déjà à l'écoute » qui survivait à la déconnexion, et l'état du lecteur
            // restait muet jusqu'à la mort du processus.
            val connector = FakeRemoteConnector()
            val subject = player(connector)

            subject.connect().getOrThrow()
            subject.disconnect()
            subject.connect().getOrThrow()

            assertEquals(2, connector.connectCalls)
            assertTrue(connector.handles.last().hasLiveSubscription, "le second abonnement doit être vivant")

            connector.handles.last().push(snapshot(title = "Après reconnexion"))
            assertEquals("Après reconnexion", subject.nowPlaying.value?.title)
        }

    @Test
    fun `disconnect annule l'abonnement avant de fermer la liaison`() =
        runTest {
            // L'ordre inverse laisse le SDK pousser un dernier état sur une liaison rendue.
            val connector = FakeRemoteConnector()
            val subject = player(connector)
            subject.connect().getOrThrow()

            subject.disconnect()

            val handle = connector.handles.single()
            assertTrue(handle.subscriptionCancelled)
            assertTrue(handle.disconnected)
            assertEquals(true, handle.disconnectedAfterCancel, "l'abonnement doit être annulé en premier")
        }

    @Test
    fun `une coupure apres la connexion ne plante pas et permet de se reconnecter`() =
        runTest {
            val connector = FakeRemoteConnector()
            val subject = player(connector)
            subject.connect().getOrThrow()

            // Le SDK rappelle onFailure une fois connecté : ne doit pas lever « Already resumed ».
            connector.lastListener!!.onFailure(IllegalStateException("liaison coupée"))

            assertIs<PlayerConnection.Failed>(subject.connection.value)
            assertNull(subject.nowPlaying.value)
            assertTrue(connector.handles.single().subscriptionCancelled)

            subject.connect().getOrThrow()
            assertEquals(2, connector.connectCalls)
            assertEquals(PlayerConnection.Connected, subject.connection.value)
        }

    @Test
    fun `un SDK muet finit en echec et laisse se reconnecter`() =
        runTest {
            val connector = FakeRemoteConnector().apply { silent = true }
            val subject = player(connector)

            val error = subject.connect().exceptionOrNull()

            assertIs<SpotifyError.Network>(error)
            assertIs<PlayerConnection.Failed>(subject.connection.value)

            connector.silent = false
            subject.connect().getOrThrow()
            assertEquals(PlayerConnection.Connected, subject.connection.value)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `une connexion annulee ne reste pas en Connecting`() =
        runTest {
            val subject = player(FakeRemoteConnector().apply { silent = true })
            val attempt = launch { subject.connect() }
            runCurrent()
            assertEquals(PlayerConnection.Connecting, subject.connection.value)

            attempt.cancelAndJoin()

            assertEquals(PlayerConnection.NotConnected, subject.connection.value)
        }

    @Test
    fun `l'echec tardif d'une tentative abandonnee ne coupe pas la liaison suivante`() =
        runTest {
            val connector = FakeRemoteConnector().apply { silent = true }
            val subject = player(connector)
            subject.connect()
            val abandoned = connector.lastListener!!
            connector.silent = false
            subject.connect().getOrThrow()

            abandoned.onFailure(IllegalStateException("réponse tardive"))

            assertEquals(PlayerConnection.Connected, subject.connection.value)
            assertTrue(connector.handles.single().hasLiveSubscription)
        }

    @Test
    fun `la liaison livree apres l'abandon est refermee`() =
        runTest {
            val connector = FakeRemoteConnector().apply { silent = true }
            val subject = player(connector)
            subject.connect()
            val late = FakeRemoteHandle()

            connector.lastListener!!.onConnected(late)

            assertTrue(late.disconnected)
            assertIs<PlayerConnection.Failed>(subject.connection.value)
        }

    @Test
    fun `un second connect ne rouvre pas de liaison`() =
        runTest {
            val connector = FakeRemoteConnector()
            val subject = player(connector)

            subject.connect().getOrThrow()
            subject.connect().getOrThrow()

            assertEquals(1, connector.connectCalls)
        }

    @Test
    fun `les commandes sont transmises a la liaison`() =
        runTest {
            val connector = FakeRemoteConnector()
            val subject = player(connector)
            subject.connect().getOrThrow()

            subject.play(TrackId("t1")).getOrThrow()
            subject.pause().getOrThrow()
            subject.seekTo(42_000).getOrThrow()
            subject.setRepeat(RepeatMode.Track).getOrThrow()

            assertEquals(
                listOf("play:spotify:track:t1", "pause", "seekTo:42000", "repeat:Track"),
                connector.handles.single().commands,
            )
        }

    @Test
    fun `playAlbum et playPlaylist passent l'URI de contexte, pas celle d'un titre`() =
        runTest {
            val connector = FakeRemoteConnector()
            val subject = player(connector)
            subject.connect().getOrThrow()

            subject.playAlbum(Album(id = "a1", name = "Nuits blanches")).getOrThrow()
            subject.playPlaylist(Playlist(id = PlaylistId("p1"), name = "Sillons"), startIndex = 4).getOrThrow()
            subject.playArtist(Artist(id = "r1", name = "Cléo Wend")).getOrThrow()

            assertEquals(
                listOf("skipToIndex:spotify:album:a1:0", "skipToIndex:spotify:playlist:p1:4", "play:spotify:artist:r1"),
                connector.handles.single().commands,
            )
        }

    @Test
    fun `playLikedTracks ouvre la collection puis se place dans le contexte annonce`() =
        runTest {
            val connector = FakeRemoteConnector()
            val subject = player(connector)
            subject.connect().getOrThrow()
            val handle = connector.handles.single()
            handle.currentContext = "spotify:album:a1"
            handle.contextAfterPlay = "spotify:playlist:likes"

            subject.playLikedTracks(startIndex = 4).getOrThrow()

            assertEquals(listOf("play:spotify:collection", "skipToIndex:spotify:playlist:likes:4"), handle.commands)
            assertFalse(handle.hasContextSubscription)
        }

    @Test
    fun `playLikedTracks se place aussi quand la collection est deja le contexte`() =
        runTest {
            val connector = FakeRemoteConnector()
            val subject = player(connector)
            subject.connect().getOrThrow()
            val handle = connector.handles.single()
            handle.currentContext = "spotify:playlist:likes"

            subject.playLikedTracks().getOrThrow()

            assertEquals(listOf("play:spotify:collection", "skipToIndex:spotify:playlist:likes:0"), handle.commands)
        }

    @Test
    fun `playLikedTracks echoue plutot que de se placer dans un album reste en contexte`() =
        runTest {
            val connector = FakeRemoteConnector()
            val subject = player(connector)
            subject.connect().getOrThrow()
            val handle = connector.handles.single()
            handle.currentContext = "spotify:album:a1"

            val result = subject.playLikedTracks()

            assertIs<SpotifyError.Network>(result.exceptionOrNull())
            assertEquals(listOf("play:spotify:collection"), handle.commands)
        }

    @Test
    fun `une commande sans liaison echoue explicitement`() =
        runTest {
            // Ignorer en silence rend un bouton inerte impossible à diagnostiquer.
            val subject = player(FakeRemoteConnector())

            assertIs<SpotifyError.NotSignedIn>(subject.skipNext().exceptionOrNull())
        }

    @Test
    fun `l'etat pousse est traduit en NowPlaying`() =
        runTest {
            val connector = FakeRemoteConnector()
            val subject = player(connector)
            subject.connect().getOrThrow()

            connector.handles.single().push(snapshot(isPaused = true, repeat = 2))

            val state = subject.nowPlaying.value!!
            assertEquals(TrackId("track-1"), state.track)
            assertEquals("Titre", state.title)
            assertTrue(state.isPaused)
            assertEquals(RepeatMode.Context, state.repeat, "le 2 du SDK est la répétition du contexte")
            assertEquals(1_000L, state.emittedAtElapsedMs)
        }

    @Test
    fun `une piste sans identifiant donne un NowPlaying sans TrackId`() =
        runTest {
            // Cas réel : un fichier local, ou une publicité.
            val connector = FakeRemoteConnector()
            val subject = player(connector)
            subject.connect().getOrThrow()

            connector.handles.single().push(snapshot(trackId = ""))

            assertNull(subject.nowPlaying.value?.track)
            assertEquals("Titre", subject.nowPlaying.value?.title)
        }

    @Test
    fun `nowPlaying expose les identifiants d'artiste et d'album`() =
        runTest {
            val connector = FakeRemoteConnector()
            val subject = player(connector)
            subject.connect().getOrThrow()

            connector.handles.single().push(snapshot().copy(artistId = "artist-1", albumId = "album-1"))

            assertEquals("artist-1", subject.nowPlaying.value?.artistId)
            assertEquals("album-1", subject.nowPlaying.value?.albumId)
        }

    @Test
    fun `disconnect efface l'etat de lecture`() =
        runTest {
            val connector = FakeRemoteConnector()
            val subject = player(connector)
            subject.connect().getOrThrow()
            connector.handles.single().push(snapshot())

            subject.disconnect()

            assertNull(subject.nowPlaying.value)
            assertEquals(PlayerConnection.NotConnected, subject.connection.value)
            assertFalse(connector.handles.single().hasLiveSubscription)
        }

    @Test
    fun `RepeatMode traduit les valeurs du SDK et retombe sur Off`() {
        assertEquals(RepeatMode.Off, RepeatMode.fromSdk(0))
        assertEquals(RepeatMode.Track, RepeatMode.fromSdk(1))
        assertEquals(RepeatMode.Context, RepeatMode.fromSdk(2))
        assertEquals(RepeatMode.Off, RepeatMode.fromSdk(99), "une valeur inconnue ne doit pas planter")
    }
}
