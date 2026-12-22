package net.hasumi.apppt.hub

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import net.hasumi.apppt.settings.AppSettings
import net.hasumi.apppt.settings.DeviceLocal
import net.hasumi.apppt.settings.HubContract
import net.hasumi.apppt.settings.HubRequest
import net.hasumi.apppt.settings.Synced
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File

@Serializable
data class Prefs(@Synced val size: Int = 16, @DeviceLocal val dir: String? = null)

/** 設定 SDK → ContentProvider → ハブを、Android の擬似環境で通す。 */
@RunWith(RobolectricTestRunner::class)
class ProviderTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val api = object : HubApi() {
        override fun enroll(server: String, request: EnrollRequest) = EnrollResponse("d", "t")
        override fun sync(server: String, token: String, request: SyncRequest) =
            SyncResponse(1, listOf(Entry(app.packageName, 1, "size", n(30), 1)))
        override fun releases(server: String, token: String) = listOf(
            Release(app.packageName, "ハブ", 2, "0.2.0", downloadUrl = "https://s/dl"), Release("a.b", "別のアプリ", 1, "1.0", downloadUrl = "https://s/dl2"),
        )
    }
    private val hub = HubCore(
        StateStore(File(app.filesDir, "hub-test.json")), api, FakeCipher, { emptyMap() },
        { app.contentResolver.notifyChange(HubContract.changesUri(it), null) },
    )

    @Before
    fun setUp() {
        Hub.replaceForTest(hub)
        shadowOf(app).grantPermissions(HubContract.PERMISSION)
        sign(Signature("01"))
        Robolectric.setupContentProvider(SettingsProvider::class.java, HubContract.AUTHORITY)
    }

    /** 擬似環境のアプリには署名が無いので付ける。 */
    @Suppress("DEPRECATION")
    private fun sign(signature: Signature?) {
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).signatures = signature?.let { arrayOf(it) }
    }

    @After
    fun tearDown() = Hub.replaceForTest(null)

    @Test
    fun sdkTalksToTheHub() = runBlocking {
        val settings = AppSettings.create(app, schemaVersion = 1, default = Prefs())
        settings.update { it.copy(size = 20, dir = "/x") }
        withTimeout(10_000) { while (hub.exchange(HubRequest(app.packageName, 1)).values["size"] != n(20)) delay(20) }
        assertNull("端末ごとの設定はハブに渡さない", hub.exchange(HubRequest(app.packageName, 1)).values["dir"])

        // サーバーから新しい値が届くと、アプリの設定に自動で反映される
        hub.enroll("https://s", "12345678", "A")
        hub.sync()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("/x", withTimeout(10_000) { settings.flow.first { it.size == 30 } }.dir)
    }

    @Test
    fun hubWithoutMatchingSignatureIsNotUsed() = runBlocking {
        sign(null)
        val settings = AppSettings.create(app, schemaVersion = 1, default = Prefs())
        settings.update { it.copy(size = 20) }
        assertEquals(false, settings.syncWithHub())
        assertEquals(20, settings.get().size)
        assertNull(hub.exchange(HubRequest(app.packageName, 1)).values["size"])
    }

    @Test
    fun badRequestsAreRefused() {
        val uri = Uri.parse("content://${HubContract.AUTHORITY}")
        assertNull(app.contentResolver.call(uri, "other", null, null))
        assertThrows(IllegalArgumentException::class.java) { app.contentResolver.call(uri, HubContract.METHOD_SYNC, null, Bundle()) }
        val broken = Bundle().apply { putString(HubContract.EXTRA_JSON, "{") }
        assertThrows(IllegalArgumentException::class.java) { app.contentResolver.call(uri, HubContract.METHOD_SYNC, null, broken) }
        shadowOf(app).denyPermissions(HubContract.PERMISSION)
        assertThrows(SecurityException::class.java) { app.contentResolver.call(uri, HubContract.METHOD_SYNC, null, broken) }
    }

    @Test
    fun manifestProtectsTheProvider() {
        val p = app.packageManager.getProviderInfo(ComponentName(app, SettingsProvider::class.java), 0)
        assertEquals(HubContract.PERMISSION, p.readPermission)
        assertEquals(HubContract.PERMISSION, p.writePermission)
        assertEquals(HubContract.AUTHORITY, p.authority)
        val perm = app.packageManager.getPermissionInfo(HubContract.PERMISSION, 0)
        assertEquals(android.content.pm.PermissionInfo.PROTECTION_SIGNATURE, perm.protection)
        assertEquals(HubContract.PACKAGE, app.packageName)
    }

    @Test
    fun screensAreBuilt() = runBlocking {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("apppt-hub://enroll?server=https%3A%2F%2Fapps.example.net"))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        val found = app.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        assertNotNull(found)
        // 画面を実際に組み立てて、落ちないことも確かめる
        Robolectric.buildActivity(MainActivity::class.java, intent).use { it.setup() }

        // 登録済みの画面。Compose はメインスレッドの実行環境をプロセス内で使い回すので、
        // 画面を出すテストを2つに分けると、後の方が動かない
        hub.enroll("https://s", "12345678", "A")
        Robolectric.buildActivity(MainActivity::class.java).use {
            it.setup()
            withTimeout(10_000) {
                while (hub.state.value.lastSyncAt == null) { // 開くと同期する
                    // Compose は描画のフレームごとに進むので、擬似環境の時計も進める
                    shadowOf(android.os.Looper.getMainLooper()).idleFor(20, java.util.concurrent.TimeUnit.MILLISECONDS)
                    delay(5)
                }
            }
            shadowOf(android.os.Looper.getMainLooper()).idle()
        }
    }
}
