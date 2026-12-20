package net.hasumi.apppt.settings

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * 設定スキーマを版 [from] から [to]（= [from] + 1）へ移す処理。
 *
 * [migrate] には「設定キー → 値」の [JsonObject] が渡される。
 * - 設定ファイルの取り込みでは、スコープ（`synced`、`device`）ごとに別々に呼ばれる。
 * - 端末内に保存した値の移行では、全スコープのキーをまとめた1つのオブジェクトで呼ばれる。
 *
 * そのため、移行処理はキーがどのスコープにあるかに依存しないように書く（例：あれば名前を変える）。
 */
public class Migration(
    public val from: Int,
    public val to: Int,
    public val migrate: (JsonObject) -> JsonObject,
) {
    init {
        require(from >= 1) { "Migration.from must be >= 1: $from" }
        require(to == from + 1) { "Migration must go one version at a time: $from -> $to" }
    }

    override fun toString(): String = "Migration($from -> $to)"
}

/** キー [from] があれば、同じ位置のまま [to] に名前を変える。[to] が既にあれば [from] の値で置き換える。 */
public fun JsonObject.renameKey(from: String, to: String): JsonObject {
    if (from !in this || from == to) return this
    val out = LinkedHashMap<String, JsonElement>()
    for ((k, v) in this) {
        when (k) {
            from -> out[to] = v
            to -> {}
            else -> out[k] = v
        }
    }
    return JsonObject(out)
}

/** キー [key] があれば取り除く。 */
public fun JsonObject.removeKey(key: String): JsonObject =
    if (key in this) JsonObject(this - key) else this
