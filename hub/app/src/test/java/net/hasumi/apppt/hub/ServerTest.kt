package net.hasumi.apppt.hub

import kotlinx.coroutines.runBlocking
import net.hasumi.apppt.settings.HubChange
import net.hasumi.apppt.settings.HubRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNotNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.util.Base64

/**
 * 本物の apppt サーバーにつないで、2台分のハブを同期させる。
 * 環境変数 APPPT_TEST_SERVER にサーバーのバイナリ（`go build` したもの）を渡したときだけ動く。
 */
class ServerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val port = ServerSocket(0).use { it.localPort }
    private val base = "http://127.0.0.1:$port"
    private val data by lazy { tmp.newFolder("data") }
    private var process: Process? = null

    @Before
    fun start() {
        val bin = System.getenv("APPPT_TEST_SERVER")
        assumeNotNull(bin)
        launch(bin)
    }

    private fun launch(bin: String = System.getenv("APPPT_TEST_SERVER")) {
        process = ProcessBuilder(bin).redirectErrorStream(true).redirectOutput(File(tmp.root, "server.log")).apply {
            environment() += mapOf(
                "LISTEN" to "127.0.0.1:$port", "DATA_DIR" to data.path, "PUBLIC_BASE_URL" to base,
                "SIGNING_KEY" to "k".repeat(32), "UPLOAD_TOKEN" to "u".repeat(24), "VIEW_TOKEN" to "v".repeat(24), "ADMIN_TOKEN" to ADMIN,
            )
        }.start()
        repeat(100) {
            if (runCatching { URL("$base/healthz").readText() }.isSuccess) return
            Thread.sleep(50)
        }
        error("server did not start: " + File(tmp.root, "server.log").readText())
    }

    @After
    fun stop() {
        process?.destroy()
        process?.waitFor()
    }

    private fun admin(path: String, form: String = ""): String {
        val c = URL("$base/admin/$path").openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.requestMethod = "POST"
        c.setRequestProperty("Authorization", "Basic " + Base64.getEncoder().encodeToString("x:$ADMIN".toByteArray()))
        c.doOutput = true
        c.outputStream.use { it.write(form.toByteArray()) }
        return if (c.responseCode == 200) c.inputStream.reader().readText() else ""
    }

    private fun code() = Regex("""class="code">(\d{4}) (\d{4})<""").find(admin("enroll-code"))!!.destructured.let { (a, b) -> a + b }

    private inner class Phone(val name: String) {
        val notified = mutableListOf<String>()
        val hub = HubCore(StateStore(File(tmp.root, "$name.json")), HubApi(), FakeCipher, { mapOf(APP to 1L) }, { notified += it })
        suspend fun enroll() = hub.enroll(base, code(), name)
        fun value(key: String) = hub.exchange(HubRequest(APP, 1)).values[key]
        fun set(key: String, v: Int) {
            val b = value(key)
            hub.exchange(HubRequest(APP, 1, listOf(if (b == null) HubChange(key, n(v)) else HubChange(key, n(v), true, b))))
        }
        suspend fun sync() = assertEquals(SyncOutcome.OK, hub.sync())
    }

    @Test
    fun changeOnOnePhoneReachesTheOther() = runBlocking {
        val a = Phone("a").apply { enroll() }
        val b = Phone("b").apply { enroll() }
        a.set("fontSize", 18)
        a.sync()
        b.sync()
        assertEquals(n(18), b.value("fontSize"))
        assertEquals(listOf(APP), b.notified)
        b.set("fontSize", 20)
        b.sync()
        a.sync()
        assertEquals(n(20), a.value("fontSize"))
    }

    @Test
    fun bothChangedTheFirstOneWinsEverywhere() = runBlocking {
        val a = Phone("a").apply { enroll() }
        val b = Phone("b").apply { enroll() }
        a.set("k", 1)
        a.sync()
        b.sync()
        a.set("k", 2)
        b.set("k", 3)
        b.sync()
        a.sync()
        b.sync()
        assertEquals(n(3), a.value("k"))
        assertEquals(n(3), b.value("k"))
        assertEquals(0, a.hub.state.value.pendingCount + b.hub.state.value.pendingCount)
    }

    @Test
    fun revokedPhoneCannotSync() = runBlocking {
        val a = Phone("a").apply { enroll() }
        a.sync()
        admin("revoke", "id=" + a.hub.state.value.account!!.deviceId)
        assertEquals(SyncOutcome.REVOKED, a.hub.sync())
        a.set("k", 5)
        a.enroll()
        a.sync()
        val b = Phone("b").apply { enroll(); sync() }
        assertEquals("登録し直したら、その間の変更も届く", n(5), b.value("k"))
    }

    @Test
    fun wrongCodeIsRefused() {
        code()
        val e = assertThrows(HttpStatusException::class.java) { runBlocking { Phone("a").hub.enroll(base, "x", "a") } }
        assertEquals(403, e.status)
    }

    @Test
    fun serverRestoredFromOldBackup() = runBlocking {
        val a = Phone("a").apply { enroll() }
        val b = Phone("b").apply { enroll() }
        a.set("k", 1)
        a.sync()
        b.sync()
        val file = File(data, "sync.json")
        val backup = file.readText()
        a.set("k", 2)
        a.set("new", 7)
        a.sync()
        stop()
        file.writeText(backup)
        launch()
        a.sync()
        b.sync()
        assertEquals("戻した後もサーバーにあった値は、サーバーが優先", n(1), a.value("k"))
        assertEquals("サーバーから失われた値は、端末から戻る", n(7), b.value("new"))
        assertEquals(0, a.hub.state.value.pendingCount)
    }

    @Test
    fun jsonValuesSurviveTheRoundTrip() = runBlocking {
        val a = Phone("a").apply { enroll() }
        val b = Phone("b").apply { enroll() }
        val v = StateStore.json.parseToJsonElement("""{"f":1.5,"big":12345678901234567890,"s":"<日本語&\u2028>","l":[null,true]}""")
        a.hub.exchange(HubRequest(APP, 1, listOf(HubChange("v", v), HubChange("nul", kotlinx.serialization.json.JsonNull))))
        a.sync()
        b.sync()
        assertEquals(v, b.value("v"))
        assertNotNull(b.value("nul"))
        a.sync()
        assertEquals("往復しても値が変わらないので、知らせが来ない", emptyList<String>(), a.notified)
    }

    private companion object {
        const val ADMIN = "admin-0123456789abcdefghijk"
    }
}
