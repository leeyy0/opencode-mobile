package ai.opencode.feature.voice

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ReadAloudTests {
    private fun body(request: Request): String {
        val buffer = Buffer()
        request.body?.writeTo(buffer)
        return buffer.readUtf8()
    }

    private fun jsonHeaders() = Headers.Builder().add("Content-Type", "application/json").build()

    @Test
    fun chunksStartShortAndKeepTheWholeText() {
        val text = "x".repeat(1000)
        val chunks = ReadAloudChunker.chunks(text)
        assertEquals(listOf(160, 600, 240), chunks.map { it.length })
        assertEquals(text, chunks.joinToString(""))

        val sentence = "First sentence. Second sentence. Third sentence."
        assertEquals(listOf(sentence), ReadAloudChunker.chunks(sentence))
    }

    @Test
    fun ssmlEscapesTextAndUsesTheVoiceLanguage() {
        val ssml = azureSsml("a < b & c > d \"quoted\" 'it'", ReadAloudVoice.AmericanAva)
        assertTrue(ssml.contains("xml:lang=\"en-US\""))
        assertTrue(ssml.contains("<voice name=\"en-US-AvaMultilingualNeural\">"))
        assertTrue(ssml.contains("a &lt; b &amp; c &gt; d &quot;quoted&quot; &apos;it&apos;"))
        assertFalse(ssml.contains("&amp;lt;"))
    }

    @Test
    fun engineNormalizesSynthesizesAndSpacesAzureRequests() = runBlocking {
        var now = 1_000L
        var tokenCalls = 0
        val normalizes = ArrayList<String>()
        val speechBodies = ArrayList<String>()
        val speechAuth = ArrayList<String>()
        val delays = ArrayList<Long>()
        val played = ArrayList<Pair<ByteArray, Float>>()
        val audio = object : ReadAloudAudio {
            override suspend fun play(data: ByteArray, speed: Float) {
                played += data to speed
            }
            override suspend fun stop() {}
        }
        val engine = ReadAloudEngine(
            send = { request ->
                when {
                    request.url.encodedPath == "/tts/normalize" -> {
                        val text = Json.parseToJsonElement(body(request)).jsonObject["text"]!!.jsonPrimitive.content
                        normalizes += text
                        VoiceHttpResponse(
                            200,
                            jsonHeaders(),
                            """{"text":"Spoken $text"}""".toByteArray(),
                        )
                    }
                    request.url.encodedPath == "/tts/azure-token" -> {
                        tokenCalls += 1
                        VoiceHttpResponse(
                            200,
                            jsonHeaders(),
                            """{"token":"token-$tokenCalls","region":"westeurope","expiresAt":${now + 8 * 60 * 1000}}""".toByteArray(),
                        )
                    }
                    request.url.host == "westeurope.tts.speech.microsoft.com" -> {
                        speechBodies += body(request)
                        speechAuth += request.header("Authorization").orEmpty()
                        VoiceHttpResponse(200, Headers.headersOf("Content-Type", "audio/wav"), byteArrayOf(1, 2, 3, 4))
                    }
                    else -> error("unexpected request ${request.url}")
                }
            },
            audio = { audio },
            clock = { now },
            sleep = { wait ->
                delays += wait
                now += wait
            },
            azureSpacingMs = 3_200,
        )
        val text = "First sentence. " + "more words ".repeat(30) + "done."
        val request = ReadAloudRequest(
            text = text,
            voice = ReadAloudVoice.BritishRyan,
            speed = ReadAloudSpeed.Faster,
            apiKey = "  shotgun-key  ",
        )
        val started = ArrayList<Pair<Int, Int>>()
        engine.play(request) { index, total -> started += index to total }

        val chunks = ReadAloudChunker.chunks(text)
        assertEquals(2, chunks.size)
        assertEquals(listOf(0 to 2, 1 to 2), started)
        assertEquals(chunks, normalizes)
        assertEquals(1, tokenCalls)
        assertEquals(2, played.size)
        assertEquals(1.2f, played.first().second)
        assertEquals(listOf(3_200L), delays)
        assertEquals(listOf("Bearer token-1", "Bearer token-1"), speechAuth)
        assertTrue(speechBodies.first().contains("<voice name=\"en-GB-RyanNeural\">"))
        assertTrue(speechBodies.first().contains("Spoken "))
        assertTrue(speechBodies.first().contains("xml:lang=\"en-GB\""))
    }

    @Test
    fun engineRefreshesAnExpiredTokenAndMapsErrors() = runBlocking {
        var now = 1_000L
        var tokenCalls = 0
        var speechCalls = 0
        val audio = object : ReadAloudAudio {
            override suspend fun play(data: ByteArray, speed: Float) {}
            override suspend fun stop() {}
        }
        val engine = ReadAloudEngine(
            send = { request ->
                when {
                    request.url.encodedPath == "/tts/normalize" ->
                        VoiceHttpResponse(200, jsonHeaders(), """{"text":"ok"}""".toByteArray())
                    request.url.encodedPath == "/tts/azure-token" -> {
                        tokenCalls += 1
                        VoiceHttpResponse(
                            200,
                            jsonHeaders(),
                            """{"token":"token-$tokenCalls","region":"westeurope","expiresAt":${now + 60_000}}""".toByteArray(),
                        )
                    }
                    else -> {
                        speechCalls += 1
                        VoiceHttpResponse(200, Headers.Builder().build(), byteArrayOf(1))
                    }
                }
            },
            audio = { audio },
            clock = { now },
            sleep = { now += it },
            azureSpacingMs = 0,
        )
        val request = ReadAloudRequest("hello", ReadAloudVoice.BritishRyan, ReadAloudSpeed.Normal, "key")
        engine.play(request) { _, _ -> }
        assertEquals(1, tokenCalls)
        now += 61_000
        engine.play(request) { _, _ -> }
        assertEquals(2, tokenCalls)
        assertEquals(2, speechCalls)

        val unauthorized = ReadAloudEngine(
            send = { VoiceHttpResponse(401, Headers.Builder().build(), byteArrayOf()) },
            audio = { audio },
            clock = { now },
            sleep = {},
            azureSpacingMs = 0,
        )
        try {
            unauthorized.play(request) { _, _ -> }
            fail("expected unauthorized")
        } catch (error: ReadAloudException) {
            assertEquals(ReadAloudFailure.Unauthorized, error.failure)
        }
    }
}
