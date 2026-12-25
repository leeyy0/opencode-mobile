package ai.opencode.feature.voice

import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.server.OpenCodeTransport
import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Handler
import android.os.Looper
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Why a reply couldn't be read aloud. The session maps each to a localized message. */
enum class ReadAloudFailure {
    MissingKey,
    Unauthorized,
    RateLimited,
    Unavailable,
    InvalidResponse,
    Playback,
}

class ReadAloudException(val failure: ReadAloudFailure) : Exception(failure.name) {
    override fun fillInStackTrace(): Throwable = this
}

@Serializable
enum class ReadAloudVoice(val id: String, val language: String, val displayName: String) {
    @SerialName("en-GB-RyanNeural") BritishRyan("en-GB-RyanNeural", "en-GB", "Ryan"),
    @SerialName("en-GB-SoniaNeural") BritishSonia("en-GB-SoniaNeural", "en-GB", "Sonia"),
    @SerialName("en-US-AndrewMultilingualNeural") AmericanAndrew("en-US-AndrewMultilingualNeural", "en-US", "Andrew"),
    @SerialName("en-US-AvaMultilingualNeural") AmericanAva("en-US-AvaMultilingualNeural", "en-US", "Ava"),
    @SerialName("en-US-EmmaMultilingualNeural") AmericanEmma("en-US-EmmaMultilingualNeural", "en-US", "Emma"),
    @SerialName("en-US-BrianMultilingualNeural") AmericanBrian("en-US-BrianMultilingualNeural", "en-US", "Brian"),
    ;

    val title: String get() = "$displayName ($language)"

    companion object {
        val default = BritishRyan
    }
}

@Serializable
enum class ReadAloudSpeed(val value: Float, val title: String) {
    Half(0.5f, "0.5×"),
    ThreeQuarters(0.75f, "0.75×"),
    Normal(1f, "1×"),
    Faster(1.2f, "1.2×"),
    Fast(1.5f, "1.5×"),
    FasterStill(1.75f, "1.75×"),
    Double(2f, "2×"),
    ;

    companion object {
        val default = Faster
    }
}

data class ReadAloudRequest(
    val text: String,
    val voice: ReadAloudVoice,
    val speed: ReadAloudSpeed,
    val apiKey: String,
)

/** Splits a reply into independently synthesized chunks; the first is short so audio starts sooner. */
internal object ReadAloudChunker {
    const val firstSize = 160
    const val laterSize = 600

    private val sentenceBoundary = Regex("[.!?。！？](?:[\"'”’)]*)\\s+|\\n\\s*\\n")

    fun chunks(text: String, first: Int = firstSize, later: Int = laterSize): List<String> {
        val chunks = ArrayList<String>()
        var start = 0
        while (start < text.length) {
            while (start < text.length && text[start].isWhitespace()) start++
            if (start >= text.length) break
            val limit = if (chunks.isEmpty()) first else later
            var end = minOf(start + limit, text.length)
            if (end < text.length) {
                val part = text.substring(start, end)
                val boundary = sentenceBoundary.findAll(part).lastOrNull()
                if (boundary != null && boundary.range.first > limit / 3) {
                    end = start + boundary.range.last + 1
                } else {
                    val space = part.lastIndexOf(' ')
                    if (space > limit / 2) end = start + space
                }
                if (end > start && Character.isHighSurrogate(text[end - 1])) end--
            }
            while (end > start && text[end - 1].isWhitespace()) end--
            if (end <= start) {
                end = start + if (Character.isHighSurrogate(text[start]) && start + 1 < text.length) 2 else 1
            }
            chunks += text.substring(start, end)
            start = end
        }
        return chunks
    }
}

internal fun azureSsml(text: String, voice: ReadAloudVoice): String =
    "<speak version=\"1.0\" xmlns=\"http://www.w3.org/2001/10/synthesis\" xml:lang=\"${voice.language}\">" +
        "<voice name=\"${voice.id}\">${xmlEscape(text)}</voice></speak>"

