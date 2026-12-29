package anime.sources.animepahe

import ani.saikou.neo.extension.api.Edition
import ani.saikou.neo.extension.api.Episode
import ani.saikou.neo.extension.api.ExtractionRequest
import ani.saikou.neo.extension.api.HostRequest
import ani.saikou.neo.extension.api.HostResponse
import ani.saikou.neo.extension.api.HostServices
import ani.saikou.neo.extension.api.Quality
import ani.saikou.neo.extension.api.Server
import ani.saikou.neo.extension.api.SourceException
import ani.saikou.neo.extension.api.SourceExtension
import ani.saikou.neo.extension.api.Stream
import ani.saikou.neo.extension.api.StreamFormat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLEncoder
import kotlin.time.Duration.Companion.seconds

/**
 * AnimePahe (animepahe.pw) for Saikou Neo.
 *
 * Search and episode lists come from the site's JSON API; an anime is addressed by a session token
 * that the search gives. The play page lists a kwik link per provider and quality. A kwik page
 * holds its HLS link inside a packed script, which [JsUnpacker] unpacks; when Cloudflare blocks
 * the page, the app's offscreen WebView is asked for the *.m3u8 request instead.
 */
class AnimePaheSource : SourceExtension {
    override val siteUrl: String = "$BASE/"

    private lateinit var host: HostServices
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    override fun attach(host: HostServices) {
        this.host = host
    }

    override suspend fun servers(episode: Episode): List<Server> {
        val titles = episode.anime.titles
        val targets = TitleMatcher.targets(titles.romaji, titles.english, titles.native, titles.synonyms)
        if (targets.isEmpty()) return emptyList()
        val found = findAnime(titles.romaji, titles.english, titles.synonyms, targets) ?: return emptyList()
        val episodes = fetchEpisodes(found.session)
        val index = episode.number - 1
        if (index < 0 || index >= episodes.size) return emptyList()
        val ep = episodes[index]
        val epSession = ep.string("session") ?: return emptyList()
        val animeId = ep.string("animeId") ?: found.id
        val playUrl = "$BASE/play/${found.session}/$epSession?anime_id=$animeId"
        val page = get(playUrl, mapOf("Referer" to "$BASE/"))
        failOnError(page)
        val groups = parsePlayPage(page.body)
        if (groups.isEmpty()) return emptyList()
        return groups.map { g ->
            Server(
                id = g.entries.joinToString("|||") { "${it.first}###${it.second}" },
                name = g.name,
                edition = if (g.name.endsWith("(Sub)")) Edition.Sub else Edition.Dub,
                runtime = null,
                qualities = emptyList(),
            )
        }
    }

    override suspend fun stream(server: Server): Stream {
        val entries = server.id.split("|||").mapNotNull { entry ->
            val parts = entry.split("###", limit = 2)
            val kwik = parts.getOrNull(0)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            kwik to parts.getOrNull(1).orEmpty()
        }
        if (entries.isEmpty()) throw SourceException.NotFound("No servers")

        val qualities = mutableListOf<Quality>()
        var headers: Map<String, String> = emptyMap()
        for ((kwikUrl, quality) in entries) {
            val extracted = extractKwik(kwikUrl) ?: continue
            val (m3u8, referer) = extracted
            val streamHeaders = mapOf("Referer" to referer, "Origin" to KWIK_ORIGIN)
            val playlist = runCatching { get(m3u8, streamHeaders) }.getOrNull()
            val parsed = playlist?.takeIf { it.status in 200..299 }?.let { parseHls(it.body, m3u8) }.orEmpty()
            if (parsed.isNotEmpty()) {
                qualities.addAll(parsed)
            } else {
                val height = HEIGHT.find(quality)?.groupValues?.get(1)?.toIntOrNull() ?: DEFAULT_HEIGHT
                qualities.add(Quality(height = height, url = m3u8, format = StreamFormat.Hls))
            }
            if (headers.isEmpty()) headers = streamHeaders
        }
        if (qualities.isEmpty()) throw SourceException.NotFound("No playable stream")
        val unique = qualities.distinctBy { it.height to it.url }.sortedByDescending { it.height }
        return Stream(qualities = unique, headers = headers)
    }

