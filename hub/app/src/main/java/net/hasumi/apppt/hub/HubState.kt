package net.hasumi.apppt.hub

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** 登録先。[token] は暗号化してある（[TokenCipher]）。 */
@Serializable
data class Account(val server: String, val deviceId: String, val deviceName: String, val token: String)

/**
 * 1つのキーの値。[rev] は最後に見たサーバーの rev（0 はまだ無い）。
 * [pending] なら、[rev] をもとにした、まだサーバーに届いていない変更。
 */
@Serializable
data class Item(val value: JsonElement, val rev: Long = 0, val pending: Boolean = false)

/** 同期の単位。スキーマの版が違う設定は混ぜない（SPEC §7.1）。 */
@Serializable
data class SettingsUnit(val app: String, val schemaVersion: Int, val items: Map<String, Item> = emptyMap())

@Serializable
data class HubState(
    val account: Account? = null,
    /** サーバーが端末トークンを受け付けなくなった（失効した）。登録し直すまで同期しない。 */
    val revoked: Boolean = false,
    val since: Long = 0,
    val units: List<SettingsUnit> = emptyList(),
    val lastSyncAt: Long? = null,
    val lastError: String? = null,
) {
    val pendingCount: Int get() = units.sumOf { u -> u.items.values.count { it.pending } }

    fun unit(app: String, schemaVersion: Int): SettingsUnit =
        units.firstOrNull { it.app == app && it.schemaVersion == schemaVersion } ?: SettingsUnit(app, schemaVersion)

    fun withUnit(unit: SettingsUnit): HubState =
        copy(units = units.filterNot { it.app == unit.app && it.schemaVersion == unit.schemaVersion } + unit)
}

/** 状態を1つの JSON ファイルに持つ。書き込みは一時ファイル → fsync → rename。 */
class StateStore(private val file: File) {
    private val mutable: MutableStateFlow<HubState> = MutableStateFlow(load())
    val state: StateFlow<HubState> = mutable.asStateFlow()

    /** 保存できたときだけ状態を差し替える。変わらなければ書かない。 */
    @Synchronized
    fun update(transform: (HubState) -> HubState): HubState {
        val current = mutable.value
        val next = transform(current)
        if (next == current) return current
        save(next)
        mutable.value = next
        return next
    }

    private fun save(state: HubState) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        FileOutputStream(tmp).use {
            it.write(json.encodeToString(HubState.serializer(), state).toByteArray())
            it.fd.sync()
        }
        if (!tmp.renameTo(file)) throw IOException("cannot replace $file")
    }

    /** 壊れていたら退避して空から始める。値は各アプリとサーバーにもあるので、登録し直せば揃う。 */
    private fun load(): HubState {
        if (!file.exists()) return HubState()
        return try {
            json.decodeFromString(HubState.serializer(), file.readText())
        } catch (e: SerializationException) {
            file.renameTo(File(file.path + ".broken"))
            HubState(lastError = "保存していた状態が壊れていたため、初期化しました。登録し直してください。")
        }
    }

    companion object {
        val json: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}
