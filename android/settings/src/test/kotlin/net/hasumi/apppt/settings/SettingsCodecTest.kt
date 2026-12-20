package net.hasumi.apppt.settings

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant

class SettingsCodecTest {
    private val codec = viewerCodec()
    private val custom = ViewerSettings(
        fontSizeSp = 18,
        vertical = false,
        theme = "dark",
        bookmarks = listOf("a.txt", "b.txt"),
        lastOpenedDir = "content://tree/primary%3ABooks",
        apiToken = "tk_secret_value_123",
    )

    private fun importOk(text: String, current: ViewerSettings = ViewerSettings(), includeDevice: Boolean = false):
        Pair<ImportResult.Success, ViewerSettings> {
        val out = codec.import(text, current, includeDevice)
        val r = out.result
        if (r !is ImportResult.Success) fail("expected Success, got $r")
        return (r as ImportResult.Success) to out.value!!
    }

    private fun importRejected(text: String, codec: SettingsCodec<ViewerSettings> = this.codec): ImportResult.Rejected {
        val out = codec.import(text, custom, includeDevice = true)
        assertNull("value must not change on reject", out.value)
        return out.result as? ImportResult.Rejected ?: error("expected Rejected, got ${out.result}")
    }

    // ---- スキーマ ----

    @Test
    fun scopesFollowAnnotationsAndSerialName() {
        assertEquals(
            linkedMapOf(
                "fontSizeSp" to Scope.SYNCED,
                "vertical" to Scope.SYNCED,
                "theme_name" to Scope.SYNCED,
                "bookmarks" to Scope.SYNCED,
                "lastOpenedDir" to Scope.DEVICE,
                "apiToken" to Scope.SECRET,
            ),
            codec.scopes,
        )
    }

    @Serializable
    data class MissingScope(@Synced val a: Int = 0, val forgotten: String = "")

    @Serializable
    data class TwoScopes(@Synced @Secret val a: Int = 0)

    @Test
    fun everyPropertyNeedsExactlyOneScope() {
        assertThrowsWithMessage("forgotten") { SettingsCodec(MissingScope.serializer(), 1, emptyList(), TEST_APP) }
        assertThrowsWithMessage("found 2") { SettingsCodec(TwoScopes.serializer(), 1, emptyList(), TEST_APP) }
    }

    @Test
    fun settingsTypeMustBeAClass() {
        assertThrowsWithMessage("@Serializable class") {
            SettingsCodec(kotlinx.serialization.builtins.ListSerializer(ViewerSettings.serializer()), 1, emptyList(), TEST_APP)
        }
    }

    @Test
    fun migrationListIsValidated() {
        assertThrowsWithMessage("one version at a time") { Migration(1, 3) { it } }
        assertThrowsWithMessage(">= 1") { Migration(0, 1) { it } }
        assertThrowsWithMessage("duplicate") {
            viewerCodec(migrations = listOf(Migration(1, 2) { it }, Migration(1, 2) { it }))
        }
        assertThrowsWithMessage("beyond schemaVersion") { viewerCodec(schemaVersion = 2) }
        assertThrowsWithMessage("schemaVersion") { viewerCodec(schemaVersion = 0, migrations = emptyList()) }
    }

    // ---- 書き出し ----

    @Test
    fun exportFollowsFormat() {
        val text = codec.export(custom, Instant.parse("2026-12-20T05:00:00.123Z"), "Pixel 7")
        val doc = Json.parseToJsonElement(text).jsonObject
        assertEquals("apppt-settings", doc["format"]!!.jsonPrimitive.content)
        assertEquals(1, doc["formatVersion"]!!.jsonPrimitive.int)
        assertEquals(TEST_APP, doc["app"]!!.jsonPrimitive.content)
        assertEquals(3, doc["schemaVersion"]!!.jsonPrimitive.int)
        assertEquals("2026-12-20T05:00:00Z", doc["exportedAt"]!!.jsonPrimitive.content)
        assertEquals("Pixel 7", doc["exportedFrom"]!!.jsonPrimitive.content)
        val values = doc["values"]!!.jsonObject
        assertEquals(setOf("synced", "device"), values.keys)
        assertEquals(setOf("fontSizeSp", "vertical", "theme_name", "bookmarks"), values["synced"]!!.jsonObject.keys)
        assertEquals(setOf("lastOpenedDir"), values["device"]!!.jsonObject.keys)
        assertTrue(text.endsWith("\n"))
    }