    // ============================== Search ==============================

    private suspend fun findAnime(
        romaji: String,
        english: String?,
        synonyms: List<String>,
        targets: List<String>,
    ): Found? {
        var best: Triple<Int, String, String>? = null
        for (query in TitleMatcher.queries(romaji, english, synonyms)) {
            val items = search(query)
            for (item in items) {
                val id = item.string("id") ?: continue
                val session = item.string("session") ?: continue
                val title = item.string("title") ?: continue
                val score = TitleMatcher.best(listOf(title), targets)
                if (best == null || score > best.first) best = Triple(score, id, session)
                if (score >= 100) return Found(id, session)
            }
        }
        return best?.takeIf { it.first >= MIN_SCORE }?.let { Found(it.second, it.third) }
    }

    private suspend fun search(query: String): List<JsonObject> {
        val res = get("$BASE/api?m=search&q=${encode(query)}&page=1", mapOf("Referer" to "$BASE/", "Accept" to "application/json"))
        if (res.status == 429) {
            Thread.sleep(6000)
            val retry = get("$BASE/api?m=search&q=${encode(query)}&page=1", mapOf("Referer" to "$BASE/", "Accept" to "application/json"))
            failOnError(retry)
            return parsePage(retry.body)?.items.orEmpty()
        }
        failOnError(res)
        return parsePage(res.body)?.items.orEmpty()
    }

    private suspend fun fetchEpisodes(session: String): List<JsonObject> {
        val out = mutableListOf<JsonObject>()
        var page = 1
        while (page <= MAX_PAGES) {
            val res = get("$BASE/api?m=release&id=${encode(session)}&sort=episode_asc&page=$page", mapOf("Referer" to "$BASE/", "Accept" to "application/json"))
            failOnError(res)
            val parsed = parsePage(res.body) ?: break
            out.addAll(parsed.items)
            if (parsed.currentPage >= parsed.lastPage) break
            page++
            Thread.sleep(PAGE_DELAY_MS)
        }
        return out
    }

