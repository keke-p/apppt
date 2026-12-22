package net.hasumi.apppt.hub

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.net.URL

@Serializable
data class EnrollRequest(val code: String, val name: String)

@Serializable
data class EnrollResponse(val deviceId: String, val token: String)

@Serializable
data class Change(val app: String, val schemaVersion: Int, val key: String, val value: JsonElement, val baseRev: Long)

@Serializable
data class SyncRequest(val since: Long, val changes: List<Change>, val installed: Map<String, Long>)

@Serializable
data class Entry(val app: String, val schemaVersion: Int, val key: String, val value: JsonElement, val rev: Long)

@Serializable
data class Ref(val app: String, val schemaVersion: Int, val key: String, val reason: String = "")

@Serializable
data class SyncResponse(
    val rev: Long,
    val entries: List<Entry> = emptyList(),
    val conflicts: List<Ref> = emptyList(),
    val rejected: List<Ref> = emptyList(),
)

@Serializable
data class Release(
    val `package`: String,
    val label: String,
    val versionCode: Long,
    val versionName: String,
    val changelog: String = "",
    val downloadUrl: String,
)

@Serializable
data class ReleasesResponse(val releases: List<Release>)

/** サーバーが 2xx 以外を返した。 */
class HttpStatusException(val status: Int) : IOException("server returned $status")

/** apppt の設定 API（SPEC §7.2）。呼び出しはブロックする。 */
open class HubApi {
    open fun enroll(server: String, request: EnrollRequest): EnrollResponse =
        call("POST", "$server/api/devices/enroll", null, EnrollResponse.serializer(), body(EnrollRequest.serializer(), request))

    open fun sync(server: String, token: String, request: SyncRequest): SyncResponse =
        call("POST", "$server/api/sync", token, SyncResponse.serializer(), body(SyncRequest.serializer(), request))

    open fun releases(server: String, token: String): List<Release> =
        call("GET", "$server/api/releases", token, ReleasesResponse.serializer(), null).releases

    private fun <T> body(serializer: KSerializer<T>, value: T) =
        StateStore.json.encodeToString(serializer, value).toByteArray()

    private fun <T> call(method: String, url: String, token: String?, serializer: KSerializer<T>, body: ByteArray?): T {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = TIMEOUT_MS
            c.readTimeout = TIMEOUT_MS
            c.instanceFollowRedirects = false // 端末トークンを別のサーバーに送らない
            c.useCaches = false
            if (token != null) c.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
            }
            val status = c.responseCode
            if (status !in 200..299) throw HttpStatusException(status)
            val text = c.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
            return try {
                StateStore.json.decodeFromString(serializer, text)
            } catch (e: SerializationException) {
                throw IOException("unexpected response", e)
            }
        } finally {
            c.disconnect()
        }
    }

    companion object {
        private const val TIMEOUT_MS = 15_000

        /** 入力された URL を `https://host[:port]` に整える。使えない形なら null。 */
        fun normalizeServer(input: String): String? {
            val text = input.trim()
            val uri = try {
                URI(if ("://" in text) text else "https://$text")
            } catch (e: URISyntaxException) {
                return null
            }
            if (uri.scheme != "https" || uri.host.isNullOrEmpty() || uri.userInfo != null) return null
            if (uri.rawPath.orEmpty().trim('/').isNotEmpty() || uri.query != null || uri.fragment != null) return null
            return "https://${uri.rawAuthority}"
        }
    }
}
