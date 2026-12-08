package com.yoopen.player.data.network.lyrics

import com.yoopen.player.data.model.BackgroundVocals
import com.yoopen.player.data.model.Lyrics
import com.yoopen.player.data.model.SyncedLine
import com.yoopen.player.data.model.SyncedWord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Open, keyless LyricsPlus provider aggregating Apple Music, LyricsPlus, Musixmatch, and Spotify
 * word/syllable-synced lyrics with mirror fallback.
 */
object LyricsPlusProvider {
    private const val TAG = "LyricsPlusProvider"
    private const val SOURCES = "apple,lyricsplus,musixmatch,spotify,musixmatch-word"

    private val endpoints = listOf(
        "https://lyricsplus.binimum.org/v2/lyrics/get",
        "https://lyricsplus-seven.vercel.app/v2/lyrics/get",
    )

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    suspend fun fetchLyrics(
        title: String,
        artist: String,
        durationMs: Long,
    ): Lyrics? = withContext(Dispatchers.IO) {
        if (title.isBlank()) return@withContext null

        for (endpoint in endpoints) {
            val body = fetchRawJson(endpoint, title, artist, durationMs) ?: continue
            val parsed = runCatching { parseJson(body) }.getOrNull()
            if (parsed != null && (!parsed.synced.isNullOrEmpty() || !parsed.plain.isNullOrEmpty())) {
                return@withContext parsed
            }
        }
        null
    }

    private suspend fun fetchRawJson(
        baseUrl: String,
        title: String,
        artist: String,
        durationMs: Long,
    ): String? {
        val url = runCatching {
            baseUrl.toHttpUrl().newBuilder()
                .addQueryParameter("title", title.trim())
                .addQueryParameter("artist", artist.trim())
                .apply {
                    if (durationMs > 0L) addQueryParameter("duration", (durationMs / 1000L).toString())
                }
                .addQueryParameter("source", SOURCES)
                .build()
        }.getOrNull() ?: return null

        Timber.tag(TAG).d("Fetching from %s title='%s' artist='%s'", baseUrl, title, artist)

        return suspendCancellableCoroutine { continuation ->
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("User-Agent", "YoPlayer/1.0")
                .build()
            val call = httpClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    Timber.tag(TAG).d("Fetch failed (%s): %s", baseUrl, e.message)
                    if (continuation.isActive) continuation.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val body = runCatching {
                        response.use { resp ->
                            if (!resp.isSuccessful) null else resp.body?.string()?.takeIf { it.isNotBlank() }
                        }
                    }.getOrNull()
                    if (continuation.isActive) continuation.resume(body)
                }
            })
        }
    }

    internal fun parseJson(raw: String): Lyrics? {
        val root = JSONObject(raw)
        val type = root.optString("type", "")
        val items = root.optJSONArray("lyrics") ?: return null
        if (items.length() == 0) return null

        val syncedLines = ArrayList<SyncedLine>(items.length())
        val plainLines = ArrayList<String>(items.length())

        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val text = item.optString("text", "").trim()
            if (text.isNotEmpty()) {
                plainLines.add(text)
            }

            if (type.equals("Static", ignoreCase = true)) continue

            val timeMs = item.optInt("time", -1)
            if (timeMs < 0) continue

            val element = item.optJSONObject("element")
            val voice = parseVoice(element?.optString("singer"))
            val syllabus = item.optJSONArray("syllabus")

            var mainWords: List<SyncedWord>? = null
            var bgVocals: BackgroundVocals? = null

            if (syllabus != null && syllabus.length() > 0) {
                val mainRaw = ArrayList<JSONObject>()
                val bgRaw = ArrayList<JSONObject>()
                for (j in 0 until syllabus.length()) {
                    val syl = syllabus.optJSONObject(j) ?: continue
                    if (syl.optBoolean("isBackground", false)) {
                        bgRaw.add(syl)
                    } else {
                        mainRaw.add(syl)
                    }
                }
                if (mainRaw.isNotEmpty()) {
                    mainWords = buildSyncedWords(mainRaw).takeIf { it.isNotEmpty() }
                }
                if (bgRaw.isNotEmpty()) {
                    val bgText = bgRaw.joinToString("") { it.optString("text", "") }.trim()
                    val bgWords = buildSyncedWords(bgRaw).takeIf { it.isNotEmpty() }
                    if (bgText.isNotEmpty()) {
                        bgVocals = BackgroundVocals(text = bgText, words = bgWords)
                    }
                }
            }

            if (text.isEmpty() && bgVocals == null) continue

            val translation = item.optString("translation", "").takeIf { it.isNotBlank() }
            val romanization = item.optString("romanization", "").takeIf { it.isNotBlank() }

            syncedLines.add(
                SyncedLine(
                    time = timeMs,
                    line = text,
                    words = mainWords,
                    translation = translation,
                    romanization = romanization,
                    voice = voice,
                    background = bgVocals,
                )
            )
        }

        if (syncedLines.isEmpty() && plainLines.isEmpty()) return null

        return Lyrics(
            plain = plainLines.takeIf { it.isNotEmpty() },
            synced = syncedLines.takeIf { it.isNotEmpty() },
            areFromRemote = true,
        )
    }

    private fun buildSyncedWords(items: List<JSONObject>): List<SyncedWord> {
        val result = ArrayList<SyncedWord>(items.size)
        var prevEndedWithWhitespace = true

        for (syl in items) {
            val rawText = syl.optString("text", "")
            val trimmed = rawText.trim()
            val sylTime = syl.optInt("time", -1)
            val sylDuration = syl.optInt("duration", 0)
            if (trimmed.isNotEmpty() && sylTime >= 0) {
                val startsNew = prevEndedWithWhitespace ||
                    rawText.firstOrNull()?.isWhitespace() == true
                result.add(
                    SyncedWord(
                        time = sylTime,
                        word = trimmed,
                        startsNewWord = if (result.isEmpty()) true else startsNew,
                        endTime = (sylTime + sylDuration).takeIf { sylDuration > 0 },
                    )
                )
            }
            if (rawText.isNotEmpty()) {
                prevEndedWithWhitespace = rawText.last().isWhitespace()
            }
        }
        return result
    }

    private fun parseVoice(singer: String?): Int? {
        if (singer.isNullOrBlank()) return null
        val digits = singer.filter { it.isDigit() }
        return digits.toIntOrNull()?.takeIf { it in 1..9 }
    }
}
