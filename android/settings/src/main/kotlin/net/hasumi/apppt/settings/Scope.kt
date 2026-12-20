package net.hasumi.apppt.settings

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialInfo

/**
 * 設定キーのスコープ。[key] は設定ファイルの `values` の中での名前（docs/settings-format.md §4）。
 */
public enum class Scope(public val key: String) {
    /** 全端末で同じにする値。書き出し・取り込みの対象。 */
    SYNCED("synced"),

    /** 端末ごとの値。書き出すが、取り込みは利用者が明示したときだけ。 */
    DEVICE("device"),

    /** 秘密の値。端末内にだけ保存し、書き出さない。 */
    SECRET("secret"),
}

/** 全端末で同じにする設定（[Scope.SYNCED]）。 */
@OptIn(ExperimentalSerializationApi::class)
@SerialInfo
@Target(AnnotationTarget.PROPERTY)
public annotation class Synced

/** 端末ごとの設定（[Scope.DEVICE]）。他の端末からの取り込みでは既定で無視する。 */
@OptIn(ExperimentalSerializationApi::class)
@SerialInfo
@Target(AnnotationTarget.PROPERTY)
public annotation class DeviceLocal

/** 秘密の設定（[Scope.SECRET]）。書き出さない。 */
@OptIn(ExperimentalSerializationApi::class)
@SerialInfo
@Target(AnnotationTarget.PROPERTY)
public annotation class Secret
