package app.homeremote.ring

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

/** This phone's end of the video and sound. Its callbacks may come on any thread. */
interface Peer {
    var onCandidate: (candidate: String, line: Int) -> Unit
    var onVideo: () -> Unit
    var onLost: () -> Unit
    suspend fun offer(): String
    suspend fun answer(sdp: String)
    fun candidate(candidate: String, line: Int)
    fun talk(on: Boolean)
    fun close()
}

/** One live view: agrees with Ring's server how [peer] and the doorbell reach each other, and keeps it going. */
class RingCall(
    private val http: OkHttpClient,
    private val doorbell: Long,
    private val peer: Peer,
    private val server: String = "https://api.prod.signalling.ring.devices.a2z.com/ws",
    private val patience: Long = 30_000,
) {
    // Everything that happens goes through here, one at a time and in order.
    private val steps = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val dialog = UUID.randomUUID().toString()
    private lateinit var socket: WebSocket
    private var session: String? = null
    private var answered = false
    private var cameraReady = false
    private var talking = false
    private val early = ArrayList<Pair<String, Int>>()

    fun talk(on: Boolean) = post {
        talking = on
        peer.talk(on)
        if (cameraReady) speaker()
    }

    /** Returns only by being cancelled, or with an [IOException] that says why the view ended. */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun run(ticket: String, onLive: () -> Unit) = withContext(Dispatchers.Default.limitedParallelism(1)) {
        var live = false
        peer.onCandidate = { candidate, line ->
            post { send("ice", JSONObject().put("ice", candidate).put("mlineindex", line)) }
        }
        peer.onVideo = { post { if (!live) { live = true; onLive() } } }
        peer.onLost = { post { throw IOException("Lost the connection to the doorbell.") } }
        val url = "$server?api_version=4.0&auth_type=ring_solutions&client_id=ring_site-${UUID.randomUUID()}&token=$ticket"
        socket = http.newWebSocket(Request.Builder().url(url).header("User-Agent", RingAccount.AGENT).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = post {
                val sdp = peer.offer()
                val options = JSONObject().put("audio_enabled", true).put("video_enabled", true)
                send("live_view", JSONObject().put("stream_options", options).put("sdp", sdp))
            }
            override fun onMessage(webSocket: WebSocket, text: String) = post { handle(text) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = post { throw IOException("Ring ended the live view.") }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = post { throw IOException("Couldn't stay connected to Ring.", t) }
        })
        try {
            coroutineScope {
                launch {
                    while (true) {
                        delay(5000)
                        if (session != null) send("ping")
                    }
                }
                launch {
                    delay(patience)
                    if (!live) throw IOException("The doorbell didn't send any video. Try again, or check that it works in the Ring app.")
                }
                for (step in steps) step()
            }
        } finally {
            withContext(NonCancellable) {
                send("close", JSONObject().put("reason", JSONObject().put("code", 0).put("text", "")))
                socket.close(1000, null)
                steps.close()
                peer.close()
            }
        }
    }

    private fun post(step: suspend () -> Unit) { steps.trySend(step) }

    private fun send(method: String, body: JSONObject = JSONObject()) {
        body.put("doorbot_id", doorbell)
        session?.let { body.put("session_id", it) }
        socket.send(JSONObject().put("method", method).put("dialog_id", dialog).put("body", body).toString())
    }

    private suspend fun handle(text: String) {
        val message = try { JSONObject(text) } catch (_: JSONException) { return }
        val body = message.optJSONObject("body") ?: return
        if (body.optLong("doorbot_id") != doorbell) return
        val from = body.optString("session_id")
        val method = message.optString("method")
        if (session == null && from.isNotEmpty() && method in listOf("session_created", "session_started")) session = from
        if (from.isNotEmpty() && from != session) return
        when (method) {
            "sdp" -> {
                peer.answer(body.optString("sdp"))
                answered = true
                early.forEach { (candidate, line) -> peer.candidate(candidate, line) }
                early.clear()
                send("activate_session") // or it stops after 70 seconds
                send("stream_options", JSONObject().put("audio_enabled", true).put("video_enabled", true))
            }
            "ice" -> {
                val candidate = body.optString("ice") to body.optInt("mlineindex")
                if (answered) peer.candidate(candidate.first, candidate.second) else early += candidate
            }
            "ping" -> send("pong")
            "notification" -> if (body.optString("text") == "camera_connected") {
                cameraReady = true
                if (talking) speaker()
            }
            "close" -> {
                val reason = body.optJSONObject("reason")
                val code = reason?.optInt("code") ?: 0
                throw IOException(if (code == 0) "The live view has ended." else "Ring ended the live view (${reason?.optString("text")?.take(120)})")
            }
        }
    }

    /** The doorbell keeps its own speaker off until told that someone will talk. */
    private fun speaker() = send("camera_options", JSONObject().put("stealth_mode", !talking))
}
