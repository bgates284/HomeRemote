package app.homeremote

import app.homeremote.ring.*
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Against a stand-in for Ring's servers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RingTest {
    private val server = MockWebServer().apply { start() }
    private val http = OkHttpClient()
    private var key: RingKey? = null
    private val url = server.url("").toString().trimEnd('/')
    private val account = RingAccount(http, { key }, { key = it }, "$url/oauth", "$url/api", "$url/app")

    @After fun done() = server.shutdown()

    private fun reply(status: Int, body: String) = server.enqueue(MockResponse().setResponseCode(status).setBody(body))
    private fun tokens(n: Int) = """{"access_token":"access$n","refresh_token":"refresh$n","expires_in":3600}"""
    private fun taken() = server.takeRequest(3, TimeUnit.SECONDS)!!

    @Test fun signsInWithACode() = runBlocking {
        reply(412, """{"tsv_state":"sms","phone":"+1 ***55"}""")
        reply(400, """{"error":"Verification Code is invalid or expired"}""")
        reply(200, tokens(1))
        val asked = runCatching { account.signIn("me@example.com", "secret", "") }.exceptionOrNull()
        assertEquals("Ring has sent a code to +1 ***55.", (asked as CodeNeeded).message)
        assertTrue(runCatching { account.signIn("me@example.com", "secret", "000000") }.exceptionOrNull() is CodeNeeded)
        assertNull(key)
        account.signIn("me@example.com", "secret", "123456")
        val sent = List(3) { taken() }
        assertEquals("123456", sent[2].getHeader("2fa-code"))
        assertEquals("the phone keeps its id between tries", 1, sent.map { it.getHeader("hardware_id") }.toSet().size)
        assertEquals(RingKey("refresh1", sent[0].getHeader("hardware_id")!!), key)
        assertFalse("secret" in key.toString())
    }

    @Test fun listsDoorbellsAndRenewsTheSignIn() = runBlocking {
        key = RingKey("refresh0", "phone")
        reply(200, tokens(1))
        reply(401, "")
        reply(200, tokens(2))
        reply(200, """{"doorbots":[{"id":7,"description":"Front door","battery_life":"83","alerts":{"connection":"online"},"settings":{}}],
            "authorized_doorbots":[{"id":8,"description":"Mum's","battery_life":null,"alerts":{"connection":"offline"}}],"stickup_cams":[]}""")
        assertEquals(listOf(Doorbell(7, "Front door", true, 83), Doorbell(8, "Mum's", false)), account.doorbells())
        assertEquals("refresh0", JSONObject(taken().body.readUtf8()).getString("refresh_token"))
        assertEquals("Bearer access1", taken().getHeader("Authorization"))
        assertEquals("refresh1", JSONObject(taken().body.readUtf8()).getString("refresh_token"))
        assertEquals("Bearer access2", taken().getHeader("Authorization"))
        assertEquals("refresh2", key!!.token)
        reply(200, """{"ticket":"t1"}""") // the same access token still does
        assertEquals("t1", account.ticket())
    }

    @Test fun onlyForgetsASignInThatRingRefuses() = runBlocking {
        key = RingKey("refresh0", "phone")
        reply(503, "busy")
        assertTrue(runCatching { account.doorbells() }.exceptionOrNull() is IOException)
        assertEquals("refresh0", key!!.token)
        reply(401, """{"error":"invalid_grant"}""")
        assertTrue(runCatching { account.doorbells() }.exceptionOrNull() is SignedOut)
        assertNull(key)
    }

    /** Hangs up when the app does, as a real server would. */
    private open class RingSide : WebSocketListener() {
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
    }

    private class FakePeer : Peer {
        val did = LinkedBlockingQueue<String>()
        override var onCandidate: (String, Int) -> Unit = { _, _ -> }
        override var onVideo: () -> Unit = {}
        override var onLost: () -> Unit = {}
        override suspend fun offer(): String { onCandidate("mine", 0); return "my offer" }
        override suspend fun answer(sdp: String) { did += "answer $sdp"; onVideo() }
        override fun candidate(candidate: String, line: Int) { did += "candidate $candidate $line" }
        override fun talk(on: Boolean) { did += "talk $on" }
        override fun close() { did += "close" }
    }

    @Test fun liveView() = runBlocking {
        val got = LinkedBlockingQueue<JSONObject>()
        var ring: WebSocket? = null
        server.enqueue(MockResponse().withWebSocketUpgrade(object : RingSide() {
            override fun onOpen(webSocket: WebSocket, response: Response) { ring = webSocket }
            override fun onMessage(webSocket: WebSocket, text: String) { got += JSONObject(text) }
        }))
        fun next() = got.poll(3, TimeUnit.SECONDS)!!
        fun say(method: String, body: String) = ring!!.send("""{"method":"$method","body":{"doorbot_id":7,"session_id":"s",$body}}""")
        val peer = FakePeer()
        fun did() = peer.did.poll(3, TimeUnit.SECONDS)
        val live = CompletableDeferred<Unit>()
        val call = RingCall(http, 7, peer, "$url/ws")
        var ended: Throwable? = null
        val job = launch(Dispatchers.IO) { try { call.run("t1") { live.complete(Unit) } } catch (e: IOException) { ended = e } }

        val offer = next()
        assertEquals("live_view", offer.getString("method"))
        assertEquals("my offer", offer.getJSONObject("body").getString("sdp"))
        assertEquals("the offer goes first", "ice", next().getString("method"))
        say("session_created", "\"x\":1")
        say("ice", "\"ice\":\"early\",\"mlineindex\":1")
        say("sdp", "\"type\":\"answer\",\"sdp\":\"their answer\"")
        assertEquals("answer their answer", did())
        assertEquals("candidate early 1", did())
        withTimeout(3000) { live.await() }
        assertEquals("activate_session", next().getString("method"))
        assertEquals("stream_options", next().getString("method"))

        call.talk(true) // before the doorbell is ready for it
        assertEquals("talk true", did())
        say("notification", "\"is_ok\":true,\"text\":\"camera_connected\"")
        next().let { assertEquals("camera_options", it.getString("method")); assertFalse(it.getJSONObject("body").getBoolean("stealth_mode")) }
        call.talk(false)
        assertEquals("talk false", did())
        assertTrue(next().getJSONObject("body").getBoolean("stealth_mode"))

        say("close", "\"reason\":{\"code\":0,\"text\":\"\"}")
        withTimeout(3000) { job.join() }
        assertEquals("The live view has ended.", ended!!.message)
        assertEquals("close", did())
        val request = taken()
        assertTrue(request.path!!.endsWith("token=t1"))
        assertEquals(RingAccount.AGENT, request.getHeader("User-Agent"))
    }

    @Test fun givesUpWithoutVideoAndClosesWhenCancelled() = runBlocking {
        repeat(2) { server.enqueue(MockResponse().withWebSocketUpgrade(object : RingSide() {})) }
        val silent = FakePeer()
        val why = runCatching { RingCall(http, 7, silent, "$url/ws", patience = 300).run("t") {} }.exceptionOrNull()
        assertTrue(why.toString(), why!!.message!!.startsWith("The doorbell didn't send any video"))
        assertTrue("close" in silent.did)
        val peer = FakePeer()
        val job = launch(Dispatchers.IO) { RingCall(http, 7, peer, "$url/ws").run("t") {} }
        delay(300)
        withTimeout(3000) { job.cancelAndJoin() }
        assertTrue("close" in peer.did)
    }
}