    private fun parsePage(body: String): ApiPage? {
        val root = parseJson(body) as? JsonObject ?: return null
        val items = (root["items"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        val current = root.string("currentPage")?.toIntOrNull() ?: 1
        val last = root.string("lastPage")?.toIntOrNull() ?: 1
        return ApiPage(items, current, last)
    }

    // ============================== Play page ==============================

    private fun parsePlayPage(html: String): List<HosterGroup> {
        val doc = Jsoup.parse(html, BASE)
        val groups = LinkedHashMap<String, MutableList<Pair<String, String>>>()
        for (button in doc.select("div#resolutionMenu > button")) {
            val kwik = button.attr("data-src").takeIf { it.isNotBlank() } ?: continue
            val text = button.text().trim()
            val provider = if (text.contains(" · ")) text.substringBefore(" · ") else text
            val qualityText = if (text.contains(" · ")) text.substringAfter(" · ") else text
            val lang =
                when {
                    qualityText.contains("eng", ignoreCase = true) -> "English"
                    qualityText.contains("kor", ignoreCase = true) -> "Korean"
                    qualityText.contains("chi", ignoreCase = true) -> "Chinese"
                    else -> "Sub"
                }
            val quality =
                qualityText
                    .replace("eng", "", ignoreCase = true)
                    .replace("kor", "", ignoreCase = true)
                    .replace("chi", "", ignoreCase = true)
                    .replace(WHITESPACE, " ")
                    .trim()
            groups.getOrPut("$provider ($lang)") { mutableListOf() }.add(kwik to quality)
        }
        return groups.map { (name, entries) -> HosterGroup(name, entries) }
            .sortedWith(compareBy({ if (it.name.endsWith("(Sub)")) 0 else 1 }, { it.name }))
    }

    // ============================== Kwik ==============================

    private suspend fun extractKwik(kwikUrl: String): Pair<String, String>? {
        val res = runCatching { get(kwikUrl, mapOf("Referer" to "$BASE/")) }.getOrNull()
        if (res != null && res.status in 200..299) {
            parseKwikHtml(res.body)?.let { return it to kwikUrl }
        }
        return try {
            val result =
                host.extract(
                    ExtractionRequest(
                        embedUrl = kwikUrl,
                        referer = "$BASE/",
                        urlPattern = "*.m3u8",
                        timeout = 25.seconds,
                    ),
                )
            result.url?.let { it to kwikUrl }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseKwikHtml(html: String): String? {
        val start = html.indexOf("eval(function(")
        if (start < 0) return null
        val script = html.substring(start + "eval(function(".length)
        val unpacked = JsUnpacker.unpackAndCombine("eval(function($script") ?: return null
        return SOURCE_URL.find(unpacked)?.groupValues?.get(1)
    }

    private fun parseHls(
        text: String,
        masterUrl: String,
    ): List<Quality> {
        val lines = text.lines().map { it.trim() }
        val found = mutableListOf<Quality>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                val height =
                    RESOLUTION.find(line)?.groupValues?.get(1)?.toIntOrNull()
                        ?: NAME_HEIGHT.find(line)?.groupValues?.get(1)?.toIntOrNull()
                val bitrate = BANDWIDTH.find(line)?.groupValues?.get(1)?.toIntOrNull()
                var j = i + 1
                var uri: String? = null
                while (j < lines.size) {
                    val candidate = lines[j]
                    if (candidate.isNotEmpty() && !candidate.startsWith("#")) {
                        uri = candidate
                        break
                    }
                    j++
                }
                if (uri != null && height != null && height > 0) {
                    found.add(
                        Quality(
                            height = height,
                            url = resolveLink(masterUrl, uri),
                            format = StreamFormat.Hls,
                            bitrate = bitrate,
                        ),
                    )
                }
                i = j + 1
            } else {
                i++
            }
        }
        return found
            .groupBy { it.height }
            .mapNotNull { (_, list) -> list.maxByOrNull { it.bitrate ?: 0 } }
            .sortedByDescending { it.height }
    }

    private fun resolveLink(
        base: String,
        link: String,
    ): String =
        try {
            val uri = URI(link.trim())
            if (uri.isAbsolute) uri.toString() else URI(base).resolve(link.trim()).toString()
        } catch (_: Exception) {
            link
        }

    // ============================== Plumbing ==============================

    private suspend fun get(
        url: String,
        headers: Map<String, String>,
    ): HostResponse = host.http(HostRequest(url = url, headers = headers))

    private fun failOnError(response: HostResponse) {
        when {
            response.status == 404 -> throw SourceException.NotFound()
            response.status == 403 -> throw SourceException.Blocked()
            response.status == 429 -> throw SourceException.RateLimited()
            response.status >= 500 -> throw SourceException.SourceDown("HTTP ${response.status}")
            response.status !in 200..299 -> throw SourceException.SourceDown("HTTP ${response.status}")
        }
    }

    private fun parseJson(text: String): JsonElement? = runCatching { json.parseToJsonElement(text) }.getOrNull()

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private data class Found(
        val id: String,
        val session: String,
    )

    private data class ApiPage(
        val items: List<JsonObject>,
        val currentPage: Int,
        val lastPage: Int,
    )

    private data class HosterGroup(
        val name: String,
        val entries: List<Pair<String, String>>,
    )

    private companion object {
        const val BASE = "https://animepahe.pw"
        const val KWIK_ORIGIN = "https://kwik.cx"
        const val DEFAULT_HEIGHT = 720
        const val MIN_SCORE = 50
        const val MAX_PAGES = 40
        const val PAGE_DELAY_MS = 1500L

        val WHITESPACE = Regex("\\s+")
        val HEIGHT = Regex("(\\d+)p")
        val RESOLUTION = Regex("RESOLUTION=\\d+x(\\d+)", RegexOption.IGNORE_CASE)
        val NAME_HEIGHT = Regex("NAME=\"(\\d+)p?\"", RegexOption.IGNORE_CASE)
        val BANDWIDTH = Regex("BANDWIDTH=(\\d+)", RegexOption.IGNORE_CASE)
        val SOURCE_URL = Regex("""source\s*=\s*\\?'([^'\\]+)\\?'""")
    }
}
