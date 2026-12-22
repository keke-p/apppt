package net.hasumi.apppt.hub

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import net.hasumi.apppt.settings.HubChange
import net.hasumi.apppt.settings.HubRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

const val APP = "net.example.viewer"

object FakeCipher : TokenCipher {
    override fun encrypt(plain: String) = "enc:" + plain.reversed()
    override fun decrypt(encrypted: String) = encrypted.removePrefix("enc:").reversed()
}

fun n(v: Int): JsonElement = JsonPrimitive(v)

/** 応答を決め打ちするサーバー。 */
private class ScriptedApi : HubApi() {
    val requests = mutableListOf<SyncRequest>()
    var reply: (SyncRequest) -> SyncResponse = { SyncResponse(it.since) }

    override fun enroll(server: String, request: EnrollRequest) = EnrollResponse("d1", "token-1")
    override fun sync(server: String, token: String, request: SyncRequest): SyncResponse {
        assertEquals("token-1", token)
        requests += request
        return reply(request)
    }
}

class HubCoreTest {
    @get:Rule
    val tmp = TemporaryFolder()
    private val api = ScriptedApi()
    private val notified = mutableListOf<String>()
    private val file by lazy { File(tmp.root, "hub.json") }
    private val hub by lazy { newHub() }

    private fun newHub() = HubCore(StateStore(file), api, FakeCipher, { mapOf(APP to 3L) }, { notified += it }, { 1000L })
    private suspend fun enrolled() = hub.also { it.enroll("https://s", "12345678", "A") }

    private fun put(key: String, value: JsonElement, base: JsonElement? = null, schema: Int = 1) =
        hub.exchange(HubRequest(APP, schema, listOf(if (base == null) HubChange(key, value) else HubChange(key, value, true, base)))).values

    private fun item(key: String, schema: Int = 1) = hub.state.value.unit(APP, schema).items[key]

    @Test
    fun exchangeAcceptsOnlyChangesBasedOnCurrentValue() {
        assertEquals(mapOf("k" to n(1)), put("k", n(1)).toMap())
        assertEquals("もとの値が無い変更は、既にある値を上書きしない", n(1), put("k", n(2))["k"])
        assertEquals("古い値をもとにした変更も同じ", n(1), put("k", n(3), base = n(9))["k"])
        assertEquals(n(4), put("k", n(4), base = n(1))["k"])
        assertNull("別のスキーマとは混ざらない", hub.exchange(HubRequest(APP, 2)).values["k"])
    }

    @Test
    fun exchangeWithSameValueIsNotPending() = runBlocking {
        enrolled()
        api.reply = { SyncResponse(5, listOf(Entry(APP, 1, "k", n(1), 5))) }
        hub.sync()
        put("k", n(1), base = n(1))
        assertEquals(Item(n(1), 5), item("k"))
    }

    @Test
    fun acceptedChangeIsNoLongerPending() = runBlocking {
        enrolled()
        put("k", n(1))
        api.reply = { r -> SyncResponse(7, r.changes.map { Entry(it.app, it.schemaVersion, it.key, it.value, 7) }) }
        assertEquals(SyncOutcome.OK, hub.sync())
        assertEquals(Item(n(1), 7), item("k"))
        assertEquals("自分の変更では、アプリに知らせない", emptyList<String>(), notified)
        assertEquals(mapOf(APP to 3L), api.requests.single().installed)

        put("k", n(2), base = n(1))
        hub.sync()
        assertEquals(7L, api.requests.last().since)
        assertEquals(listOf(Change(APP, 1, "k", n(2), 7)), api.requests.last().changes)
    }

    @Test
    fun conflictTakesServerValueAndNotifiesApp() = runBlocking {
        enrolled()
        put("k", n(1))
        api.reply = { SyncResponse(9, listOf(Entry(APP, 1, "k", n(5), 3)), conflicts = listOf(Ref(APP, 1, "k"))) }
        hub.sync()
        assertEquals(Item(n(5), 3), item("k"))
        assertEquals(listOf(APP), notified)
    }

