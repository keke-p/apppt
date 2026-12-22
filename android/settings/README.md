# apppt 設定 SDK（`uk.mm0.apppt:settings`）

自作アプリの設定をデータクラスで宣言し、端末内に保存し、設定ファイル（`.apppt.json`）へ書き出し・取り込みする。
サーバーやハブアプリがなくても単独で動き、ハブアプリがあれば端末間で自動同期する。ファイル形式は [docs/settings-format.md](../../docs/settings-format.md)、設計は [SPEC.md](../../SPEC.md) §6。

## 組み込み

前提：minSdk 26 以上、Kotlin 2.1 以上（2.2 以上を推奨）、`jvmTarget` 17 以上。AGP の版は問わない（SDK は AGP を使わない JVM ライブラリなので、アプリの AGP と衝突しない）。

1. apppt リポジトリを、アプリのリポジトリと同じ階層に置く（CI では submodule などで取得する）。apppt の `android/local.properties` に `sdk.dir` を書くか、`ANDROID_HOME` を設定しておく（SDK のコンパイルに `platforms;android-35` の `android.jar` を使う）。

2. `settings.gradle.kts`：

   ```kotlin
   includeBuild("../apppt/android")
   ```

3. `app/build.gradle.kts`：

   ```kotlin
   plugins {
       // アプリの Kotlin と同じ版
       id("org.jetbrains.kotlin.plugin.serialization") version "<Kotlin の版>"
   }
   dependencies {
       implementation("uk.mm0.apppt:settings")  // 版は書かない（composite build が置き換える）
   }
   ```

## 使い方

```kotlin
@Serializable
data class ViewerSettings(
    @Synced val fontSizeSp: Int = 16,              // 全端末で同じにする
    @Synced val vertical: Boolean = true,
    @DeviceLocal val lastOpenedDir: String? = null, // 端末ごと（取り込みは既定で無視）
    @Secret val apiToken: String? = null,           // 書き出さない
)

// Application で1回だけ作り、シングルトンとして持つ
val settings = AppSettings.create(
    context,
    schemaVersion = 1,
    default = ViewerSettings(),
)

settings.flow.collect { render(it) }               // Flow<ViewerSettings>
settings.update { it.copy(fontSizeSp = 18) }
```

- プロパティごとに `@Synced` / `@DeviceLocal` / `@Secret` のどれか1つを **必ず** 付ける。付け忘れると `create` が例外を投げる。
- キー名はプロパティ名（`@SerialName` があればそれ）。
- `applicationIdSuffix`（`.debug` など）を使うアプリは、`appId = "元のパッケージ名"` を渡す。渡さないと、debug 版と release 版で設定ファイルをやり取りできない。

### 端末間の自動同期（ハブアプリ）

ハブアプリ（`uk.mm0.apppt.hub`）が入っていて、同じリリース鍵で署名されていれば、`@Synced` の設定は自動で同期される。コードの変更は要らない。マニフェストに次を足す。

`app/src/main/AndroidManifest.xml`：

```xml
<uses-permission android:name="uk.mm0.apppt.hub.permission.SETTINGS" />
<queries>
    <package android:name="uk.mm0.apppt.hub" />
</queries>
```

`app/src/release/AndroidManifest.xml`（**release だけ**に置く）：

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <!-- ハブより先に入っても権限が成立するように、アプリ側でも同じものを宣言する -->
    <permission
        android:name="uk.mm0.apppt.hub.permission.SETTINGS"
        android:protectionLevel="signature" />