    // §6.5：secret が除外されること
    @Test
    fun exportExcludesSecrets() {
        val text = codec.export(custom, Instant.now(), null)
        assertFalse(text.contains("tk_secret_value_123"))
        assertFalse(text.contains("apiToken"))
        assertFalse(text.contains("\"secret\""))
        assertFalse("blank device name is omitted", text.contains("exportedFrom"))
    }

    @Test
    fun exportWritesDefaultsAndNulls() {
        val doc = Json.parseToJsonElement(codec.export(ViewerSettings(), Instant.now(), "x")).jsonObject
        val synced = doc["values"]!!.jsonObject["synced"]!!.jsonObject
        assertEquals(16, synced["fontSizeSp"]!!.jsonPrimitive.int)
        assertTrue("null device values are written", "lastOpenedDir" in doc["values"]!!.jsonObject["device"]!!.jsonObject)
    }

    // ---- 取り込み：往復 ----

    // §6.5：書き出しと読み込みの往復
    @Test
    fun roundTrip() {
        val text = codec.export(custom, Instant.now(), "Pixel 7")
        val (r, value) = importOk(text, includeDevice = true)
        assertEquals(custom.copy(apiToken = null), value)
        assertEquals(listOf("fontSizeSp", "vertical", "theme_name", "bookmarks", "lastOpenedDir"), r.applied)
        assertEquals(emptyList<ImportWarning>(), r.warnings)
    }

    @Test
    fun roundTripKeepsLocalSecret() {
        val text = codec.export(custom.copy(apiToken = null), Instant.now(), null)
        val (_, value) = importOk(text, current = ViewerSettings(apiToken = "keep-me"))
        assertEquals("keep-me", value.apiToken)
    }

    @Test
    fun deviceValuesAreSkippedByDefault() {
        val text = codec.export(custom, Instant.now(), null)
        val (r, value) = importOk(text, current = ViewerSettings(lastOpenedDir = "mine"))
        assertEquals("mine", value.lastOpenedDir)
        assertEquals(18, value.fontSizeSp)
        assertEquals(listOf(ImportWarning.DeviceValuesSkipped(1)), r.warnings)
    }

    @Test
    fun missingKeysKeepCurrentValues() {
        val (r, value) = importOk(settingsFile(synced = """{"vertical": false}"""), current = custom)
        assertEquals(custom.copy(vertical = false), value)
        assertEquals(listOf("vertical"), r.applied)
    }

    @Test
    fun emptyOrMissingSectionsAreFine() {
        importOk(settingsFile(synced = "{}"))
        val noSections = """{"format":"apppt-settings","formatVersion":1,"app":"$TEST_APP","schemaVersion":3,"values":{}}"""
        val (r, value) = importOk(noSections, current = custom)
        assertEquals(custom, value)
        assertEquals(emptyList<String>(), r.applied)
    }

    @Test
    fun byteOrderMarkIsSkipped() {
        val (_, value) = importOk("\uFEFF" + settingsFile())
        assertEquals(20, value.fontSizeSp)
    }

    // ---- 取り込み：警告（そのキーだけ無視） ----

    // §6.5：未知のキー
    @Test
    fun unknownKeysAreIgnoredWithWarning() {
        val (r, value) = importOk(settingsFile(synced = """{"fontSizeSp": 22, "removedFeature": true}"""))
        assertEquals(22, value.fontSizeSp)
        assertEquals(listOf(ImportWarning.UnknownKey("synced", "removedFeature")), r.warnings)
    }

