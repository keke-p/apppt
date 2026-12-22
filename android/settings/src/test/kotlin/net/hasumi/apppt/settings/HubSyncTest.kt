package net.hasumi.apppt.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** ハブの代わり。もとにした値が今の値と違う変更は採用しない（SPEC §7.1）。 */
private class FakeHub : HubLink {
    val values = mutableMapOf<Int, MutableMap<String, JsonElement>>()
    val requests = mutableListOf<HubRequest>()
    @Volatile var available = true
    @Volatile var duringSync: suspend () -> Unit = {}
    private var listener: () -> Unit = {}

    override suspend fun sync(request: HubRequest): HubResponse? {
        if (!available) return null
        val out = synchronized(this) {
            requests += request
            val v = values.getOrPut(request.schemaVersion) { mutableMapOf() }
            for (c in request.changes) {
                val current = v[c.key]
                if (current == null || (c.hasBase && c.base == current)) v[c.key] = c.value
            }
            HubResponse(JsonObject(v.toMap()))
        }
        duringSync()
        return out
    }

    override fun setListener(listener: () -> Unit) {
        this.listener = listener
    }

    /** 他の端末の変更がサーバーから届いた。 */
    fun remote(key: String, value: JsonElement, notify: Boolean = true, schemaVersion: Int = 3) {
        synchronized(this) { values.getOrPut(schemaVersion) { mutableMapOf() }[key] = value }
        if (notify) listener()
    }

    fun value(key: String, schemaVersion: Int = 3) = synchronized(this) { values[schemaVersion]?.get(key) }
    fun sentKeys() = synchronized(this) { requests.flatMap { r -> r.changes.map { it.key } } }
}

class HubSyncTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scopes = mutableListOf<CoroutineScope>()
    private val hub = FakeHub()

    @After
    fun close() = runBlocking { closeAll() }

    private suspend fun closeAll() {
        scopes.forEach { it.coroutineContext.job.cancelAndJoin() }
        scopes.clear()
    }

    /** [auto] が false なら自動の同期を止め、syncWithHub を呼んだときだけ同期する。 */
    private fun open(file: File, auto: Boolean = false, schemaVersion: Int = 3, link: HubLink? = hub): AppSettings<ViewerSettings> {
        val scope = CoroutineScope(Dispatchers.IO + Job())
        scopes += scope
        return AppSettings.createInternal(
            file, ViewerSettings.serializer(), schemaVersion, ViewerSettings(), viewerMigrations.filter { it.to <= schemaVersion },
            TEST_APP, scope, hub = link, autoSync = auto,
        )
    }

    private suspend fun eventually(what: String, check: suspend () -> Boolean) {
        try {
            withTimeout(5_000) { while (!check()) delay(10) }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("timed out: $what", e)
        }
    }

    private fun file(name: String = "s.json") = File(tmp.root, name)

    @Test
    fun onlyChangedSyncedKeysAreSent() = runBlocking {
        val s = open(file())
        s.update { it.copy(fontSizeSp = 20, lastOpenedDir = "/x", apiToken = "secret") }
        assertTrue(s.syncWithHub())
        assertEquals(listOf("fontSizeSp"), hub.sentKeys())
        assertEquals(JsonPrimitive(20), hub.value("fontSizeSp"))

        s.syncWithHub()
        assertEquals("揃った後は何も送らない", listOf("fontSizeSp"), hub.sentKeys())
    }

    @Test
    fun changesReachTheOtherDevice() = runBlocking {
        val a = open(file("a"))
        val b = open(file("b"))
        a.update { it.copy(fontSizeSp = 20, theme = "dark") }
        a.syncWithHub()
        b.update { it.copy(lastOpenedDir = "/b") }
        b.syncWithHub()
        assertEquals(ViewerSettings(fontSizeSp = 20, theme = "dark", lastOpenedDir = "/b"), b.get())

        b.update { it.copy(theme = "light") } // 既定値へ戻す変更も伝わる
        b.syncWithHub()
        a.syncWithHub()
        assertEquals("light", a.get().theme)
    }

    @Test
    fun joiningDeviceDoesNotOverwriteButAddsMissing() = runBlocking {
        hub.remote("fontSizeSp", JsonPrimitive(20))
        val s = open(file())
        s.update { it.copy(fontSizeSp = 12, theme = "dark") }
        s.syncWithHub()
        assertEquals(20, s.get().fontSizeSp)
        assertEquals(JsonPrimitive(20), hub.value("fontSizeSp"))
        assertEquals(JsonPrimitive("dark"), hub.value("theme_name"))
    }

    @Test
    fun staleChangeLosesToHub() = runBlocking {
        val s = open(file())
        s.update { it.copy(fontSizeSp = 18) }
        s.syncWithHub()
        hub.remote("fontSizeSp", JsonPrimitive(30), notify = false)
        s.update { it.copy(fontSizeSp = 19) }
        s.syncWithHub()
        assertEquals(30, s.get().fontSizeSp)
        assertEquals(JsonPrimitive(30), hub.value("fontSizeSp"))
    }

    @Test
    fun changeMadeDuringSyncIsKeptAndSentNext() = runBlocking {
        val s = open(file())
        s.update { it.copy(fontSizeSp = 18) }
        hub.duringSync = { s.update { it.copy(fontSizeSp = 19) } }
        s.syncWithHub()
        hub.duringSync = {}
        assertEquals(19, s.get().fontSizeSp)
        s.syncWithHub()
        assertEquals(JsonPrimitive(19), hub.value("fontSizeSp"))
        assertEquals(19, s.get().fontSizeSp)
    }

    @Test
    fun invalidAndForeignValuesFromHubAreIgnored() = runBlocking {
        val s = open(file())
        s.update { it.copy(lastOpenedDir = "/mine") }
        hub.remote("fontSizeSp", JsonPrimitive("big"))
        hub.remote("unknown", JsonPrimitive(1))
        hub.remote("lastOpenedDir", JsonPrimitive("/theirs"))
        hub.remote("apiToken", JsonPrimitive("theirs"))
        hub.remote("theme_name", JsonPrimitive("dark"))
        s.syncWithHub()
        assertEquals(ViewerSettings(theme = "dark", lastOpenedDir = "/mine"), s.get())
    }

    @Test
    fun syncStateSurvivesRestartAndImport() = runBlocking {
        val f = file()
        var s = open(f)
        s.update { it.copy(fontSizeSp = 18) }
        s.syncWithHub()
        closeAll()
        s = open(f)
        s.importJson(settingsFile("""{"fontSizeSp": 22}"""))
        s.syncWithHub()
        assertEquals("取り込んだ値は、衝突せずに送られる", JsonPrimitive(22), hub.value("fontSizeSp"))
        assertEquals(22, s.get().fontSizeSp)
    }

    @Test
    fun newSchemaStartsItsOwnUnit() = runBlocking {
        val f = file()
        var s = open(f, schemaVersion = 2)
        s.update { it.copy(fontSizeSp = 18) }
        s.syncWithHub()
        closeAll()
        s = open(f, schemaVersion = 3)
        s.syncWithHub()
        assertEquals(JsonPrimitive(18), hub.value("fontSizeSp", schemaVersion = 3))
        assertFalse(hub.requests.last().changes.single().hasBase)
        hub.remote("fontSizeSp", JsonPrimitive(99), schemaVersion = 2)
        s.syncWithHub()
        assertEquals(18, s.get().fontSizeSp)
    }

    @Test
    fun worksWithoutHub() = runBlocking {
        val none = open(file("none"), link = null)
        assertFalse(none.syncWithHub())
        none.update { it.copy(fontSizeSp = 18) }
        assertEquals(18, none.get().fontSizeSp)

        hub.available = false
        val s = open(file(), auto = true)
        s.update { it.copy(fontSizeSp = 18) }
        assertFalse(s.syncWithHub())
        assertEquals(18, s.get().fontSizeSp)
        hub.available = true
        assertTrue(s.syncWithHub())
        assertEquals("ハブが使えるようになったら、溜まった変更を送る", JsonPrimitive(18), hub.value("fontSizeSp"))
    }

    @Test
    fun automaticSync() = runBlocking {
        hub.remote("theme_name", JsonPrimitive("dark"))
        val s = open(file(), auto = true)
        withTimeout(5_000) { s.flow.first { it.theme == "dark" } } // 起動時

        s.update { it.copy(fontSizeSp = 21) } // アプリの変更
        eventually("change reaches the hub") { hub.value("fontSizeSp") == JsonPrimitive(21) }

        hub.remote("vertical", JsonPrimitive(false)) // ハブからの通知
        withTimeout(5_000) { s.flow.first { !it.vertical } }

        delay(1_200) // 揃った後に、同期が同期を呼び続けないこと
        val n = synchronized(hub) { hub.requests.size }
        delay(1_200)
        assertEquals(n, synchronized(hub) { hub.requests.size })
    }

    @Test
    fun hubFailureDoesNotStopAutomaticSync() = runBlocking {
        var fail = true
        val flaky = object : HubLink by hub {
            override suspend fun sync(request: HubRequest): HubResponse? {
                if (fail) error("boom")
                return hub.sync(request)
            }
        }
        val s = open(file(), auto = true, link = flaky)
        s.update { it.copy(fontSizeSp = 18) }
        delay(700)
        fail = false
        s.update { it.copy(fontSizeSp = 19) }
        eventually("sync resumes") { hub.value("fontSizeSp") == JsonPrimitive(19) }
    }
}