private fun xmlEscape(text: String): String = buildString(text.length) {
    for (char in text) {
        when (char) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> append(char)
        }
    }
}

private const val SHOTGUN_API_ORIGIN = "https://shotgun.yy0.workers.dev"

internal interface ReadAloudAudio {
    suspend fun play(data: ByteArray, speed: Float)
    suspend fun stop()
}

private class MediaReadAloudAudio : ReadAloudAudio {
    private var player: MediaPlayer? = null
    private var continuation: kotlinx.coroutines.CancellableContinuation<Unit>? = null

    override suspend fun play(data: ByteArray, speed: Float) = withContext(Dispatchers.Main) {
        stopNow()
        val audioPlayer = MediaPlayer()
        try {
            audioPlayer.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            audioPlayer.setDataSource(ByteArrayMediaSource(data))
            withContext(Dispatchers.IO) { audioPlayer.prepare() }
        } catch (_: Exception) {
            audioPlayer.release()
            throw ReadAloudException(ReadAloudFailure.Playback)
        }
        player = audioPlayer
        suspendCancellableCoroutine { cont ->
            continuation = cont
            audioPlayer.setOnCompletionListener { finished(it, successfully = true) }
            audioPlayer.setOnErrorListener { mp, _, _ ->
                finished(mp, successfully = false)
                true
            }
            cont.invokeOnCancellation { Handler(Looper.getMainLooper()).post { stopNow() } }
            try {
                audioPlayer.start()
                if (speed != 1f) {
                    runCatching { audioPlayer.playbackParams = PlaybackParams().setSpeed(speed) }
                }
            } catch (_: Exception) {
                finished(audioPlayer, successfully = false)
            }
        }
    }

    override suspend fun stop() = withContext(Dispatchers.Main) { stopNow() }

    private fun stopNow() {
        player?.let {
            try { it.stop() } catch (_: Exception) {}
            it.setOnCompletionListener(null)
            it.setOnErrorListener(null)
            it.release()
        }
        player = null
        continuation?.let {
            continuation = null
            if (it.isActive) it.resumeWithException(CancellationException())
        }
    }

    private fun finished(mediaPlayer: MediaPlayer, successfully: Boolean) {
        if (player !== mediaPlayer) return
        player = null
        mediaPlayer.release()
        continuation?.let {
            continuation = null
            if (!it.isActive) return
            if (successfully) it.resume(Unit) else it.resumeWithException(ReadAloudException(ReadAloudFailure.Playback))
        }
    }

    private class ByteArrayMediaSource(private val data: ByteArray) : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= data.size) return -1
            val count = min(size.toLong(), data.size - position).toInt()
            System.arraycopy(data, position.toInt(), buffer, offset, count)
            return count
        }

        override fun getSize(): Long = data.size.toLong()
        override fun close() {}
    }
}

