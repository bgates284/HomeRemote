package app.homeremote.ring

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

data class Doorbell(val id: Long, val name: String, val online: Boolean, val battery: Int? = null, val liveOff: Boolean = false)

/** What is kept of a sign-in: a token, which Ring replaces at every use, and the id this phone goes by. */
data class RingKey(val token: String, val phone: String)

/** Ring wants the code it has just sent; [message] says where to. */
class CodeNeeded(message: String) : IOException(message)

/** Ring no longer accepts the saved sign-in. */
class SignedOut : IOException("Ring has signed this app out. Sign in again.")

/**
 * A Ring account, by the way Ring's own app talks to it. Ring doesn't document or support this for others
 * (its official API needs a subscription), so it can change without notice. Worked out from the
 * ring-client-api project (MIT, github.com/dgreif/ring).
 */
class RingAccount(
    private val http: OkHttpClient,
    private val load: () -> RingKey?,
    private val save: (RingKey?) -> Unit,
    private val oauth: String = "https://oauth.ring.com/oauth/token",
    private val api: String = "https://api.ring.com/clients_api",
    private val app: String = "https://prd-api-us.prd.rings.solutions/api/v1",
) {
    private class Answer(val status: Int, val text: String) {
        val ok get() = status in 200..299
        val json: JSONObject? = try { JSONObject(text) } catch (_: JSONException) { null }
    }

    private val lock = Mutex()
    private var access: String? = null
    private var accessUntil = 0L
    /** Has to stay the same between asking for a code and using it. */
    private var phone = UUID.randomUUID().toString()

    val signedIn get() = load() != null

    /** The password goes to Ring only and isn't kept. Throws [CodeNeeded] when Ring wants a code as well. */
    suspend fun signIn(email: String, password: String, code: String) = lock.withLock {
        val answer = token(JSONObject().put("grant_type", "password").put("username", email).put("password", password), phone, code)
        val said = answer.json?.optString("error").orEmpty()
        when {
            answer.ok -> keep(answer, phone)
            answer.status == 412 -> throw CodeNeeded(
                if (answer.json?.optString("tsv_state") == "totp") "Enter the code from your authenticator app."
                else "Ring has sent a code to ${answer.json?.optString("phone").orEmpty().ifEmpty { "your phone or email" }}.",
            )
            answer.status == 400 && said.startsWith("Verification Code") -> throw CodeNeeded("That code wasn't right, or is too old. Try again.")
            answer.status == 429 || "too many requests" in answer.text -> throw IOException("Ring has had too many tries. Wait 10 minutes.")
            answer.status == 400 || answer.status == 401 -> throw IOException("Ring didn't accept that email and password.")
            else -> throw IOException("Ring's server said no (${answer.status})")
        }
    }

    fun signOut() {
        access = null
        save(null)
    }

    suspend fun doorbells(): List<Doorbell> {
        val all = call("GET", "$api/ring_devices", null)
        return listOf("doorbots", "authorized_doorbots").flatMap { kind ->
            val list = all.optJSONArray(kind) ?: return@flatMap emptyList()
            (0 until list.length()).mapNotNull { list.optJSONObject(it) }
        }.map { d ->
            Doorbell(
                d.getLong("id"),
                d.optString("description").ifBlank { "Doorbell" },
                d.optJSONObject("alerts")?.optString("connection") != "offline",
                if (d.isNull("battery_life")) null else d.optString("battery_life").toDoubleOrNull()?.toInt()?.coerceIn(0, 100),
                d.optJSONObject("settings")?.optBoolean("live_view_disabled") == true,
            )
        }.distinctBy { it.id }
    }

    /** Lets one live view connect. */
    suspend fun ticket(): String = call("POST", "$app/clap/ticket/request/signalsocket", JSONObject())
        .optString("ticket").ifEmpty { throw IOException(ODD) }

    private suspend fun call(method: String, url: String, body: JSONObject?): JSONObject {
        var answer = send(method, url, body, access(false))
        if (answer.status == 401) answer = send(method, url, body, access(true))
        // Ring forgets phones it hasn't heard from for a while.
        if (answer.status == 404 && load()?.phone.orEmpty().let { it.isNotEmpty() && it in answer.text }) {
            val device = JSONObject().put("hardware_id", load()?.phone).put("os", "android")
                .put("metadata", JSONObject().put("api_version", 11).put("device_model", "Home Remote"))
            send("POST", "$api/session", JSONObject().put("device", device), access(false))
            answer = send(method, url, body, access(false))
        }
        if (!answer.ok) throw IOException("Ring's server said no (${answer.status})")
        return answer.json ?: throw IOException(ODD)
    }

    private suspend fun access(renew: Boolean): String = lock.withLock {
        access?.takeIf { !renew && System.nanoTime() < accessUntil }?.let { return it }
        val key = load() ?: throw SignedOut()
        // The old token dies as the new one is made, so this must not be cut short before the new one is saved.
        withContext(NonCancellable) {
            val answer = token(JSONObject().put("grant_type", "refresh_token").put("refresh_token", key.token), key.phone, "")
            if (!answer.ok) {
                if (answer.status in 400..401 && answer.json?.optString("error") == "invalid_grant") {
                    signOut()
                    throw SignedOut()
                }
                throw IOException("Ring's server said no (${answer.status})")
            }
            keep(answer, key.phone)
        }
    }

    private fun keep(answer: Answer, phone: String): String {
        val token = answer.json?.optString("refresh_token").orEmpty()
        val now = answer.json?.optString("access_token").orEmpty()
        if (token.isEmpty() || now.isEmpty()) throw IOException(ODD)
        save(RingKey(token, phone))
        access = now
        accessUntil = System.nanoTime() + ((answer.json?.optLong("expires_in", 3600) ?: 3600) - 60) * 1_000_000_000
        return now
    }

    private suspend fun token(grant: JSONObject, phone: String, code: String) = request(
        Request.Builder().url(oauth).post(json(grant.put("client_id", "ring_official_android").put("scope", "client")))
            .header("2fa-support", "true").header("2fa-code", code).header("hardware_id", phone),
    )

    private suspend fun send(method: String, url: String, body: JSONObject?, access: String) = request(
        Request.Builder().url(url).method(method, body?.let(::json))
            .header("Authorization", "Bearer $access").header("hardware_id", load()?.phone.orEmpty()),
    )

    private suspend fun request(request: Request.Builder): Answer = withContext(Dispatchers.IO) {
        http.newCall(request.header("User-Agent", AGENT).header("Accept", "application/json").build()).execute()
            .use { Answer(it.code, it.body?.string().orEmpty()) }
    }

    private fun json(o: JSONObject) = o.toString().toRequestBody("application/json".toMediaType())

    companion object {
        /** Ring hangs up on anything else. */
        const val AGENT = "android:com.ringapp"
        private const val ODD = "Ring's server gave an answer this app doesn't understand"
    }
}