</manifest>
```

`<permission>` を main に置くと、debug 鍵で署名した版が、ハブの入った端末にインストールできなくなる（同じ権限を別の鍵で宣言できないため）。

- ハブが無い端末、debug 版、マニフェストに書き忘れたアプリは、これまでどおり端末の中だけで動く。
- 同じ項目を2台で変えたときは、先にサーバーに届いた方が残る。後から加わった端末の値で、既にある値は上書きしない。
- `schemaVersion` が違う端末どうしは同期しない。型や意味を変えるときは必ず `schemaVersion` を上げる。
- 長く背面にいたアプリを前面に戻したときにすぐ揃えたければ、`settings.syncWithHub()` を呼ぶ。

### これまでの設定を移す（SharedPreferences などから）

既にあるアプリに組み込むときは、**Context 版の `create` を呼ぶ前に** 移し終える。`create` するとハブとの同期が始まるので、後から移すと、ハブから届いた値を古い値で上書きし、それがほかの端末にも広がる。

Context なしの `create(file, ...)`（ハブと同期しない）で `File(context.filesDir, "datastore/${AppSettings.STORE_FILE_NAME}")` を開いて `update` し、渡した `scope` を cancel して join してから、Context 版の `create` を呼ぶ。実例：opencloud-sync の `LegacySettings` と `SettingsRepository`。

### 書き出しと取り込み（SAF）

```kotlin
val exportDoc = registerForActivityResult(ActivityResultContracts.CreateDocument(AppSettings.MIME_TYPE)) { uri ->
    if (uri != null) lifecycleScope.launch { settings.exportTo(uri) }
}
val importDoc = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
    if (uri != null) lifecycleScope.launch {
        when (val r = settings.importFrom(uri)) {
            is ImportResult.Success -> toast("${r.applied.size} 件を取り込みました")
            is ImportResult.Rejected -> toast(
                when (r.reason) {
                    RejectReason.SCHEMA_TOO_NEW, RejectReason.UNSUPPORTED_FORMAT_VERSION -> "アプリを更新してください"
                    RejectReason.APP_MISMATCH -> "別のアプリの設定ファイルです"
                    else -> "設定ファイルを読めませんでした"
                }
            )
        }
    }
}

exportDoc.launch(settings.suggestedFileName())     // 例：viewer-20261220-1430.apppt.json
// ファイルマネージャーによっては .apppt.json を octet-stream として扱うので両方渡す
importDoc.launch(arrayOf(AppSettings.MIME_TYPE, "application/octet-stream"))
```

- 取り込みは、ファイルにあるキーだけを上書きする（マージ）。知らないキーと型が合わないキーは、そのキーだけ無視して `ImportResult.Success.warnings` に入る。
- 端末ごとの設定（`@DeviceLocal`）は既定で取り込まない。同じ端末へ戻すときは `importFrom(uri, includeDevice = true)`。
- `@Secret` の値は書き出さない。取り込みでも変わらない。
- 読み書きの I/O エラー（`IOException`、権限の `SecurityException`）は例外のまま投げるので、呼び出し側で扱う。

### アプリのユニットテスト

Context なしで作れるので、設定の往復や移行を JVM のテストで確かめられる。

```kotlin
val settings = AppSettings.create(
    file = File(tmp.root, "apppt-settings.json"),
    serializer = ViewerSettings.serializer(),
    schemaVersion = 1,
    default = ViewerSettings(),
    appId = "net.example.viewer",
    scope = CoroutineScope(Dispatchers.IO + Job()),   // テストの終わりに cancel する
)
val text = settings.exportJson()
other.importJson(text)
```

組み込み例：KkpNovelViewer の `SettingsTransferTest`。

### スキーマの変更（移行）

キー名・型・スコープを変えたら `schemaVersion` を1つ上げ、その版への移行処理を足す。

```kotlin
AppSettings.create(
    context,
    schemaVersion = 3,
    default = ViewerSettings(),
    migrations = listOf(
        Migration(1, 2) { it.renameKey("fontSize", "fontSizeSp") },
        Migration(2, 3) { it.removeKey("legacyFlag") },
    ),
)
```

- 移行処理には「キー → 値」の `JsonObject` が渡される。取り込みではスコープごと、端末内の保存値では全キーまとめて呼ばれるので、キーのスコープに依存しない書き方にする。
- 移行処理は消さずに残す。古い版の設定ファイルを取り込むときに使う（欠けていると取り込みを拒否する）。
- アプリを更新して起動すると、保存済みの値も自動で移行する。移行できなかったときもアプリは落とさず、名前の合うキーだけ引き継ぐ。

## 端末内の保存

- 保存先は `files/datastore/apppt-settings.json`（DataStore）。全スコープを平文で保存する。
- `@Secret` を使い、Android の自動バックアップを有効にしているアプリは、このファイルをバックアップの対象から外す：

  ```xml
  <!-- res/xml/data_extraction_rules.xml（Android 12 以降） -->
  <data-extraction-rules>
      <cloud-backup><exclude domain="file" path="datastore/apppt-settings.json" /></cloud-backup>
      <device-transfer><exclude domain="file" path="datastore/apppt-settings.json" /></device-transfer>
  </data-extraction-rules>
  <!-- res/xml/backup_rules.xml（Android 11 以前、android:fullBackupContent） -->
  <full-backup-content>
      <exclude domain="file" path="datastore/apppt-settings.json" />
  </full-backup-content>
  ```

## 開発

```sh
cd android
echo "sdk.dir=$HOME/Android/Sdk" > local.properties   # Android SDK の場所（コミットしない）
./gradlew build                                       # ユニットテスト
```