internal class ReadAloudEngine(
    private val send: suspend (Request) -> VoiceHttpResponse,
    private val audio: () -> ReadAloudAudio,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val azureSpacingMs: Long = 3_200L,
    private val origin: String = SHOTGUN_API_ORIGIN,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val tokenLock = Mutex()
    private var cachedToken: AzureToken? = null
    private var cachedKey: String? = null
    private var nextAzureStartMs = 0L

    suspend fun play(request: ReadAloudRequest, onChunkStarted: suspend (Int, Int) -> Unit) {
        val apiKey = request.apiKey.trim()
        if (apiKey.isEmpty()) throw ReadAloudException(ReadAloudFailure.MissingKey)
        val chunks = ReadAloudChunker.chunks(request.text)
        if (chunks.isEmpty()) return
        val prefetch = if (chunks.size <= FullPrefetchChunks) chunks.size else LookaheadChunks
        val audioPlayer = audio()
        try {
            coroutineScope {
                val queue = Channel<IndexedValue<ByteArray>>(prefetch)
                val producer = launch {
                    try {
                        for ((index, chunk) in chunks.withIndex()) {
                            queue.send(IndexedValue(index, synthesize(chunk, request.voice, apiKey)))
                        }
                        queue.close()
                    } catch (cancelled: CancellationException) {
                        queue.close(cancelled)
                        throw cancelled
                    } catch (error: Throwable) {
                        queue.close(error)
                    }
                }
                try {
                    for (item in queue) {
                        onChunkStarted(item.index, chunks.size)
                        audioPlayer.play(item.value, request.speed.value)
                    }
                } catch (cancelled: CancellationException) {
                    producer.cancel()
                    throw cancelled
                } catch (error: Throwable) {
                    producer.cancel()
                    throw error
                }
            }
        } finally {
            withContext(NonCancellable) {
                try {
                    audioPlayer.stop()
                } catch (_: Exception) {
                }
            }
        }
    }

    private suspend fun synthesize(text: String, voice: ReadAloudVoice, apiKey: String): ByteArray {
        val normalized = normalize(text, apiKey)
        return azureSpeech(normalized, voice, apiKey)
    }

    private suspend fun normalize(text: String, apiKey: String): String {
        val request = Request.Builder()
            .url("$origin/tts/normalize")
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .post(
                json.encodeToString(NormalizeRequest.serializer(), NormalizeRequest(text = text, llm = true))
                    .toByteArray(Charsets.UTF_8)
                    .toRequestBody(voiceJsonMediaType),
            )
            .build()
        val response = try {
            send(request)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw ReadAloudException(ReadAloudFailure.Unavailable)
        }
        if (response.statusCode !in 200..299) throw ReadAloudException(httpFailure(response.statusCode))
        val parsed = try {
            json.decodeFromString(NormalizeResponse.serializer(), response.body.decodeToString())
        } catch (_: Exception) {
            throw ReadAloudException(ReadAloudFailure.InvalidResponse)
        }
        val normalized = parsed.text
        if (normalized.isBlank() || normalized.length > MaxNormalizedChars) throw ReadAloudException(ReadAloudFailure.InvalidResponse)
        return normalized
    }

    private suspend fun azureSpeech(text: String, voice: ReadAloudVoice, apiKey: String): ByteArray {
        var token = token(apiKey)
        awaitAzureSlot()
        var response = requestAzure(text, voice, token)
        if (response.statusCode == 401) {
            invalidateToken(token)
            token = token(apiKey)
            awaitAzureSlot()
            response = requestAzure(text, voice, token)
        }
        if (response.statusCode !in 200..299) throw ReadAloudException(httpFailure(response.statusCode))
        if (response.body.isEmpty() || response.body.size > MaxAudioBytes) throw ReadAloudException(ReadAloudFailure.InvalidResponse)
        return response.body
    }

    private suspend fun token(apiKey: String): AzureToken {
        val now = clock()
        cachedToken?.let { token ->
            if (cachedKey == apiKey && token.expiresAtMs > now + TokenRefreshMarginMs) return token
        }
        return tokenLock.withLock {
            val cached = cachedToken
            val nowInside = clock()
            if (cached != null && cachedKey == apiKey && cached.expiresAtMs > nowInside + TokenRefreshMarginMs) {
                return@withLock cached
            }
            val request = Request.Builder()
                .url("$origin/tts/azure-token")
                .header("Authorization", "Bearer $apiKey")
                .header("Content-Type", "application/json")
                .post("{}".toByteArray(Charsets.UTF_8).toRequestBody(voiceJsonMediaType))
                .build()
            val response = try {
                send(request)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                throw ReadAloudException(ReadAloudFailure.Unavailable)
            }
            if (response.statusCode !in 200..299) throw ReadAloudException(httpFailure(response.statusCode))
            val parsed = try {
                json.decodeFromString(AzureTokenResponse.serializer(), response.body.decodeToString())
            } catch (_: Exception) {
                throw ReadAloudException(ReadAloudFailure.InvalidResponse)
            }
            if (parsed.token.isBlank() || !AzureRegion.matches(parsed.region) || parsed.expiresAt <= clock()) {
                throw ReadAloudException(ReadAloudFailure.InvalidResponse)
            }
            AzureToken(parsed.token, parsed.region, parsed.expiresAt).also {
                cachedToken = it
                cachedKey = apiKey
            }
        }
    }

    private suspend fun invalidateToken(stale: AzureToken) {
        tokenLock.withLock {
            if (cachedToken === stale) {
                cachedToken = null
                cachedKey = null
            }
        }
    }

    private suspend fun awaitAzureSlot() {
        if (azureSpacingMs > 0) {
            val wait = nextAzureStartMs - clock()
            if (wait > 0) sleep(wait)
        }
        nextAzureStartMs = clock() + azureSpacingMs
    }

    private suspend fun requestAzure(text: String, voice: ReadAloudVoice, token: AzureToken): VoiceHttpResponse {
        val request = Request.Builder()
            .url("https://${token.region}.tts.speech.microsoft.com/cognitiveservices/v1")
            .header("Authorization", "Bearer ${token.token}")
            .header("Content-Type", "application/ssml+xml")
            .header("X-Microsoft-OutputFormat", "riff-24khz-16bit-mono-pcm")
            .header("User-Agent", "OpenCode-Android")
            .post(
                azureSsml(text, voice).toByteArray(Charsets.UTF_8)
                    .toRequestBody("application/ssml+xml".toMediaType()),
            )
            .build()
        return try {
            send(request)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw ReadAloudException(ReadAloudFailure.Unavailable)
        }
    }

    private fun httpFailure(status: Int): ReadAloudFailure = when (status) {
        401, 403 -> ReadAloudFailure.Unauthorized
        429 -> ReadAloudFailure.RateLimited
        404, 405, 408, 500, 502, 503, 504 -> ReadAloudFailure.Unavailable
        in 400..499 -> ReadAloudFailure.InvalidResponse
        else -> ReadAloudFailure.Unavailable
    }

    @Serializable
    private data class NormalizeRequest(val text: String, val llm: Boolean)

    @Serializable
    private data class NormalizeResponse(val text: String)

    @Serializable
    private data class AzureTokenResponse(val token: String, val region: String, val expiresAt: Long)

    private data class AzureToken(val token: String, val region: String, val expiresAtMs: Long)

    private companion object {
        val AzureRegion = Regex("^[a-z][a-z0-9-]{1,39}$")
        const val TokenRefreshMarginMs = 30_000L
        const val MaxNormalizedChars = 60_000
        const val MaxAudioBytes = 8 * 1024 * 1024
        const val FullPrefetchChunks = 8
        const val LookaheadChunks = 3
    }
}

