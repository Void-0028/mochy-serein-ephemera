package com.mochyy.mochymusic.module.sereinephemera

import com.mochyy.mochymusic.module.AccountState
import com.mochyy.mochymusic.module.FieldKind
import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.MatchedTrack
import com.mochyy.mochymusic.module.ModuleArt
import com.mochyy.mochymusic.module.ModuleChoice
import com.mochyy.mochymusic.module.ModuleFeature
import com.mochyy.mochymusic.module.ModuleField
import com.mochyy.mochymusic.module.ModuleFields
import com.mochyy.mochymusic.module.ModuleHost
import com.mochyy.mochymusic.module.ModuleIdentity
import com.mochyy.mochymusic.module.ModuleInfo
import com.mochyy.mochymusic.module.ResolveResult
import com.mochyy.mochymusic.module.SourceModule
import com.mochyy.mochymusic.module.SourceStream
import com.mochyy.mochymusic.module.StreamDrm
import com.mochyy.mochymusic.module.StreamFormat
import com.mochyy.mochymusic.module.StreamOption
import com.mochyy.mochymusic.module.TrackQuery
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.URLEncoder

class SereinEphemeraModule : SourceModule, ModuleFields, ModuleIdentity, ModuleArt {

    override val icon: String? = "https://serein.gaury.dev/assets/modules/serein-holiday.png"

    override val info = ModuleInfo(
        id = ID,
        name = "Serein · Ephemera",
        version = "1.0.0",
        description = "Direct Serein Ephemera source. Paste your expiring Serein manifest URL in settings.",
    )

    override val adds: Set<ModuleFeature> = setOf(ModuleFeature.AudioSource)
    override val category: String = "sources"
    override val flairs: List<String> = listOf("Lossless", "Hi-Res", "Atmos")

    private lateinit var host: ModuleHost
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Volatile
    private var fieldValues: Map<String, String> = emptyMap()

    override fun attach(host: ModuleHost) {
        this.host = host
    }

    override fun onFields(values: Map<String, String>) {
        fieldValues = values
        if (::host.isInitialized) {
            values[KEY_UPSTREAM_URL]?.trim()?.let {
                if (it.isNotEmpty()) host.storage.put(KEY_UPSTREAM_URL, it)
            }
        }
    }

    private fun setting(key: String, fallback: String = ""): String =
        fieldValues[key]?.takeIf { it.isNotBlank() }
            ?: if (::host.isInitialized) host.storage.get(key)?.takeIf { it.isNotBlank() } else null
            ?: fallback

    override fun accountState(): AccountState {
        val base = normalizeBaseUrl(setting(KEY_UPSTREAM_URL))
        return if (base.isNotEmpty()) AccountState.SignedIn("URL configured") else AccountState.SignedOut
    }

    override suspend fun verifyAccount(): AccountState {
        val base = normalizeBaseUrl(setting(KEY_UPSTREAM_URL))
        if (base.isEmpty()) return AccountState.SignedOut
        return try {
            val res = host.http.send(HttpRequest(url = "$base/manifest.json"))
            if (res.status in 200..299) {
                val obj = json.parseToJsonElement(res.body).jsonObject
                val ver = obj["version"]?.jsonPrimitive?.content ?: "ok"
                AccountState.SignedIn("Connected · $ver")
            } else {
                AccountState.SignedOut
            }
        } catch (_: Throwable) {
            AccountState.SignedOut
        }
    }

    override val fields: List<ModuleField> = listOf(
        ModuleField(
            id = KEY_UPSTREAM_URL,
            label = "Serein Manifest URL (replace when expired)",
            kind = FieldKind.Text,
            default = "",
            hint = "https://serein.gaury.dev/addon/ephemera/.../manifest.json",
        ),
    )

    private val qualityOptions = listOf(
        StreamOption("AUTO_LOSSLESS", "Best Available · Auto", "Picks the highest available quality"),
        StreamOption("HI_RES_LOSSLESS", "Max · Hi-Res", "Up to 24-bit/192kHz lossless"),
        StreamOption("DOLBY_ATMOS", "Dolby Atmos · Spatial", "Spatial audio when available"),
        StreamOption("LOSSLESS", "High · Lossless", "16-bit/44.1kHz FLAC"),
        StreamOption("HIGH", "Low · 320 kbps", "Standard high quality"),
    )

    private val atmosOptions = listOf(
        StreamOption("off", "Off", "Disable Dolby Atmos override"),
    )

