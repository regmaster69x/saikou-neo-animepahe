package anime.sources.animepahe

import ani.saikou.neo.extension.api.Anime
import ani.saikou.neo.extension.api.AnimeIds
import ani.saikou.neo.extension.api.AnimeTitles
import ani.saikou.neo.extension.api.Edition
import ani.saikou.neo.extension.api.Episode
import ani.saikou.neo.extension.api.ExtractionRequest
import ani.saikou.neo.extension.api.ExtractionResult
import ani.saikou.neo.extension.api.HostRequest
import ani.saikou.neo.extension.api.HostResponse
import ani.saikou.neo.extension.api.HostServices
import ani.saikou.neo.extension.api.StreamFormat
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AnimePaheSourceTest {
    private class FakeHost(private val handler: (HostRequest) -> HostResponse) : HostServices {
        override suspend fun http(request: HostRequest): HostResponse = handler(request)

        override suspend fun extract(request: ExtractionRequest): ExtractionResult = error("Not used")
    }

    private val episode =
        Episode(
            anime =
                Anime(
                    ids = AnimeIds(anilist = 1, mal = null, anidb = null, kitsu = null),
                    titles = AnimeTitles(romaji = "Test Show", english = null, native = null, synonyms = emptyList()),
                    season = null,
                    year = null,
                ),
            number = 1,
        )

    private val packedScript =
        """eval(function(p,a,c,k,e,d){return p}('0 1=\'2\'',62,3,'const|source|https://cdn.test/master.m3u8'.split('|'),0,{}))"""

    private val playHtml =
        """
        <html><body><div id="resolutionMenu">
        <button data-src="https://kwik.cx/e/abc">Eris · 1080p</button>
        <button data-src="https://kwik.cx/e/def">Eris · 720p</button>
        </div></body></html>
        """.trimIndent()

    private val masterPlaylist =
        """
        #EXTM3U
        #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080
        1080/index.m3u8
        """.trimIndent()

    private fun host(): FakeHost =
        FakeHost { request ->
            val url = request.url
            when {
                url.contains("m=search") ->
                    HostResponse(
                        200,
                        body = """{"currentPage":1,"lastPage":1,"items":[{"id":42,"title":"Test Show","session":"sess1","poster":""}]}""",
                    )
                url.contains("m=release") ->
                    HostResponse(
                        200,
                        body = """{"currentPage":1,"lastPage":1,"items":[{"episodeNumber":1,"session":"epsess1","animeId":42}]}""",
                    )
                url.contains("/play/sess1/epsess1") -> HostResponse(200, body = playHtml)
                url == "https://kwik.cx/e/abc" || url == "https://kwik.cx/e/def" -> HostResponse(200, body = "<script>$packedScript</script>")
                url == "https://cdn.test/master.m3u8" -> HostResponse(200, body = masterPlaylist)
                else -> HostResponse(404)
            }
        }

    @Test
    fun unpackerReadsKwikScript() {
        val unpacked = JsUnpacker.unpackAndCombine(packedScript)
        assertEquals("const source=\\'https://cdn.test/master.m3u8\\'", unpacked)
    }

    @Test
    fun findsServersAndStreams() =
        runTest {
            val source = AnimePaheSource()
            source.attach(host())
            val servers = source.servers(episode)
            assertEquals(1, servers.size)
            assertEquals("Eris (Sub)", servers.first().name)
            assertEquals(Edition.Sub, servers.first().edition)

            val stream = source.stream(servers.first())
            assertEquals(listOf(1080), stream.qualities.map { it.height })
            assertTrue(stream.qualities.all { it.format == StreamFormat.Hls })
            assertEquals("https://cdn.test/1080/index.m3u8", stream.qualities.first().url)
            assertEquals("https://kwik.cx", stream.headers["Origin"])
        }

    @Test
    fun missingEpisodeHasNoServers() =
        runTest {
            val source = AnimePaheSource()
            source.attach(host())
            val later = episode.copy(number = 99)
            assertEquals(emptyList(), source.servers(later))
        }
}
