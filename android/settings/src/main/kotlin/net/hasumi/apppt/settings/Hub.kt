package net.hasumi.apppt.settings

import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/**
 * ハブアプリとの取り決め（SPEC §7.3）。ハブアプリの ContentProvider もこれを使う。
 *
 * `call(METHOD_SYNC, extras = { EXTRA_JSON: HubRequest })` が `{ EXTRA_JSON: HubResponse }` を返す。
 */
public object HubContract {
    public const val PACKAGE: String = "net.hasumi.apppt.hub"
    public const val AUTHORITY: String = "net.hasumi.apppt.hub.settings"
    public const val PERMISSION: String = "net.hasumi.apppt.hub.permission.SETTINGS"
    public const val METHOD_SYNC: String = "sync"
    public const val EXTRA_JSON: String = "json"

    /** サーバーから新しい値が届いたときに通知される URI。 */
    public fun changesUri(appId: String): Uri = Uri.parse("content://$AUTHORITY/apps/$appId")
}

/** アプリ → ハブ。[changes] は synced のキーだけ。 */
@Serializable
public data class HubRequest(
    val app: String,
    val schemaVersion: Int,
    val changes: List<HubChange> = emptyList(),
)

/**
 * 1キーの変更。[base] は、もとにしたハブの値。[hasBase] が false なら、まだハブの値を見たことがない。
 * （値として null があり得るので、[base] だけでは区別できない）
 */
@Serializable
public data class HubChange(
    val key: String,
    val value: JsonElement,
    val hasBase: Boolean = false,
    val base: JsonElement = JsonNull,
)

/** ハブ → アプリ。[values] は、変更を反映した後の、そのスキーマの synced 全件。 */
@Serializable
public data class HubResponse(val values: JsonObject)

/** ハブとの通信路。テストで差し替える。 */
internal interface HubLink {
    /** 変更を渡して今の値を受け取る。ハブが使えなければ null。 */
    suspend fun sync(request: HubRequest): HubResponse?

    /** ハブに新しい値が届いたら [listener] を呼ぶ。 */
    fun setListener(listener: () -> Unit)
}

/**
 * ハブアプリの ContentProvider につなぐ。ハブが無い・署名が違う・権限が無いときは「使えない」とするだけで、
 * アプリは落とさない。
 */
internal class ProviderHubLink(
    private val context: Context,
    private val resolver: ContentResolver,
    private val appId: String,
    private val log: (String) -> Unit,
) : HubLink {
    private var listener: () -> Unit = {}
    private var observing = false

    override fun setListener(listener: () -> Unit) {
        this.listener = listener
    }

    override suspend fun sync(request: HubRequest): HubResponse? {
        // ハブが無い（または <queries> が無くて見えない）場合は SIGNATURE_UNKNOWN_PACKAGE
        val match = context.packageManager.checkSignatures(context.packageName, HubContract.PACKAGE)
        if (match != PackageManager.SIGNATURE_MATCH) return null
        return try {
            observe() // 先に登録して、呼び出しの直後に届いた変更を取りこぼさない
            val extras = Bundle()
            extras.putString(HubContract.EXTRA_JSON, SettingsCodec.json.encodeToString(HubRequest.serializer(), request))
            val out = resolver.call(Uri.parse("content://${HubContract.AUTHORITY}"), HubContract.METHOD_SYNC, null, extras)
            val text = out?.getString(HubContract.EXTRA_JSON) ?: return null
            SettingsCodec.json.decodeFromString(HubResponse.serializer(), text)
        } catch (e: SecurityException) {
            log("hub refused access (is ${HubContract.PERMISSION} declared in the manifest?): ${e.message}")
            null
        } catch (e: SerializationException) {
            log("cannot understand the hub: ${e.message}")
            null
        } catch (e: IllegalArgumentException) {
            log("hub is not available: ${e.message}")
            null
        }
    }

    @Synchronized
    private fun observe() {
        if (observing) return
        val observer = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) = listener()
        }
        resolver.registerContentObserver(HubContract.changesUri(appId), false, observer)
        observing = true
    }
}