class ReadAloudClient internal constructor(
    val play: suspend (ReadAloudRequest, suspend (Int, Int) -> Unit) -> Unit,
) {
    companion object Key : DependencyKey<ReadAloudClient> {
        override val liveValue: ReadAloudClient by lazy { makeLive() }

        override val testValue: ReadAloudClient = ReadAloudClient(play = { _, _ -> })

        internal fun makeLive(
            send: suspend (Request) -> VoiceHttpResponse = { request ->
                dependency(OpenCodeTransport).request.withVoiceTimeout(60L).voiceSend(request)
            },
            audio: () -> ReadAloudAudio = { MediaReadAloudAudio() },
            clock: () -> Long = { System.currentTimeMillis() },
            sleep: suspend (Long) -> Unit = { delay(it) },
            azureSpacingMs: Long = 3_200L,
        ): ReadAloudClient {
            val engine = ReadAloudEngine(send = send, audio = audio, clock = clock, sleep = sleep, azureSpacingMs = azureSpacingMs)
            return ReadAloudClient(play = { request, onChunkStarted ->
                AppLog.voice.info { "Read aloud: start chars=${request.text.length} voice=${request.voice.id} speed=${request.speed.value}" }
                engine.play(request, onChunkStarted)
                AppLog.voice.info { "Read aloud: finished" }
            })
        }
    }
}
