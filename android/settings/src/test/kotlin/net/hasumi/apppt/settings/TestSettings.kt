package net.hasumi.apppt.settings

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

const val TEST_APP = "net.example.viewer"

/** テスト用の設定（schemaVersion 3）。 */
@Serializable
data class ViewerSettings(
    @Synced val fontSizeSp: Int = 16,
    @Synced val vertical: Boolean = true,
    @Synced @SerialName("theme_name") val theme: String = "light",
    @Synced val bookmarks: List<String> = emptyList(),
    @DeviceLocal val lastOpenedDir: String? = null,
    @Secret val apiToken: String? = null,
)

/**
 * 版 1：`fontSize`（2 で `fontSizeSp` に改名）
 * 版 2：`vertical` が "yes" / "no" の文字列（3 で真偽値に変更）
 */
val viewerMigrations = listOf(
    Migration(1, 2) { it.renameKey("fontSize", "fontSizeSp") },
    Migration(2, 3) { values ->
        val v = values["vertical"]
        if (v is JsonPrimitive && v.isString) {
            JsonObject(values + ("vertical" to JsonPrimitive(v.content == "yes")))
        } else {
            values
        }
    },
)

internal fun viewerCodec(
    schemaVersion: Int = 3,
    migrations: List<Migration> = viewerMigrations,
    appId: String = TEST_APP,
) = SettingsCodec(ViewerSettings.serializer(), schemaVersion, migrations, appId)

/** 設定ファイルの中身を組み立てる。 */
fun settingsFile(
    synced: String = """{"fontSizeSp": 20}""",
    device: String? = null,
    schemaVersion: Int = 3,
    app: String = TEST_APP,
    formatVersion: Int = 1,
    extraValues: String = "",
): String {
    val sections = buildList {
        add(""""synced": $synced""")
        if (device != null) add(""""device": $device""")
        if (extraValues.isNotEmpty()) add(extraValues)
    }.joinToString(", ")
    return """
        {
          "format": "apppt-settings",
          "formatVersion": $formatVersion,
          "app": "$app",
          "schemaVersion": $schemaVersion,
          "exportedAt": "2026-12-20T05:00:00Z",
          "exportedFrom": "Pixel 7",
          "values": { $sections }
        }
    """.trimIndent()
}
