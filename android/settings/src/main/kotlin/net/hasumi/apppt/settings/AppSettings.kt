package net.hasumi.apppt.settings

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * アプリの設定。端末内に保存し、設定ファイルへ書き出し・取り込みができる。
 *
 * アプリで1回だけ [create] し、シングルトンとして持つこと（同じファイルに DataStore を2つ作れない）。
 */
public class AppSettings<T> internal constructor(
    private val codec: SettingsCodec<T>,
    private val store: DataStore<StoredSettings>,
    private val default: T,
    private val contentResolver: ContentResolver?,
    private val deviceName: () -> String?,
    private val clock: () -> Instant,
    private val log: (String) -> Unit,
) {
    /** 現在の設定。変更のたびに流れる。 */
    public val flow: Flow<T> = store.data
        .map { codec.decodeStored(it.values, default, log) }
        .distinctUntilChanged()

    /** 設定ファイルの `app`。 */
    public val appId: String get() = codec.appId

    /** 現在の設定を1回だけ読む。 */
    public suspend fun get(): T = flow.first()

    /** 設定を変える。[transform] の戻り値を保存し、それを返す。 */
    public suspend fun update(transform: (T) -> T): T {
        var result: T? = null
        store.updateData { stored ->
            val next = transform(codec.decodeStored(stored.values, default, log))
            result = next
            stored(next)
        }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    /** 設定ファイルの中身を作る（secret は含めない）。 */
    public suspend fun exportJson(): String = codec.export(get(), clock(), deviceName())

    /**
     * 設定ファイルの中身 [text] を取り込む。拒否したときは設定を変えない。
     * [includeDevice] が true なら端末ごとの設定も取り込む（同じ端末へ戻すときなど）。
     */
    public suspend fun importJson(text: String, includeDevice: Boolean = false): ImportResult {
        var result: ImportResult? = null
        store.updateData { stored ->
            val current = codec.decodeStored(stored.values, default, log)
            val outcome = codec.import(text, current, includeDevice)
            result = outcome.result
            if (outcome.value == null) stored else stored(outcome.value)
        }
        return result!!
    }

    /** SAF の [uri]（`ACTION_CREATE_DOCUMENT` で得たもの）へ書き出す。 */
    public suspend fun exportTo(uri: Uri) {
        val text = exportJson()
        withContext(Dispatchers.IO) {
            // "wt"：既存のファイルへの上書きで、古い内容の末尾が残らないように切り詰める
            val out = requireResolver().openOutputStream(uri, "wt")
                ?: throw IOException("cannot open $uri for writing")
            out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
        }
    }

    /** SAF の [uri]（`ACTION_OPEN_DOCUMENT` で得たもの）から取り込む。 */
    public suspend fun importFrom(uri: Uri, includeDevice: Boolean = false): ImportResult {
        val bytes = withContext(Dispatchers.IO) {
            val input = requireResolver().openInputStream(uri)
                ?: throw IOException("cannot open $uri for reading")
            input.use { readLimited(it, MAX_FILE_BYTES) }
        } ?: return ImportResult.Rejected(RejectReason.TOO_LARGE, "file is larger than $MAX_FILE_BYTES bytes")
        return importJson(bytes.toString(Charsets.UTF_8), includeDevice)
    }

    /** `ACTION_CREATE_DOCUMENT` に渡すファイル名の候補（例：`viewer-20261220-1430.apppt.json`）。 */
    public fun suggestedFileName(): String {
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm").withZone(ZoneId.systemDefault()).format(clock())
        return "${appId.substringAfterLast('.')}-$stamp$FILE_EXTENSION"
    }

    private fun stored(value: T) = StoredSettings(codec.schemaVersion, codec.encode(value))

    private fun requireResolver() =
        contentResolver ?: throw IllegalStateException("created without a Context; use exportJson / importJson instead")

    public companion object {
        /** 設定ファイルの MIME。`ACTION_CREATE_DOCUMENT` / `ACTION_OPEN_DOCUMENT` に渡す。 */
        public const val MIME_TYPE: String = "application/json"

        /** 設定ファイルの拡張子。 */
        public const val FILE_EXTENSION: String = ".apppt.json"

        /** 取り込める設定ファイルの大きさの上限。 */
        public const val MAX_FILE_BYTES: Int = 1 shl 20

        /** 端末内の保存ファイル名（`files/datastore/` の下）。 */
        public const val STORE_FILE_NAME: String = "apppt-settings.json"

        /**
         * 設定を作る。[T] はプロパティごとに [Synced] / [DeviceLocal] / [Secret] のどれか1つを付けた
         * `@Serializable` のデータクラス。
         *
         * @param schemaVersion 設定スキーマの版。キー名・型・スコープを変えたら上げ、[migrations] を足す。
         * @param appId 設定ファイルの `app`。`applicationIdSuffix` を使うアプリは元のパッケージ名を渡す。
         */
        public inline fun <reified T> create(
            context: Context,
            schemaVersion: Int,
            default: T,
            migrations: List<Migration> = emptyList(),
            appId: String = context.packageName,
        ): AppSettings<T> = create(context, serializer<T>(), schemaVersion, default, migrations, appId)

        /** [create] のシリアライザを明示する版。 */
        public fun <T> create(
            context: Context,
            serializer: KSerializer<T>,
            schemaVersion: Int,
            default: T,
            migrations: List<Migration> = emptyList(),
            appId: String = context.packageName,
        ): AppSettings<T> {
            val app = context.applicationContext
            val resolver = app.contentResolver
            return createInternal(
                file = File(app.filesDir, "datastore/$STORE_FILE_NAME"),
                serializer = serializer,
                schemaVersion = schemaVersion,
                default = default,
                migrations = migrations,
                appId = appId,
                scope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
                contentResolver = resolver,
                deviceName = {
                    Settings.Global.getString(resolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() }
                        ?: Build.MODEL
                },
                clock = Instant::now,
                log = { Log.w(TAG, it) },
            )
        }

        private const val TAG = "AppptSettings"

        /**
         * Context を使わずに、保存ファイル [file] を指定して作る（アプリのユニットテストや、Android 以外の JVM 用）。
         * この版では [exportTo] / [importFrom] は使えないので、[exportJson] / [importJson] を使う。
         * [scope] は DataStore が使う。同じファイルを開き直す前に、[scope] を終わらせること。
         */
        public fun <T> create(
            file: File,
            serializer: KSerializer<T>,
            schemaVersion: Int,
            default: T,
            appId: String,
            scope: CoroutineScope,
            migrations: List<Migration> = emptyList(),
            deviceName: () -> String? = { null },
        ): AppSettings<T> = createInternal(
            file, serializer, schemaVersion, default, migrations, appId, scope, deviceName = deviceName,
        )

        /** [create] の共通部分。Android の API に触れない。 */
        internal fun <T> createInternal(
            file: File,
            serializer: KSerializer<T>,
            schemaVersion: Int,
            default: T,
            migrations: List<Migration>,
            appId: String,
            scope: CoroutineScope,
            contentResolver: ContentResolver? = null,
            deviceName: () -> String? = { null },
            clock: () -> Instant = Instant::now,
            log: (String) -> Unit = {},
        ): AppSettings<T> {
            val codec = SettingsCodec(serializer, schemaVersion, migrations, appId)
            val store = DataStoreFactory.create(
                serializer = StoredSettingsSerializer(schemaVersion),
                corruptionHandler = ReplaceFileCorruptionHandler { e ->
                    log("stored settings are corrupt; starting from defaults: ${e.message}")
                    StoredSettings(schemaVersion, JsonObject(emptyMap()))
                },
                migrations = listOf(StoredSchemaMigration(codec, log)),
                scope = scope,
                produceFile = { file },
            )
            return AppSettings(codec, store, default, contentResolver, deviceName, clock, log)
        }

        /** [limit] バイトを超えたら null。 */
        internal fun readLimited(input: InputStream, limit: Int): ByteArray? {
            // InputStream.readNBytes は API 33 からなので使わない（minSdk 26）
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) return out.toByteArray()
                if (out.size() + n > limit) return null
                out.write(buf, 0, n)
            }
        }
    }
}

