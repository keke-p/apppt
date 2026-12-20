package net.hasumi.apppt.settings

/** 設定ファイルの取り込み結果。 */
public sealed interface ImportResult {
    /**
     * 取り込んだ。[applied] は値を反映したキー（ファイルの値が現在と同じでも含む）。
     * [warnings] は取り込まなかったものの理由。
     */
    public data class Success(
        public val applied: List<String>,
        public val warnings: List<ImportWarning>,
    ) : ImportResult

    /** ファイル全体を拒否した。設定は何も変わっていない。 */
    public data class Rejected(
        public val reason: RejectReason,
        public val message: String,
    ) : ImportResult
}

/** ファイル全体を拒否した理由（docs/settings-format.md §6）。 */
public enum class RejectReason {
    /** JSON として読めない、または構造が壊れている。 */
    MALFORMED,

    /** apppt の設定ファイルではない（`format` が違う）。 */
    NOT_SETTINGS_FILE,

    /** `formatVersion` がこの SDK より新しい。SDK を組み込んだアプリの更新が必要。 */
    UNSUPPORTED_FORMAT_VERSION,

    /** 別のアプリの設定ファイル。 */
    APP_MISMATCH,

    /** `schemaVersion` がこのアプリより新しい。アプリの更新が必要。 */
    SCHEMA_TOO_NEW,

    /** 古い `schemaVersion` から移すための移行処理がない。 */
    MIGRATION_MISSING,

    /** 移行処理が例外を投げた。 */
    MIGRATION_FAILED,

    /** ファイルが大きすぎる（[AppSettings.MAX_FILE_BYTES] を超える）。 */
    TOO_LARGE,
}

/** 取り込まなかったキーやスコープ。ファイルのほかの部分は取り込んでいる。 */
public sealed interface ImportWarning {
    /** アプリが知らないキー。 */
    public data class UnknownKey(public val scope: String, public val key: String) : ImportWarning

    /** 型や値がアプリの定義に合わないキー。 */
    public data class InvalidValue(public val scope: String, public val key: String, public val detail: String) : ImportWarning

    /** ファイルのスコープと、アプリが定めるそのキーのスコープが違う。 */
    public data class ScopeMismatch(public val scope: String, public val key: String, public val expected: Scope) : ImportWarning

    /** 取り込まないスコープ（`secret` や未知のスコープ）。 */
    public data class UnknownScope(public val scope: String) : ImportWarning

    /** `includeDevice = false` なので、端末ごとの設定 [count] 件を取り込まなかった。 */
    public data class DeviceValuesSkipped(public val count: Int) : ImportWarning
}
