package net.hasumi.apppt.hub

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import kotlinx.serialization.SerializationException
import net.hasumi.apppt.settings.HubContract
import net.hasumi.apppt.settings.HubRequest
import net.hasumi.apppt.settings.HubResponse

/** 各アプリの設定 SDK との窓口。使うのは call("sync") だけ（[HubContract]）。 */
class SettingsProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != HubContract.METHOD_SYNC) return null
        val context = context ?: return null
        // call() には、フレームワークの読み書きの権限の検査が掛からないので、自分で確かめる
        context.enforceCallingOrSelfPermission(HubContract.PERMISSION, "hub settings")
        val text = extras?.getString(HubContract.EXTRA_JSON) ?: throw IllegalArgumentException("no request")
        val request = try {
            StateStore.json.decodeFromString(HubRequest.serializer(), text)
        } catch (e: SerializationException) {
            throw IllegalArgumentException("bad request")
        }
        if (Binder.getCallingUid() != Process.myUid() && !owns(callingPackage, request.app)) {
            throw SecurityException("$callingPackage cannot access settings of ${request.app}")
        }
        val hub = Hub.get(context)
        val response = hub.exchange(request)
        if (request.changes.isNotEmpty() && hub.state.value.account != null) SyncScheduler.requestSoon(context)
        return Bundle().apply {
            putString(HubContract.EXTRA_JSON, StateStore.json.encodeToString(HubResponse.serializer(), response))
        }
    }

    override fun getType(uri: Uri): String? = null
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?): Int = 0
    override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int = 0

    companion object {
        /** アプリが触れるのは自分の設定だけ。`applicationIdSuffix` 付きの版は、元のアプリの設定も使える。 */
        fun owns(callingPackage: String?, app: String): Boolean =
            callingPackage != null && (callingPackage == app || callingPackage.startsWith("$app."))
    }
}