/** 端末内の保存形式。`values` は全スコープの「キー → 値」（スコープはデータクラスの宣言で決まる）。 */
@Serializable
internal data class StoredSettings(
    val schemaVersion: Int,
    val values: JsonObject = JsonObject(emptyMap()),
)

internal class StoredSettingsSerializer(schemaVersion: Int) : Serializer<StoredSettings> {
    override val defaultValue: StoredSettings = StoredSettings(schemaVersion)

    override suspend fun readFrom(input: InputStream): StoredSettings = try {
        SettingsCodec.json.decodeFromString(StoredSettings.serializer(), input.readBytes().toString(Charsets.UTF_8))
    } catch (e: SerializationException) {
        throw CorruptionException("cannot read stored settings", e)
    } catch (e: IllegalArgumentException) {
        throw CorruptionException("cannot read stored settings", e)
    }

    override suspend fun writeTo(t: StoredSettings, output: OutputStream) {
        output.write(SettingsCodec.json.encodeToString(StoredSettings.serializer(), t).toByteArray(Charsets.UTF_8))
    }
}

/**
 * アプリの更新で schemaVersion が上がったとき、保存済みの値を移す。
 * 移せなくてもアプリは落とさない：移行処理の欠落や失敗はログに残し、名前の合うキーだけ引き継ぐ。
 */
internal class StoredSchemaMigration<T>(
    private val codec: SettingsCodec<T>,
    private val log: (String) -> Unit,
) : DataMigration<StoredSettings> {
    override suspend fun shouldMigrate(currentData: StoredSettings): Boolean =
        currentData.schemaVersion < codec.schemaVersion

    override suspend fun migrate(currentData: StoredSettings): StoredSettings {
        val values = try {
            codec.migrate(currentData.values, currentData.schemaVersion)
        } catch (e: MigrationException) {
            log("stored settings: ${e.message}; keeping keys that still match")
            currentData.values
        }
        return StoredSettings(codec.schemaVersion, values)
    }

    override suspend fun cleanUp() {}
}