    @Test
    fun invalidValuesAreIgnoredPerKey() {
        val (r, value) = importOk(
            settingsFile(synced = """{"fontSizeSp": "big", "vertical": false, "bookmarks": [1, {"x": 2}], "theme_name": null}"""),
            current = custom,
        )
        assertEquals(custom.copy(vertical = false), value)
        assertEquals(listOf("vertical"), r.applied)
        assertEquals(listOf("fontSizeSp", "bookmarks", "theme_name"), r.warnings.map { (it as ImportWarning.InvalidValue).key })
    }

    @Test
    fun outOfRangeNumberIsInvalid() {
        val (r, _) = importOk(settingsFile(synced = """{"fontSizeSp": 3000000000}"""))
        assertTrue(r.warnings.single() is ImportWarning.InvalidValue)
        val (r2, _) = importOk(settingsFile(synced = """{"fontSizeSp": 18.5}"""))
        assertTrue(r2.warnings.single() is ImportWarning.InvalidValue)
    }

    @Test
    fun secretSectionIsNeverImported() {
        val (r, value) = importOk(
            settingsFile(extraValues = """"secret": {"apiToken": "stolen"}, "future": {"x": 1}"""),
            current = ViewerSettings(apiToken = "mine"),
        )
        assertEquals("mine", value.apiToken)
        assertEquals(
            listOf(ImportWarning.UnknownScope("secret"), ImportWarning.UnknownScope("future")),
            r.warnings,
        )
    }

    @Test
    fun keyInWrongScopeIsIgnored() {
        val (r, value) = importOk(
            settingsFile(synced = """{"lastOpenedDir": "x", "apiToken": "y"}""", device = """{"fontSizeSp": 30}"""),
            includeDevice = true,
        )
        assertEquals(ViewerSettings(), value)
        assertEquals(
            listOf(
                ImportWarning.ScopeMismatch("synced", "lastOpenedDir", Scope.DEVICE),
                ImportWarning.ScopeMismatch("synced", "apiToken", Scope.SECRET),
                ImportWarning.ScopeMismatch("device", "fontSizeSp", Scope.SYNCED),
            ),
            r.warnings,
        )
    }

    // ---- 取り込み：移行 ----

    // §6.5：移行
    @Test
    fun oldSchemaIsMigrated() {
        val (r, value) = importOk(settingsFile(synced = """{"fontSize": 24, "vertical": "no"}""", schemaVersion = 1))
        assertEquals(ViewerSettings(fontSizeSp = 24, vertical = false), value)
        assertEquals(listOf("fontSizeSp", "vertical"), r.applied)
        assertEquals(emptyList<ImportWarning>(), r.warnings)

        val (_, v2) = importOk(settingsFile(synced = """{"fontSizeSp": 24, "vertical": "yes"}""", schemaVersion = 2))
        assertEquals(ViewerSettings(fontSizeSp = 24, vertical = true), v2)
    }

    @Test
    fun migrationAppliesToDeviceSectionToo() {
        val c = viewerCodec(
            schemaVersion = 4,
            migrations = viewerMigrations + Migration(3, 4) { it.renameKey("lastDir", "lastOpenedDir") },
        )
        val out = c.import(settingsFile(device = """{"lastDir": "d"}""", schemaVersion = 3), ViewerSettings(), true)
        assertEquals("d", out.value!!.lastOpenedDir)
    }

    @Test
    fun missingMigrationIsRejected() {
        val c = viewerCodec(migrations = viewerMigrations.drop(1))
        val r = importRejected(settingsFile(schemaVersion = 1), c)
        assertEquals(RejectReason.MIGRATION_MISSING, r.reason)
    }

    @Test
    fun failingMigrationIsRejected() {
        val c = viewerCodec(migrations = listOf(Migration(1, 2) { error("boom") }, viewerMigrations[1]))
        val r = importRejected(settingsFile(schemaVersion = 1), c)
        assertEquals(RejectReason.MIGRATION_FAILED, r.reason)
        assertTrue(r.message.contains("boom"))
    }

    // ---- 取り込み：拒否 ----

