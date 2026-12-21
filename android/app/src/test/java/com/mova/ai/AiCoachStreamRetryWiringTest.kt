package com.mova.ai

import com.mova.data.WhoopDao
import com.mova.data.WhoopRepository
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * The retry wiring of the streaming OpenAI-compatible leg, not only its predicate. A scripted
 * [OkHttpClient] stands in for the provider, so the real [AiCoach.callOpenAiCompatibleStream] runs
 * end to end: first request, 400 rejection, retry shape, delta delivery. No network, no shared state.
 *
 * Ported from the regression tests in ryanbr/noop#2958 (head 82d059f) by kvnloo.
 */
class AiCoachStreamRetryWiringTest {
    private val rejection =
        """{"error":{"message":"Unsupported parameter: 'max_tokens' is not supported with this model. Use 'max_completion_tokens' instead."}}"""
    private val sse =
        "data: {\"choices\":[{\"delta\":{\"content\":\"Hel\"}}]}\n\n" +
            "data: {\"choices\":[{\"delta\":{\"content\":\"lo\"}}]}\n\n" +
            "data: [DONE]\n\n"

    /** Replies in order (status to body) and records the JSON body of every request it receives. */
    private class Scripted(private val replies: List<Pair<Int, String>>) {
        val bodies = mutableListOf<JSONObject>()
        val client: OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val buffer = Buffer()
            chain.request().body!!.writeTo(buffer)
            bodies += JSONObject(buffer.readUtf8())
            val (code, text) = replies[bodies.size - 1]
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(code).message("scripted")
                .body(text.toResponseBody("application/json".toMediaType())).build()
        }.build()
    }

    private fun coach(): AiCoach {
        val dao = Proxy.newProxyInstance(
            WhoopDao::class.java.classLoader,
            arrayOf(WhoopDao::class.java),
        ) { _, method, _ ->
            throw UnsupportedOperationException("stream path must not touch the repo (${method.name})")
        } as WhoopDao
        return AiCoach(WhoopRepository(dao))
    }

    // "m" is not a gpt-5/gpt-6 name, so the first request carries the classic params.
    private fun stream(scripted: Scripted, deltas: MutableList<String>) = coach().callOpenAiCompatibleStream(
        AiProvider.OPENAI,
        "https://example.test/v1/chat/completions",
        "m",
        "k",
        listOf(ChatMsg(role = "user", text = "hi")),
        "sys",
        { deltas += it },
        client = scripted.client,
    )

    @Test
    fun a400NamingTheParamsRetriesOnceWithModernShapeAndDeliversTheReplyOnce() {
        val scripted = Scripted(listOf(400 to rejection, 200 to sse))
        val deltas = mutableListOf<String>()
        stream(scripted, deltas)
        assertEquals(2, scripted.bodies.size)
        assertTrue(scripted.bodies[0].has("max_tokens") && scripted.bodies[0].has("temperature"))
        assertFalse(scripted.bodies[0].has("max_completion_tokens"))
        assertEquals(4096, scripted.bodies[1].getInt("max_completion_tokens"))
        assertFalse(scripted.bodies[1].has("max_tokens") || scripted.bodies[1].has("temperature"))
        assertEquals(listOf("Hel", "lo"), deltas)
    }

    @Test
    fun anUnrelated400IsNotRetriedAndKeepsTheProviderMessage() {
        val scripted = Scripted(listOf(400 to """{"error":{"message":"Your messages are empty."}}"""))
        val deltas = mutableListOf<String>()
        val failure = runCatching { stream(scripted, deltas) }.exceptionOrNull()
        assertEquals(1, scripted.bodies.size)
        assertNotNull(failure)
        assertTrue(failure!!.message!!.contains("HTTP 400"))
        assertTrue(failure.message!!.contains("Your messages are empty."))
        assertTrue(deltas.isEmpty())
    }

    @Test
    fun aSecond400IsSurfacedNotLooped() {
        val scripted = Scripted(listOf(400 to rejection, 400 to rejection))
        val failure = runCatching { stream(scripted, mutableListOf()) }.exceptionOrNull()
        assertEquals(2, scripted.bodies.size)
        assertNotNull(failure)
        assertTrue(failure!!.message!!.contains("HTTP 400"))
    }
}
