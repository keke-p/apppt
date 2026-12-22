package net.hasumi.apppt.hub

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import net.hasumi.apppt.settings.HubRequest
import net.hasumi.apppt.settings.HubResponse
import java.io.IOException

/** 端末トークンの暗号化。本番は Android Keystore（[KeystoreCipher]）。 */
interface TokenCipher {
    fun encrypt(plain: String): String

    /** 復号できなければ null（鍵が失われたなど）。 */
    fun decrypt(encrypted: String): String?
}

enum class SyncOutcome { OK, NOT_ENROLLED, REVOKED, FAILED }

/** ハブの中核：アプリとの受け渡しと、サーバーとの同期。Android に依存しない。 */
class HubCore(
    private val store: StateStore,
    private val api: HubApi,
    private val cipher: TokenCipher,
    private val installed: () -> Map<String, Long>,
    /** サーバーから新しい値が届いたアプリに知らせる。 */
    private val notifyApp: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    val state get() = store.state
    private val network = Mutex()

    /**
     * アプリの変更を受け取り、そのスキーマの今の値をすべて返す。
     * もとにした値が今の値と違う変更は採用しない。ハブに値があるのに、もとの値が無い変更も同じ。
     */
    fun exchange(request: HubRequest): HubResponse {
        val next = store.update { state ->
            val unit = state.unit(request.app, request.schemaVersion)
            val items = unit.items.toMutableMap()
            for (c in request.changes) {
                val current = items[c.key]
                val accepted = current == null || (c.hasBase && c.base == current.value)
                if (accepted && current?.value != c.value) {
                    items[c.key] = Item(c.value, current?.rev ?: 0, pending = true)
                }
            }
            if (items == unit.items) state else state.withUnit(unit.copy(items = items))
        }
        return HubResponse(JsonObject(next.unit(request.app, request.schemaVersion).items.mapValues { it.value.value }))
    }

    /** 登録する。成功したら、手元の値をすべて送り直す（サーバーに既にある値は、サーバーが優先する）。 */
    suspend fun enroll(server: String, code: String, name: String) = exclusively {
        val r = api.enroll(server, EnrollRequest(code, name))
        val account = Account(server, r.deviceId, name, cipher.encrypt(r.token))
        store.update { it.resend().copy(account = account, revoked = false, lastSyncAt = null, lastError = null) }
        Unit
    }

    /** この端末の登録情報を消す。値は残す。サーバー側の失効は管理画面で行う。 */
    suspend fun forget() = exclusively {
        store.update { it.copy(account = null, revoked = false, lastSyncAt = null, lastError = null) }
        Unit
    }

    suspend fun sync(): SyncOutcome = exclusively {
        val start = state.value
        val account = start.account ?: return@exclusively SyncOutcome.NOT_ENROLLED
        if (start.revoked) return@exclusively SyncOutcome.REVOKED
        val token = cipher.decrypt(account.token) ?: return@exclusively revoked()
        try {
            // サーバーが古いバックアップに戻っていたら、失われた値を送り直す
            if (syncOnce(account.server, token)) syncOnce(account.server, token)
            store.update { it.copy(lastSyncAt = now(), lastError = null) }
            SyncOutcome.OK
        } catch (e: HttpStatusException) {
            if (e.status == 401) revoked() else failed(e)
        } catch (e: IOException) {
            failed(e)
        }
    }

    suspend fun releases(): List<Release> {
        val account = state.value.account ?: return emptyList()
        val token = cipher.decrypt(account.token) ?: return emptyList()
        return withContext(io) { api.releases(account.server, token) }
    }

    suspend fun installedVersions(): Map<String, Long> = withContext(io) { installed() }

    /** 通信・ファイル・暗号化で待つので、画面のスレッドでは動かさない。同時に1つだけ。 */
    private suspend fun <T> exclusively(block: suspend () -> T): T = network.withLock { withContext(io) { block() } }

    private fun revoked(): SyncOutcome {
        store.update { it.copy(revoked = true, lastError = null) }
        return SyncOutcome.REVOKED
    }

    private fun failed(e: IOException): SyncOutcome {
        store.update { it.copy(lastError = describe(e)) }
        return SyncOutcome.FAILED
    }

    /** 1往復する。サーバーの rev が巻き戻っていたら true。 */
    private fun syncOnce(server: String, token: String): Boolean {
        val before = state.value
        val changes = before.units.flatMap { u ->
            u.items.filterValues { it.pending }.map { (key, i) -> Change(u.app, u.schemaVersion, key, i.value, i.rev) }
        }
        val response = api.sync(server, token, SyncRequest(before.since, changes, installed()))
        val rewound = response.rev < before.since
        val updatedApps = mutableSetOf<String>()
        store.update { state ->
            updatedApps.clear()
            val merged = merge(state, changes, response, updatedApps)
            if (rewound) merged.resend() else merged
        }
        updatedApps.forEach(notifyApp)
        return rewound
    }

    private fun merge(state: HubState, changes: List<Change>, response: SyncResponse, updatedApps: MutableSet<String>): HubState {
        val sent = changes.associate { Triple(it.app, it.schemaVersion, it.key) to it.value }
        val units = state.units.associateTo(LinkedHashMap()) { (it.app to it.schemaVersion) to it.items.toMutableMap() }
        for (e in response.entries) {
            val items = units.getOrPut(e.app to e.schemaVersion) { mutableMapOf() }
            val current = items[e.key]
            val sentValue: JsonElement? = sent[Triple(e.app, e.schemaVersion, e.key)]
            if (current != null && current.pending && current.value != sentValue) {
                // 通信中にアプリが変えた。送った値の続きなら、今の rev をもとにした変更として次に送る。
                // 送っていないキーなら rev は変えない（次に送ったとき、サーバーが衝突と判断する）
                if (sentValue != null) items[e.key] = current.copy(rev = e.rev)
                continue
            }
            if (current?.value != e.value) updatedApps += e.app
            items[e.key] = Item(e.value, e.rev)
        }
        for (r in response.rejected) {
            val items = units[r.app to r.schemaVersion] ?: continue
            val current = items[r.key] ?: continue
            // 送り直しても通らないので、端末の中だけの値として残す
            if (current.value == sent[Triple(r.app, r.schemaVersion, r.key)]) items[r.key] = current.copy(pending = false)
        }
        return state.copy(
            since = response.rev,
            units = units.map { (k, items) -> SettingsUnit(k.first, k.second, items) },
        )
    }

    /** すべての値を「まだサーバーに無い値」に戻す。 */
    private fun HubState.resend() = copy(
        since = 0,
        units = units.map { u -> u.copy(items = u.items.mapValues { Item(it.value.value, 0, pending = true) }) },
    )

    companion object {
        fun describe(e: IOException): String = when {
            e is HttpStatusException && e.status == 403 -> "登録番号が違うか、期限が切れています"
            e is HttpStatusException && e.status == 404 -> "サーバーで設定同期が有効になっていません（ADMIN_TOKEN）"
            e is HttpStatusException -> "サーバーがエラーを返しました（${e.status}）"
            else -> "サーバーに接続できません"
        }
    }
}
