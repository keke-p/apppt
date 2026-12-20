package net.hasumi.apppt.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.time.Instant

/** DataStore を一時ファイルで動かし、保存・書き出し・取り込みを通しで確かめる。 */
class AppSettingsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scopes = mutableListOf<CoroutineScope>()
    private val logs = mutableListOf<String>()

    @After
    fun closeStores() = runBlocking {
        scopes.forEach { it.coroutineContext.job.cancelAndJoin() }
    }

    private fun open(
        file: File,
        schemaVersion: Int = 3,
        migrations: List<Migration> = viewerMigrations,
        deviceName: String? = "Pixel 7",
    ): AppSettings<ViewerSettings> {
        val scope = CoroutineScope(Dispatchers.IO + Job())
        scopes += scope
        return AppSettings.createInternal(
            file = file,
            serializer = ViewerSettings.serializer(),
            schemaVersion = schemaVersion,
            default = ViewerSettings(),
            migrations = migrations,
            appId = TEST_APP,
            scope = scope,
            deviceName = { deviceName },
            clock = { Instant.parse("2026-12-20T05:30:00Z") },
            log = { synchronized(logs) { logs += it } },
        )
    }

    /** 開いていた DataStore を閉じる（同じファイルを開き直す前に必要）。 */
    private suspend fun closeAll() {
        scopes.forEach { it.coroutineContext.job.cancelAndJoin() }
        scopes.clear()
    }

    private fun storeFile(name: String = "a") = File(tmp.root, "$name/datastore/apppt-settings.json")

    @Test
    fun defaultsWhenNothingStored() = runBlocking {
        val s = open(storeFile())
        assertEquals(ViewerSettings(), s.get())
        assertFalse("nothing is written until update", storeFile().exists())
    }

    @Test
    fun updatePersistsAcrossReopen() = runBlocking {
        val f = storeFile()
        val s = open(f)
        val saved = s.update { it.copy(fontSizeSp = 20, apiToken = "tk") }
        assertEquals(20, saved.fontSizeSp)
        assertEquals(saved, s.get())
        closeAll()

        assertEquals(saved, open(f).get())
        val stored = Json.parseToJsonElement(f.readText()).jsonObject
        assertEquals(3, stored["schemaVersion"]!!.jsonPrimitive.int)
        assertEquals("tk", stored["values"]!!.jsonObject["apiToken"]!!.jsonPrimitive.content)
    }

    @Test
    fun flowEmitsChanges() = runBlocking {
        val s = open(storeFile())
        val seen = async(Dispatchers.IO) { s.flow.transformWhile { emit(it.fontSizeSp); it.fontSizeSp != 18 }.toList() }
        s.update { it.copy(fontSizeSp = 17) }
        s.update { it } // 同じ値は流さない
        s.update { it.copy(fontSizeSp = 18) }
        val values = withTimeout(5000) { seen.await() }
        // 購読を始めた時点によって先頭は 16 か 17 になりうるが、同じ値が続けて流れることはない
        assertEquals(18, values.last())
        assertTrue(values.toString(), listOf(16, 17, 18).containsAll(values))
        assertEquals(values.toString(), values.distinct(), values)
    }

    @Test
    fun concurrentUpdatesAreSerialized() = runBlocking {
        val s = open(storeFile())
        (1..50).map { async(Dispatchers.IO) { s.update { it.copy(fontSizeSp = it.fontSizeSp + 1) } } }.awaitAll()
        assertEquals(66, s.get().fontSizeSp)
    }

    // §6.5 の完了条件：別の端末へ設定を移す（エクスポート → インポート）
    @Test
    fun transferToAnotherDevice() = runBlocking {
        val phone = open(storeFile("phone"), deviceName = "Pixel 7")
        phone.update {
            it.copy(fontSizeSp = 22, vertical = false, theme = "sepia", lastOpenedDir = "phone-dir", apiToken = "phone-token")
        }
        val text = phone.exportJson()
        assertFalse(text.contains("phone-token"))
        assertTrue(text.contains("\"exportedFrom\": \"Pixel 7\""))
        assertTrue(text.contains("\"exportedAt\": \"2026-12-20T05:30:00Z\""))

        val tablet = open(storeFile("tablet"), deviceName = "Tab")
        tablet.update { it.copy(lastOpenedDir = "tablet-dir", apiToken = "tablet-token") }
        val r = tablet.importJson(text)
        assertTrue(r is ImportResult.Success)
        assertEquals(
            ViewerSettings(fontSizeSp = 22, vertical = false, theme = "sepia", lastOpenedDir = "tablet-dir", apiToken = "tablet-token"),
            tablet.get(),
        )

        // 同じ端末へ戻すときは端末ごとの設定も取り込める
        tablet.importJson(text, includeDevice = true)
        assertEquals("phone-dir", tablet.get().lastOpenedDir)
    }

    @Test
    fun rejectedImportChangesNothing() = runBlocking {
        val f = storeFile()
        val s = open(f)
        s.update { it.copy(fontSizeSp = 19) }
        val before = f.readText()
        val r = s.importJson(settingsFile(app = "net.example.other"))
        assertEquals(RejectReason.APP_MISMATCH, (r as ImportResult.Rejected).reason)
        assertEquals(19, s.get().fontSizeSp)
        assertEquals(before, f.readText())
    }

    @Test
    fun storedSettingsAreMigratedOnUpgrade() = runBlocking {
        val f = storeFile()
        f.parentFile!!.mkdirs()
        // 版 1 のアプリが保存した値
        f.writeText("""{"schemaVersion":1,"values":{"fontSize":25,"vertical":"no","lastOpenedDir":"d","apiToken":"t"}}""")
        val s = open(f)
        assertEquals(
            ViewerSettings(fontSizeSp = 25, vertical = false, lastOpenedDir = "d", apiToken = "t"),
            s.get(),
        )
        val stored = Json.parseToJsonElement(f.readText()).jsonObject
        assertEquals(3, stored["schemaVersion"]!!.jsonPrimitive.int)
        assertTrue("fontSizeSp" in stored["values"]!!.jsonObject)
    }

    @Test
    fun missingStoredMigrationKeepsMatchingKeys() = runBlocking {
        val f = storeFile()
        f.parentFile!!.mkdirs()
        f.writeText("""{"schemaVersion":1,"values":{"fontSize":25,"theme_name":"dark"}}""")
        val s = open(f, migrations = viewerMigrations.drop(1))
        assertEquals(ViewerSettings(theme = "dark"), s.get())
        assertTrue(logs.any { it.contains("no migration") })
    }

    @Test
    fun corruptStoreFallsBackToDefaults() = runBlocking {
        val f = storeFile()
        f.parentFile!!.mkdirs()
        f.writeText("{ this is not json")
        val s = open(f)
        assertEquals(ViewerSettings(), s.get())
        assertTrue(logs.any { it.contains("corrupt") })
        s.update { it.copy(fontSizeSp = 21) }
        assertEquals(21, s.get().fontSizeSp)
    }

    @Test
    fun invalidStoredValueResetsOnlyThatKey() = runBlocking {
        val f = storeFile()
        f.parentFile!!.mkdirs()
        f.writeText("""{"schemaVersion":3,"values":{"fontSizeSp":"oops","theme_name":"dark"}}""")
        assertEquals(ViewerSettings(theme = "dark"), open(f).get())
    }

    @Test
    fun newerStoredSchemaDoesNotCrash() = runBlocking {
        // アプリを adb で古い版に戻した場合など
        val f = storeFile()
        f.parentFile!!.mkdirs()
        f.writeText("""{"schemaVersion":9,"values":{"fontSizeSp":23,"newKey":1}}""")
        assertEquals(23, open(f).get().fontSizeSp)
    }

    @Test
    fun suggestedFileName() = runBlocking {
        val name = open(storeFile()).suggestedFileName()
        assertTrue(name, Regex("""viewer-\d{8}-\d{4}\.apppt\.json""").matches(name))
    }

    @Test
    fun readLimited() {
        val limit = 10
        assertEquals(10, AppSettings.readLimited(ByteArrayInputStream(ByteArray(10)), limit)!!.size)
        assertNull(AppSettings.readLimited(ByteArrayInputStream(ByteArray(11)), limit))
        assertEquals(0, AppSettings.readLimited(ByteArrayInputStream(ByteArray(0)), limit)!!.size)
        val big = 3 * 8192 + 5
        assertEquals(big, AppSettings.readLimited(ByteArrayInputStream(ByteArray(big)), big)!!.size)
        assertNull(AppSettings.readLimited(ByteArrayInputStream(ByteArray(big + 1)), big))
    }
}
