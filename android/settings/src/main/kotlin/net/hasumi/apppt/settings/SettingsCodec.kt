package net.hasumi.apppt.settings

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.temporal.ChronoUnit

internal const val FORMAT_NAME = "apppt-settings"
internal const val FORMAT_VERSION = 1

/**
 * 設定データクラスのスキーマ（キー → スコープ）と、設定ファイルの読み書き。
 * Android に依存しない部分で、docs/settings-format.md の規則をここで実装する。
 */
internal class SettingsCodec<T>(
    private val serializer: KSerializer<T>,
    val schemaVersion: Int,
    migrations: List<Migration>,
    val appId: String,
) {
    /** キー名（`@SerialName` を反映）→ スコープ。宣言順。 */
    val scopes: Map<String, Scope>

    private val migrations: Map<Int, Migration>

    init {
        require(schemaVersion >= 1) { "schemaVersion must be >= 1: $schemaVersion" }
        require(appId.isNotBlank()) { "appId must not be blank" }
        scopes = scopesOf(serializer)
        val byFrom = mutableMapOf<Int, Migration>()
        for (m in migrations) {
            require(m.to <= schemaVersion) { "$m goes beyond schemaVersion $schemaVersion" }
            require(byFrom.put(m.from, m) == null) { "duplicate migration from version ${m.from}" }
        }
        this.migrations = byFrom
    }

    // ---- データクラス ⇔ JSON ----

    fun encode(value: T): JsonObject = json.encodeToJsonElement(serializer, value).jsonObject

    fun decode(values: JsonObject): T = json.decodeFromJsonElement(serializer, values)

    /**
     * [base] に [entries] をキーごとに重ねる。型が合わないキーはそのキーだけ捨てる。
     * 戻り値は (結果, 反映したキー, 捨てたキーと理由)。
     */
    fun merge(base: T, entries: List<Pair<String, JsonElement>>): MergeResult<T> {
        var current = encode(base)
        // まとめて重ねて通るなら、それで済ませる（通常の経路）
        val all = JsonObject(current + entries)
        runCatching { decode(all) }.onSuccess { value ->
            return MergeResult(value, entries.map { it.first }, emptyList())
        }
        val applied = mutableListOf<String>()
        val rejected = mutableListOf<Pair<String, String>>()
        var value = base
        for ((key, element) in entries) {
            val candidate = JsonObject(current + (key to element))
            try {
                value = decode(candidate)
                current = candidate
                applied += key
            } catch (e: SerializationException) {
                rejected += key to (e.message ?: "invalid value")
            } catch (e: IllegalArgumentException) {
                rejected += key to (e.message ?: "invalid value")
            }
        }
        return MergeResult(value, applied, rejected)
    }

    // ---- 移行処理 ----

    /** [values] を版 [from] から現在の版まで移す。移行処理が足りなければ [MigrationException]。 */
    fun migrate(values: JsonObject, from: Int): JsonObject {
        var out = values
        for (v in from until schemaVersion) {
            val m = migrations[v] ?: throw MigrationException(
                RejectReason.MIGRATION_MISSING, "no migration from schemaVersion $v to ${v + 1}",
            )
            out = try {
                m.migrate(out)
            } catch (e: Exception) {
                throw MigrationException(RejectReason.MIGRATION_FAILED, "$m failed: ${e.message}", e)
            }
        }
        return out
    }

    // ---- 端末内の保存値 ----

    /**
     * 保存されていた値を読む。知らないキーは捨て、型が合わないキーは既定値に戻す。
     * [onProblem] には捨てたキーの説明が渡される（ログ用）。
     */
    fun decodeStored(values: JsonObject, default: T, onProblem: (String) -> Unit = {}): T {
        val known = values.filterKeys { it in scopes }
        values.keys.filterNot { it in scopes }.forEach { onProblem("unknown stored key '$it' dropped") }
        val r = merge(default, known.toList())
        r.rejected.forEach { (k, why) -> onProblem("stored key '$k' reset to default: $why") }
        return r.value
    }

    // ---- 書き出し ----

    /** docs/settings-format.md の形式で書き出す。secret のキーは含めない。 */
    fun export(value: T, exportedAt: Instant, exportedFrom: String?): String {
        val all = encode(value)
        fun section(scope: Scope) = JsonObject(all.filterKeys { scopes[it] == scope })
        val doc = buildJsonObject {
            put("format", FORMAT_NAME)
            put("formatVersion", FORMAT_VERSION)
            put("app", appId)
            put("schemaVersion", schemaVersion)
            put("exportedAt", exportedAt.truncatedTo(ChronoUnit.SECONDS).toString())
            if (!exportedFrom.isNullOrBlank()) put("exportedFrom", exportedFrom)
            put("values", buildJsonObject {
                put(Scope.SYNCED.key, section(Scope.SYNCED))
                put(Scope.DEVICE.key, section(Scope.DEVICE))
            })
        }
        return prettyJson.encodeToString(JsonObject.serializer(), doc) + "\n"
    }

    // ---- 取り込み ----

    /**
     * 設定ファイル [text] を [current] に取り込む。
     * 拒否したときは [ImportOutcome.value] が null（設定を変えない）。
     */
    fun import(text: String, current: T, includeDevice: Boolean): ImportOutcome<T> {
        fun reject(reason: RejectReason, message: String) =
            ImportOutcome<T>(ImportResult.Rejected(reason, message), null)

        if (text.length > AppSettings.MAX_FILE_BYTES) {
            return reject(RejectReason.TOO_LARGE, "file is larger than ${AppSettings.MAX_FILE_BYTES} bytes")
        }
        val root = try {
            Json.parseToJsonElement(text.removePrefix("\uFEFF"))
        } catch (e: SerializationException) {
            return reject(RejectReason.MALFORMED, "not a JSON document: ${e.message}")
        }
        if (root !is JsonObject) return reject(RejectReason.MALFORMED, "top level is not a JSON object")

        if ((root["format"] as? JsonPrimitive)?.takeIf { it.isString }?.content != FORMAT_NAME) {
            return reject(RejectReason.NOT_SETTINGS_FILE, "not an $FORMAT_NAME file")
        }
        val formatVersion = root.intField("formatVersion")
            ?: return reject(RejectReason.MALFORMED, "formatVersion is missing or not an integer")
        if (formatVersion > FORMAT_VERSION) {
            return reject(
                RejectReason.UNSUPPORTED_FORMAT_VERSION,
                "formatVersion $formatVersion is newer than supported $FORMAT_VERSION; update the app",
            )
        }
        if (formatVersion < 1) return reject(RejectReason.MALFORMED, "invalid formatVersion $formatVersion")

        val app = (root["app"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return reject(RejectReason.MALFORMED, "app is missing")
        if (app != appId) return reject(RejectReason.APP_MISMATCH, "settings for '$app', not '$appId'")

        val fileSchema = root.intField("schemaVersion")?.takeIf { it >= 1 }
            ?: return reject(RejectReason.MALFORMED, "schemaVersion is missing or invalid")
        if (fileSchema > schemaVersion) {
            return reject(
                RejectReason.SCHEMA_TOO_NEW,
                "schemaVersion $fileSchema is newer than this app's $schemaVersion; update the app",
            )
        }

        val values = root["values"] as? JsonObject
            ?: return reject(RejectReason.MALFORMED, "values is missing or not an object")

        val warnings = mutableListOf<ImportWarning>()
        val sections = mutableListOf<Pair<Scope, JsonObject>>()
        for ((name, element) in values) {
            val scope = Scope.entries.firstOrNull { it.key == name }?.takeIf { it != Scope.SECRET }
            if (scope == null) {
                warnings += ImportWarning.UnknownScope(name)
                continue
            }
            val obj = element as? JsonObject
                ?: return reject(RejectReason.MALFORMED, "values.$name is not an object")
            if (scope == Scope.DEVICE && !includeDevice) {
                if (obj.isNotEmpty()) warnings += ImportWarning.DeviceValuesSkipped(obj.size)
                continue
            }
            sections += scope to obj
        }

        val entries = mutableListOf<Pair<String, JsonElement>>()
        val entryScope = mutableMapOf<String, Scope>()
        for ((scope, obj) in sections) {
            val migrated = try {
                migrate(obj, fileSchema)
            } catch (e: MigrationException) {
                return reject(e.reason, e.message ?: e.reason.name)
            }
            for ((key, element) in migrated) {
                val expected = scopes[key]
                when {
                    expected == null -> warnings += ImportWarning.UnknownKey(scope.key, key)
                    expected != scope -> warnings += ImportWarning.ScopeMismatch(scope.key, key, expected)
                    else -> {
                        entries += key to element
                        entryScope[key] = scope
                    }
                }
            }
        }

        val merged = merge(current, entries)
        merged.rejected.forEach { (key, why) ->
            warnings += ImportWarning.InvalidValue(entryScope.getValue(key).key, key, why)
        }
        return ImportOutcome(ImportResult.Success(merged.applied, warnings), merged.value)
    }

    private fun JsonObject.intField(name: String): Int? =
        (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

    companion object {
        /** 既定値も書く・null も書く・知らないキーは無視する（知らないキーは呼び出し側で先に除く）。 */
        @OptIn(ExperimentalSerializationApi::class)
        val json: Json = Json {
            encodeDefaults = true
            explicitNulls = true
            ignoreUnknownKeys = true
        }

        @OptIn(ExperimentalSerializationApi::class)
        private val prettyJson: Json = Json {
            prettyPrint = true
            prettyPrintIndent = "  "
        }

        @OptIn(ExperimentalSerializationApi::class)
        fun scopesOf(serializer: KSerializer<*>): Map<String, Scope> {
            val d = serializer.descriptor
            require(d.kind == StructureKind.CLASS) {
                "settings type must be a @Serializable class: ${d.serialName} is ${d.kind}"
            }
            val out = LinkedHashMap<String, Scope>()
            for (i in 0 until d.elementsCount) {
                val name = d.getElementName(i)
                val found = d.getElementAnnotations(i).mapNotNull {
                    when (it) {
                        is Synced -> Scope.SYNCED
                        is DeviceLocal -> Scope.DEVICE
                        is Secret -> Scope.SECRET
                        else -> null
                    }
                }
                require(found.size == 1) {
                    "${d.serialName}.$name must have exactly one of @Synced, @DeviceLocal, @Secret (found ${found.size})"
                }
                out[name] = found.single()
            }
            return out
        }
    }
}

internal data class MergeResult<T>(
    val value: T,
    val applied: List<String>,
    val rejected: List<Pair<String, String>>,
)

internal data class ImportOutcome<T>(val result: ImportResult, val value: T?)

internal class MigrationException(
    val reason: RejectReason,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