    override val choices: List<ModuleChoice> = listOf(
        ModuleChoice(KEY_QUALITY, "Audio quality", qualityOptions),
        ModuleChoice(KEY_ATMOS, "Dolby Atmos", atmosOptions),
    )

    override suspend fun resolve(track: TrackQuery, picks: Map<String, String>): ResolveResult {
        val base = normalizeBaseUrl(setting(KEY_UPSTREAM_URL))
        if (base.isEmpty()) {
            return ResolveResult.NotFound("Paste your Serein manifest URL in module settings first.")
        }

        val query = listOfNotNull(track.title, track.artist).joinToString(" ").trim()
        if (query.isEmpty()) return ResolveResult.NotFound("Empty track query")

        val encodedQ = URLEncoder.encode(query, Charsets.UTF_8.name())
        val searchRes = host.http.send(HttpRequest(url = "$base/search?q=$encodedQ"))
        if (searchRes.status !in 200..299) {
            return ResolveResult.NotFound("Serein search failed (HTTP ${searchRes.status})")
        }

        val tracks = json.parseToJsonElement(searchRes.body).jsonObject["tracks"]?.jsonArray
            ?: return ResolveResult.NotFound("No tracks returned by Serein")

        val first = tracks.firstOrNull()?.jsonObject
            ?: return ResolveResult.NotFound("No matching track found on Serein")

        val trackId = first["id"]?.jsonPrimitive?.content
            ?: return ResolveResult.NotFound("Missing track id")
        val title = first["title"]?.jsonPrimitive?.content ?: track.title
        val artist = first["artist"]?.jsonPrimitive?.content ?: track.artist
        val durationSec = first["duration"]?.jsonPrimitive?.intOrNull ?: 0
        val art = first["artworkURL"]?.jsonPrimitive?.content

        val quality = picks[KEY_QUALITY] ?: setting(KEY_QUALITY, "AUTO_LOSSLESS")
        val encodedId = URLEncoder.encode(trackId, Charsets.UTF_8.name())
        val encodedQuality = URLEncoder.encode(quality, Charsets.UTF_8.name())
        val streamRes = host.http.send(HttpRequest(url = "$base/stream/$encodedId?quality=$encodedQuality"))
        if (streamRes.status !in 200..299) {
            return ResolveResult.NotFound("Serein stream failed (HTTP ${streamRes.status})")
        }

        val streamObj = json.parseToJsonElement(streamRes.body).jsonObject
        if (streamObj["encrypted"]?.jsonPrimitive?.booleanOrNull == true) {
            return ResolveResult.NotFound("Stream is encrypted")
        }
        val streamUrl = streamObj["url"]?.jsonPrimitive?.content
            ?: return ResolveResult.NotFound("Serein returned no stream URL")
        val formatStr = streamObj["format"]?.jsonPrimitive?.content?.lowercase() ?: ""
        val fmt = when {
            formatStr.contains("dash") || streamUrl.contains(".mpd") -> StreamFormat.Dash
            formatStr.contains("hls") || streamUrl.contains(".m3u8") -> StreamFormat.Hls
            else -> StreamFormat.Progressive
        }

        return ResolveResult.Found(
            stream = SourceStream(
                url = streamUrl,
                format = fmt,
                drm = StreamDrm.None,
                bitrateKbps = streamObj["bitrate"]?.jsonPrimitive?.longOrNull?.let { (it / 1000L).toInt() },
                sampleRateHz = streamObj["sampleRate"]?.jsonPrimitive?.intOrNull,
            ),
            matched = MatchedTrack(
                id = trackId,
                title = title,
                artist = artist,
                durationMs = durationSec * 1000L,
                artworkUrl = art,
            ),
        )
    }

    private fun normalizeBaseUrl(raw: String): String {
        var value = raw.trim()
        if (value.isEmpty()) return ""
        if (!value.startsWith("http://") && !value.startsWith("https://")) {
            value = "https://$value"
        }
        value = value.substringBefore("?").substringBefore("#").trimEnd('/')
        if (value.endsWith("/manifest.json", ignoreCase = true)) {
            value = value.dropLast("/manifest.json".length)
        }
        return value
    }

    companion object {
        const val ID = "serein-ephemera"
        const val KEY_UPSTREAM_URL = "upstream_url"
        const val KEY_QUALITY = "quality"
        const val KEY_ATMOS = "atmos"
    }
}
