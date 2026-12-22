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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val hub: HubLink? = null,
    autoSyncScope: CoroutineScope? = null,
) {
    private val hubMutex = Mutex()
    private val encodedDefault: JsonObject = codec.encode(default)

    init {
        if (hub != null && autoSyncScope != null) startHubSync(hub, autoSyncScope)
    }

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
            stored.withValue(next)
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
            if (outcome.value == null) stored else stored.withValue(outcome.value)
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

    /**
     * ハブアプリと設定を揃える。ハブが使えなければ何もせず false を返す。
     *
     * 起動時、設定を変えたとき、ハブに新しい値が届いたときには自動で行われるので、普通は呼ばなくてよい。
     * 長く背面にいたアプリを前面に戻したときなど、すぐ揃えたいときに呼ぶ。
     */
    public suspend fun syncWithHub(): Boolean {
        val link = hub ?: return false
        return hubMutex.withLock {
            val before = store.data.first()
            val sent = codec.encode(codec.decodeStored(before.values, default, log))
            val response = withContext(Dispatchers.IO) {
                link.sync(HubRequest(codec.appId, codec.schemaVersion, pendingChanges(before)))
            } ?: return@withLock false
            store.updateData { stored -> applyHub(stored, sent, response.values) }
            true
        }
    }

    /** ハブと揃えた後に変わった synced のキー。まだハブの値を見ていないキーは、既定値のままなら送らない。 */
    private fun pendingChanges(stored: StoredSettings): List<HubChange> {
        val current = codec.encode(codec.decodeStored(stored.values, default))
        return codec.scopes.filterValues { it == Scope.SYNCED }.keys.mapNotNull { key ->
            val value = current.getValue(key)
            val base = stored.hubValues[key]
            when {
                base == null -> if (value == encodedDefault[key]) null else HubChange(key, value)
                base == value -> null
                else -> HubChange(key, value, hasBase = true, base = base)
            }
        }
    }

    /** ハブの値 [values] を反映する。[sent] を送った後にアプリが変えたキーは残し、次の同期で送る。 */
    private fun applyHub(stored: StoredSettings, sent: JsonObject, values: JsonObject): StoredSettings {
        val known = values.filterKeys { codec.scopes[it] == Scope.SYNCED }
        val now = codec.decodeStored(stored.values, default)
        val nowEncoded = codec.encode(now)
        val incoming = known.filter { (key, value) -> nowEncoded[key] == sent[key] && nowEncoded[key] != value }
        val hubValues = JsonObject(stored.hubValues + known)
        if (incoming.isEmpty()) return stored.copy(hubValues = hubValues)
        val merged = codec.merge(now, incoming.toList())
        merged.rejected.forEach { (key, why) -> log("value of '$key' from the hub ignored: $why") }
        return stored.withValue(merged.value).copy(hubValues = hubValues)
    }

    private fun startHubSync(link: HubLink, scope: CoroutineScope) {
        val requests = Channel<Unit>(Channel.CONFLATED)
        link.setListener { requests.trySend(Unit) }
        requests.trySend(Unit) // 起動時に1回
        scope.launch {
            store.data.map { pendingChanges(it) }.distinctUntilChanged().collect {
                if (it.isNotEmpty()) requests.trySend(Unit)
            }
        }
        scope.launch {
            for (request in requests) {
                try {
                    syncWithHub()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("hub sync failed: $e")
                }
                delay(HUB_SYNC_INTERVAL_MS) // スライダーのような連続した変更をまとめる
            }
        }
    }

    private fun StoredSettings.withValue(value: T) = copy(schemaVersion = codec.schemaVersion, values = codec.encode(value))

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
            val log: (String) -> Unit = { Log.w(TAG, it) }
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
                log = log,
                hub = ProviderHubLink(app, resolver, appId, log),
            )
        }

        private const val TAG = "AppptSettings"
        private const val HUB_SYNC_INTERVAL_MS = 500L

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
            hub: HubLink? = null,
            autoSync: Boolean = true,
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
            return AppSettings(codec, store, default, contentResolver, deviceName, clock, log, hub, scope.takeIf { autoSync })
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

/**
 * 端末内の保存形式。`values` は全スコープの「キー → 値」（スコープはデータクラスの宣言で決まる）。
 * `hubValues` は最後にハブと揃えた synced の値。スキーマが変わると、別の同期の単位になるので捨てる。
 */
@Serializable
internal data class StoredSettings(
    val schemaVersion: Int,
    val values: JsonObject = JsonObject(emptyMap()),
    val hubValues: JsonObject = JsonObject(emptyMap()),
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