    @Test
    fun changeDuringSyncIsKept() = runBlocking {
        enrolled()
        put("k", n(1))
        api.reply = { r ->
            put("k", n(2), base = n(1))
            put("other", n(1))
            SyncResponse(7, r.changes.map { Entry(it.app, it.schemaVersion, it.key, it.value, 6) } + Entry(APP, 1, "other", n(9), 7))
        }
        hub.sync()
        assertEquals("送った変更の続き", Item(n(2), 6, pending = true), item("k"))
        assertEquals("送っていないキーは、次の同期で衝突と判断させる", Item(n(1), 0, pending = true), item("other"))
    }

    @Test
    fun rejectedChangeStaysLocal() = runBlocking {
        enrolled()
        put("k", n(1))
        api.reply = { SyncResponse(1, rejected = listOf(Ref(APP, 1, "k", "value too large"))) }
        hub.sync()
        assertEquals(Item(n(1)), item("k"))
        hub.sync()
        assertTrue(api.requests.last().changes.isEmpty())
    }

    @Test
    fun failureKeepsPendingAndRecovers() = runBlocking {
        enrolled()
        put("k", n(1))
        api.reply = { throw IOException("offline") }
        assertEquals(SyncOutcome.FAILED, hub.sync())
        assertEquals(1, hub.state.value.pendingCount)
        assertNotNull(hub.state.value.lastError)
        api.reply = { r -> SyncResponse(1, r.changes.map { Entry(it.app, it.schemaVersion, it.key, it.value, 1) }) }
        assertEquals(SyncOutcome.OK, hub.sync())
        assertNull(hub.state.value.lastError)
        assertEquals(0, hub.state.value.pendingCount)
    }

    @Test
    fun revokedDeviceStopsUntilEnrolledAgain() = runBlocking {
        enrolled()
        api.reply = { throw HttpStatusException(401) }
        assertEquals(SyncOutcome.REVOKED, hub.sync())
        assertEquals(SyncOutcome.REVOKED, hub.sync())
        assertEquals("失効した後は、サーバーに聞きに行かない", 1, api.requests.size)
        put("k", n(1))
        hub.enroll("https://s", "12345678", "A")
        assertFalse(hub.state.value.revoked)
        api.reply = { SyncResponse(0) }
        hub.sync()
        assertEquals(listOf(Change(APP, 1, "k", n(1), 0)), api.requests.last().changes)
    }

    @Test
    fun notEnrolledKeepsChanges() = runBlocking {
        put("k", n(1))
        assertEquals(SyncOutcome.NOT_ENROLLED, hub.sync())
        assertEquals(1, hub.state.value.pendingCount)
    }

    @Test
    fun stateSurvivesRestartAndTokenIsEncrypted() = runBlocking {
        enrolled()
        put("k", n(1))
        assertFalse(file.readText().contains("token-1"))
        assertEquals(hub.state.value, newHub().state.value)
    }

    @Test
    fun brokenStateFileIsSetAside() {
        file.writeText("""{"since":""")
        assertNotNull(hub.state.value.lastError)
        assertEquals("""{"since":""", File(tmp.root, "hub.json.broken").readText())
        put("k", n(1))
        assertEquals(n(1), newHub().exchange(HubRequest(APP, 1)).values["k"])
    }

    @Test
    fun serverAddress() {
        for (ok in listOf("apps.example.net", " https://apps.example.net/ ", "https://apps.example.net")) {
            assertEquals("https://apps.example.net", HubApi.normalizeServer(ok))
        }
        assertEquals("https://h:8443", HubApi.normalizeServer("h:8443"))
        for (bad in listOf("", "http://apps.example.net", "https://", "https://u:p@h", "https://h/path", "https://h?x", "ftp://h", "a b")) {
            assertNull(bad, HubApi.normalizeServer(bad))
        }
    }

    @Test
    fun appsCanTouchOnlyTheirOwnSettings() {
        assertTrue(SettingsProvider.owns("a.b", "a.b"))
        assertTrue(SettingsProvider.owns("a.b.debug", "a.b"))
        assertFalse(SettingsProvider.owns("a.bc", "a.b"))
        assertFalse(SettingsProvider.owns("a.b", "a.b.debug"))
        assertFalse(SettingsProvider.owns(null, "a.b"))
    }
}