    // §6.5：app の不一致
    @Test
    fun otherAppIsRejected() {
        assertEquals(RejectReason.APP_MISMATCH, importRejected(settingsFile(app = "net.example.other")).reason)
    }

    // §6.5：新しすぎるスキーマ
    @Test
    fun newerSchemaIsRejected() {
        val r = importRejected(settingsFile(schemaVersion = 4))
        assertEquals(RejectReason.SCHEMA_TOO_NEW, r.reason)
    }

    @Test
    fun newerFormatVersionIsRejected() {
        assertEquals(RejectReason.UNSUPPORTED_FORMAT_VERSION, importRejected(settingsFile(formatVersion = 2)).reason)
    }

    @Test
    fun notASettingsFileIsRejected() {
        for (text in listOf(
            """{"name": "something else"}""",
            """{"format": "other", "formatVersion": 1}""",
            """{"format": 1}""",
        )) {
            assertEquals(text, RejectReason.NOT_SETTINGS_FILE, importRejected(text).reason)
        }
    }

    @Test
    fun malformedFilesAreRejected() {
        val ok = settingsFile()
        val cases = listOf(
            "",
            "not json",
            "[1, 2]",
            ok.dropLast(3),
            ok.replace(""""formatVersion": 1""", """"formatVersion": "1""""),
            ok.replace(""""formatVersion": 1""", """"formatVersion": 0"""),
            ok.replace(""""schemaVersion": 3""", """"schemaVersion": 0"""),
            ok.replace(""""schemaVersion": 3""", """"schemaVersion": "3""""),
            ok.replace(""""app": "$TEST_APP"""", """"app": 5"""),
            """{"format":"apppt-settings","formatVersion":1,"app":"$TEST_APP","schemaVersion":3}""",
            """{"format":"apppt-settings","formatVersion":1,"app":"$TEST_APP","schemaVersion":3,"values":[]}""",
            settingsFile(synced = "[1]"),
            settingsFile(device = "\"x\""),
        )
        for (text in cases) {
            assertEquals(text, RejectReason.MALFORMED, importRejected(text).reason)
        }
    }

    @Test
    fun tooLargeIsRejected() {
        val big = settingsFile(synced = """{"theme_name": "${"x".repeat(AppSettings.MAX_FILE_BYTES)}"}""")
        assertEquals(RejectReason.TOO_LARGE, importRejected(big).reason)
    }

    // ---- 端末内の保存値 ----

    @Test
    fun decodeStoredDropsUnknownAndInvalidKeys() {
        val problems = mutableListOf<String>()
        val stored = buildJsonObject {
            put("fontSizeSp", 30)
            put("vertical", "not a boolean")
            put("gone", 1)
            put("apiToken", "t")
        }
        val value = codec.decodeStored(stored, ViewerSettings(), problems::add)
        assertEquals(ViewerSettings(fontSizeSp = 30, apiToken = "t"), value)
        assertEquals(2, problems.size)
    }

    // ---- 補助関数 ----

    @Test
    fun renameAndRemoveKey() {
        val o = JsonObject(mapOf("a" to JsonPrimitive(1), "b" to JsonPrimitive(2)))
        assertEquals(JsonObject(mapOf("b" to JsonPrimitive(2), "c" to JsonPrimitive(1))), o.renameKey("a", "c"))
        assertEquals(listOf("c", "b"), o.renameKey("a", "c").keys.toList()) // 位置を保つ
        assertEquals(JsonObject(mapOf("b" to JsonPrimitive(1))), o.renameKey("a", "b"))
        assertEquals(o, o.renameKey("x", "y"))
        assertEquals(JsonObject(mapOf("b" to JsonPrimitive(2))), o.removeKey("a"))
        assertEquals(o, o.removeKey("x"))
    }
}

fun assertThrowsWithMessage(part: String, block: () -> Unit) {
    try {
        block()
    } catch (e: IllegalArgumentException) {
        assertTrue("message '${e.message}' should contain '$part'", e.message.orEmpty().contains(part))
        return
    }
    fail("expected IllegalArgumentException containing '$part'")
}
