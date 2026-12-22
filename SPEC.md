# SPEC: apppt — 個人用アプリ配布・設定同期プラットフォーム

このファイルは、このリポジトリで開発を続けるエージェント（Claude Code）と人間のための仕様書。
作業前に必ず全体を読み、決定事項（§2）と不変条件（§4）に反する変更をしないこと。
仕様を変えるときは、コードより先にこのファイルを更新し、§9 の変更履歴に1行追記する。

---

## 1. 目的と範囲

- 個人が所有する Android 端末 **約10台** に、自作アプリを配布する。
- 自作アプリの設定を **インポート/エクスポート** でき、将来は端末間で **同期** できるようにする。
- 利用者は所有者本人のみ。マルチテナント、外部公開、課金、Play ストア配布は対象外。

## 2. 決定事項（変更には所有者の合意が必要）

| # | 決定 | 理由 |
|---|---|---|
| D1 | 配布は **通知 → ブラウザでダウンロード → 手動インストール**。自動更新・サイレントインストールはしない | 所有者の要件。PackageInstaller / Device Owner / Shizuku は不要 |
| D2 | 通知は自前ホストの **ntfy**。FCM / Firebase は使わない | Google 依存を避け、curl 1行で送れる |
| D3 | APK は apppt から **HMAC-SHA256 の期限付き署名 URL** で配る | URL 漏えい時の被害を期限で限定する |
| D4 | 自作アプリは **すべて同一のリリース鍵** で署名する | 上書き更新の前提。設定共有の signature 権限の前提。開発者認証の登録単位 |
| D5 | 設定同期は端末ごとに1本の **ハブアプリ** が担い、各アプリは signature 権限付き ContentProvider 経由で読み書きする | 端末登録と認証を1か所に集め、各アプリにネットワーク処理を持たせない |
| D6 | 設定ファイルのインポート/エクスポートは、サーバーなしでも動く **最小単位** として先に作る | 移行・バックアップ・ダウングレード時の退避に単独で使える |
| D7 | サーバーは Go。依存は標準ライブラリを優先し、追加は1つずつ理由を書いて入れる | 保守を軽くする |
| D8 | サーバーは既存の Traefik 配下に Docker Compose で置く | 所有者の既存環境 |
| D9 | apppt 自身の部品のパッケージ名は `net.hasumi.apppt.*`。設定 SDK は `net.hasumi.apppt.settings`、ハブアプリは `net.hasumi.apppt.hub`（2026-12-20 所有者確認済み） | 所有者のドメインから。ハブのパッケージ名は開発者認証に登録したら変えられない |
| D10 | Android 側の minSdk は 26（Android 8.0） | 所有者の手持ち端末に合わせる。`java.time` を使える |
| D11 | 設定 SDK はこのリポジトリの `android/` に置き、各アプリは Gradle の composite build（`includeBuild`）で参照する | 新しい基盤（Maven リポジトリ）が要らない。Maven への公開は必要になったら足す |
| D12 | 設定ファイルの形式は、言語に依存しない仕様として `docs/settings-format.md` に定める | Windows のアプリを対象にするかは未定だが、後から対象にしても困らないようにする |
| D13 | ntfy は apppt の Compose に含めず、Unbox（個人用 Web メール）と共有する **独立した基盤**（`/home/keke/git/infra/ntfy/` の Compose）として動かす。apppt は外部ネットワーク `ntfy` に参加し、`http://ntfy:80` に送る（2026-12-20 所有者合意） | ntfy アプリは同じサーバーのトピックを1本の常時接続で受けるため、サーバーを1つにすれば通知元が増えても端末の電池負担が増えない。アプリどうしは直接つながず、共有するのは ntfy だけ。詳細は Unbox の SPEC 第8章「届け方」 |
| D14 | ntfy のユーザーは役割ごとに分け、端末ごとには分けない：`publisher`（`apps-*` 書き込み、apppt）、`unbox`（`mail-*` 書き込み、Unbox）、`phone`（`apps-*` 読み取り、全端末）、`owner`（`apps-*` と `mail-*` 読み取り、持ち歩くスマホだけ）。ntfy アプリはサーバー1つにユーザー1人なので、メールを受ける端末は `phone` の代わりに `owner` を登録する（2026-12-20 所有者合意） | メールの差出人・件名を読めるのを `owner` の端末に限る。端末ごとのユーザーは約10台では管理の手間に見合わない |
| D15 | リリースビルドは **Forgejo Actions**（自前の Runner）に統一する。コードの置き場所は GitHub のままにでき、Forgejo はミラーとして CI を受け持つ。Windows では debug ビルドまで。手元からの公開は非常用（2026-12-22 所有者合意） | リリース鍵とトークンを各 PC に置かずに済み、タグと配布物が必ず対応する。Forgejo のシークレットはユーザー単位で登録でき、アプリごとの登録が要らない |

### 外部前提：Android 開発者認証

- Google の開発者認証は 2026-09-30 にブラジル・インドネシア・シンガポール・タイで開始。日本を含む世界展開は 2027 年以降で、日付は未定（2026-12 時点）。
- 個人・ホビー向けの Limited distribution アカウントは本人確認不要、最大50台。10台なら収まる。
- 登録はパッケージ名と署名鍵の組。したがって **パッケージ名とリリース鍵は一度決めたら変えない**。
- ADB でのインストールは影響を受けない。
- 日本で施行される前に、Limited distribution への登録と端末側の手順を確認するタスクを立てる。

## 3. 全体構成

```
[CI / publish.sh] --APK--> [apppt] --通知--> [ntfy] --> 各端末の ntfy アプリ
                               ^                               | タップ
                               +---- 期限付き署名URLでDL <-----+

（Phase 3 以降）
[ハブアプリ] <--設定同期/端末登録--> [apppt の設定API]
     |
     +-- ContentProvider（signature 権限）--> [各自作アプリ（設定SDK組み込み）]
```

## 4. 不変条件（テストで守ること）

1. 同じ `package` + `versionCode` の再アップロードは 409 で拒否する。
2. 最新より小さい `versionCode` のアップロードは 409 で拒否する（Android は上書きダウングレード不可）。
3. ダウンロード URL の署名対象は `"dl\n{package}\n{versionCode}\n{exp}"`。どれか1つでも変えたら 403。
4. 署名が正しく期限切れなら 410。署名検証は期限判定より先に行う。
5. `SIGNING_KEY` を変えると、発行済みのダウンロード URL はすべて無効になる。
6. 秘密値（`SIGNING_KEY`、`UPLOAD_TOKEN`、`VIEW_TOKEN`、`NTFY_TOKEN`、ハブの端末トークン）はログ・レスポンス・通知本文に出さない。一覧ページのパスはログで `/v/***/` に伏せる。
7. トークンの比較は定数時間で行う（`subtle.ConstantTimeCompare` / `hmac.Equal`）。
8. APK の書き込みは「一時ディレクトリに書く → fsync → rename」で原子的に行う。中途半端な版が一覧に出てはならない。
9. 通知の失敗でアップロードを失敗させない（レスポンスの `notifyError` で知らせる）。
10. CI で、コミットメッセージなど外部由来の文字列を `run:` に直接展開しない（env 経由で渡す）。

## 5. Phase 1：配布（実装済み）

### 5.1 ファイル

| パス | 内容 |
|---|---|
| `main.go` | 配信サーバー本体（単一ファイル、標準ライブラリのみ） |
| `Dockerfile` | distroless nonroot（UID 65532）。`/data` は名前付きボリューム |
| `compose.yml` | apppt だけ。Traefik のラベル付き（ホスト名などは仮の値）。Traefik（host モード）からは専用ネットワーク `apppt-proxy` 経由で受け、外部ネットワーク `ntfy` にも参加する（D13） |
| `compose.local.yml` | ローカル確認用の override。Traefik を外し、テスト値で 127.0.0.1:18080 に公開する。ntfy は含めず、共有 ntfy のローカル版（`infra/ntfy/compose.local.yml`、127.0.0.1:18081）に送る |
| （`../infra/ntfy/`） | 共有の ntfy（このリポジトリの外。D13）。`server.yml` は認証必須（`deny-all`）、新規登録なし、キャッシュ 72 時間、添付機能なし。ユーザーの作り方と、旧構成（apppt の Compose 内の ntfy）からの移行手順はそこの README |
| `.env.example` | 設定値の雛形 |
| `publish.sh` | aapt2 で APK を読み取って公開。`APPPT_CERT_SHA256` で署名鍵を検査 |
| `ci/release.yml` | `v*` タグで動く Forgejo Actions のワークフロー。各アプリに同じものを置く。署名鍵を扱うので外部のアクション（`uses:`）は使わない |
| `ci/release.sh` | CI の本体：テスト → 署名付きビルド → `publish.sh`。各アプリの CI が apppt の `main` から取ってくる |
| `ci/runner/` | ビルド用イメージ（JDK 17・21、Android SDK）と Forgejo Runner の Compose |
| （`../infra/forgejo/`） | CI を受け持つ Forgejo（このリポジトリの外。D15） |
| `README.md` | 運用手順（セットアップ、ntfy ユーザー、端末の初期設定） |

### 5.2 API

| メソッド・パス | 認証 | 動作 |
|---|---|---|
| `POST /api/upload` | `Bearer UPLOAD_TOKEN` | multipart：`apk`（必須）、`package`、`versionCode`、`versionName`（必須）、`label`、`changelog`、`topics`（カンマ区切り）、`notify=false`。成功時は 201 で JSON を返す（`downloadUrl`、`sha256`、`notified`、`notifyError`、`pruned`） |
| `GET /dl/{pkg}/{code}?exp=&sig=` | 署名 URL | `Content-Type: application/vnd.android.package-archive`。ファイル名は `{pkg}-{versionName}-{code}.apk`。Range 対応 |
| `GET /v/{VIEW_TOKEN}/` | URL 内のトークン | 最新版一覧の HTML。リンクは開くたびに `PAGE_LINK_TTL` で新しく署名する |
| `GET /healthz` | なし | `ok` |

### 5.3 入力の検証

- `package`：`^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$`、255 バイト以内。
- `versionCode`：正の整数。
- `versionName`：1〜64 バイト。`label`：100 バイト以内。`changelog`：4000 バイト以内。
- `topics`：`^[-_A-Za-z0-9]{1,64}$` を 1〜20 個。
- APK：先頭が `PK\x03\x04`。サイズの上限は `MAX_UPLOAD_MB`。

### 5.4 保存形式

```
$DATA_DIR/apps/{package}/{versionCode}/app.apk
$DATA_DIR/apps/{package}/{versionCode}/meta.json
  { package, label, versionCode, versionName, changelog, sha256, size, uploadedAt }
```

`.` で始まるディレクトリは書き込み途中の一時領域なので、一覧の対象にしない。

### 5.5 設定（環境変数）

`PUBLIC_BASE_URL`、`SIGNING_KEY`（32 文字以上）、`UPLOAD_TOKEN` と `VIEW_TOKEN`（24 文字以上）は必須。
任意：`LISTEN`（:8080）、`DATA_DIR`（/data）、`NTFY_URL`、`NTFY_TOKEN`、`NTFY_DEFAULT_TOPIC`（apps-all）、`LINK_TTL`（72h）、`PAGE_LINK_TTL`（1h）、`KEEP_VERSIONS`（5、0 なら無制限）、`MAX_UPLOAD_MB`（300）。

### 5.6 ntfy の規約

- ntfy は Unbox と共有する（D13）。apppt が使うトピックは `apps-*` だけで、`mail-*` は Unbox のもの。ユーザーと権限は D14。
- トピック名は `apps-all`（全端末）と `apps-dev-{端末名}`（端末別）。権限は `apps-*` で一括付与する。
- 発行は JSON 形式（`POST {NTFY_URL}/`）。項目は `topic`、`title`、`message`、`click`（DL URL）、`tags: ["package"]`、`actions`（「ダウンロード」と「一覧」の view アクション）。
- 通知文の時刻表記は JST 固定。

### 5.7 検証状況と既知の制約

| 項目 | 状態 |
|---|---|
| Go のビルド、`go vet`、`gofmt` | 確認済み |
| アップロード・重複/降順の拒否・署名改ざん・期限切れ・Range・古い版の削除・一覧ページ・通知・秘密値の非出力 | `main_test.go`（`httptest`、ntfy は `httptest.Server`）で自動テスト済み。`go test -race` も通る |
| `publish.sh` | 本番の CI（Forgejo Actions）から公開できることを確認済み（2026-12-23）。Windows の Git Bash での手動公開は **未確認**（模擬環境でのみ確認） |
| Docker イメージのビルド、Compose での起動 | ローカル確認済み（Traefik を外した override で起動。名前付きボリュームに nonroot で書き込めること、`down`→`up` 後も版と ntfy ユーザーが残ることを確認。イメージは約 18 MB） |
| 本物の ntfy への通知 | ローカルの ntfy コンテナで確認済み（README の user/access/token 手順、`phone` での受信、権限外の発行・購読・匿名購読が 403） |
| 共有 ntfy（D13・D14） | ローカルで確認済み（2026-12-20）：旧構成のボリュームから `infra/ntfy/README.md` の移行手順で `ntfy-data` に複写し、ユーザー・トークン・キャッシュが引き継がれること、apppt が外部ネットワーク `ntfy` 経由で送れて `phone` と `owner` の両方で受信できること、`mail-*` を読めるのは `owner` だけ（他は 403）であること、`down -v` で `ntfy-data` が消えないこと。本番でも、端末で配布の通知を受信できることを確認（2026-12-23、所有者） |
| Traefik 経由（TLS）での公開、端末での受信 | 確認済み（2026-12-23、所有者） |
| 実機でのダウンロード、インストール、上書き更新 | 確認済み（2026-12-23、所有者。KkpNovelViewer の versionCode 1 → 2 を、アンインストールせず設定を残したまま更新） |
| リリース CI（D15） | 本番で確認済み（2026-12-23）。GitHub → Forgejo のミラー → Runner → リリース鍵で署名 → 公開 |

既知の制約：
- `package` と `versionCode` は送り手（`publish.sh` の aapt2）の申告をそのまま信用し、サーバー側では APK を解析していない。
- 削除やロールバックの API はない（手作業でディレクトリを消す）。
- 排他はプロセス内の mutex だけなので、単一インスタンスが前提。
- 期限切れページには一覧へのリンクを置かない（`VIEW_TOKEN` の漏えいを防ぐため。意図した仕様）。

### 5.8 Phase 1 の残タスク（この順で）

1. ~~`main_test.go` を追加：§4 の 1〜5 と 8、§5.3 の検証を `httptest` で網羅する。ntfy は `httptest.Server` で代用する。~~（完了。§4 の 6 と 9 も含む。7 の定数時間比較はテストで確かめられないので、コードで確認した）
2. ~~Docker イメージのビルドと `docker compose up` の確認。名前付きボリュームに nonroot で書き込めるかも確認する。~~（完了。ローカルで確認）
3. ~~本物の ntfy を使った結合確認。~~（完了。ローカルのコンテナと、本番の Traefik 配下で確認）
4. ~~実機で「通知 → DL → インストール → 上書き更新」を確認する。~~（完了。2026-12-23）
5. （任意）サーバー側で APK を検証する：AndroidManifest のバイナリ XML から package と versionCode を読み、申告と一致しなければ 400。依存を増やすなら D7 に従って理由を書く。

## 6. Phase 2：設定のインポート/エクスポート（Kotlin SDK）

### 6.1 ゴール

各自作アプリが依存を1行追加するだけで、次のことができる。
- 設定をデータクラスで宣言する。
- 端末内で保存する（DataStore）。
- SAF 経由でファイルに書き出し、読み込む。
- スキーマのバージョン移行を行う。

ハブアプリやサーバーがなくても単独で動くこと（D6）。

### 6.2 設定キーの種類

| 種類 | 同期 | エクスポート | 例 |
|---|---|---|---|
| `synced` | 全端末で同期する | 含める | 表示設定、フォントサイズ |
| `device` | しない | 含める（`scope: device` として。他端末へのインポート時は既定で無視） | 端末固有のパス、画面向き |
| `secret` | しない | **既定で含めない**。含めるときはパスフレーズで暗号化（後回しでよい） | API トークン |

### 6.3 ファイル形式（formatVersion 1）

**[docs/settings-format.md](docs/settings-format.md) が正本**（D12）。要点：

- トップレベルは `format: "apppt-settings"`、`formatVersion: 1`、`app`、`schemaVersion`、`exportedAt`、`exportedFrom`、`values: {synced, device}`。
- 拡張子は `.apppt.json`、MIME は `application/json`、UTF-8、1 MiB 以下。
- インポートは、壊れたファイル・別の形式・新しすぎる `formatVersion`・`app` の不一致・新しすぎる `schemaVersion`・移行処理の欠落のどれかなら、全体を拒否する。
- 拒否しなければキーごとにマージする。未知のキーと、型が合わないキーは、そのキーだけ無視して警告にする。

### 6.4 SDK の API

```kotlin
@Serializable
data class ViewerSettings(
    @Synced val fontSizeSp: Int = 16,
    @Synced val vertical: Boolean = true,
    @DeviceLocal val lastOpenedDir: String? = null,
    @Secret val apiToken: String? = null,
)

// アプリで1回だけ作り、シングルトンとして持つ（同じファイルに DataStore を2つ作れないため）
val settings = AppSettings.create(
    context,
    schemaVersion = 3,
    default = ViewerSettings(),
    migrations = listOf(
        Migration(1, 2) { values -> values.renameKey("fontSize", "fontSizeSp") },
        Migration(2, 3) { values -> values },
    ),
)

settings.flow                                      // Flow<ViewerSettings>
settings.update { it.copy(fontSizeSp = 18) }
settings.exportTo(uri)                             // SAF の Uri へ書き出す
settings.importFrom(uri, includeDevice = false)    // ImportResult
```

- **スコープの宣言**：プロパティごとに `@Synced` / `@DeviceLocal` / `@Secret` のどれか1つを必ず付ける。付け忘れや重複は `create` が例外にする（secret の付け忘れで書き出しに混ざるのを防ぐため）。アノテーションは kotlinx.serialization の `@SerialInfo` で、リフレクションなしに読める。キー名は `@SerialName` があればそれを使う。
- **保存**：DataStore（`datastore-core`）に、全スコープの値と `schemaVersion` を JSON で1ファイルに保存する（`files/datastore/apppt-settings.json`）。アプリを更新して `schemaVersion` が上がったら、起動時に移行処理を適用する。保存済みの値のうち型が合わないキーは既定値に戻し、ファイルが壊れていたら既定値で作り直す（アプリを落とさない）。
- **移行処理**：`Migration(n, n + 1) { values -> ... }`。`values` は1つのスコープの「キー → 値」の `JsonObject` で、スコープごとに別々に呼ばれる。版を飛ばす移行は書けない。
- **インポートの結果**：`ImportResult.Success(applied, warnings)` か `ImportResult.Rejected(reason, message)`。`reason` は `MALFORMED`、`NOT_SETTINGS_FILE`、`UNSUPPORTED_FORMAT_VERSION`、`APP_MISMATCH`、`SCHEMA_TOO_NEW`、`MIGRATION_MISSING`、`MIGRATION_FAILED`、`TOO_LARGE`。読み書きの I/O エラーは例外のまま投げる。
- **Context を使わない作り方**：`AppSettings.create(file, serializer, schemaVersion, default, appId, scope)`。アプリのユニットテスト（JVM）で設定の往復や移行を確かめるのに使う。この版では `exportTo(uri)` / `importFrom(uri)` の代わりに `exportJson()` / `importJson(text)` を使う。
- **アプリ ID**：既定は `context.packageName`。`applicationIdSuffix`（`.debug` など）を使うアプリは、`appId` に元のパッケージ名を渡して、ビルドの種類が違っても同じファイルを読めるようにする。
- **端末名**（`exportedFrom`）：`Settings.Global.DEVICE_NAME`、なければ `Build.MODEL`。
- **secret の扱い**：書き出さない（パスフレーズでの暗号化は後回し）。端末内の保存は平文なので、Android の自動バックアップを使うアプリは `files/datastore/apppt-settings.json` をバックアップの対象から外す。

### 6.4.1 ファイル

| パス | 内容 |
|---|---|
| `android/` | Gradle プロジェクト（composite build の参照先）。Gradle 9.7.1、Kotlin 2.2.10 |
| `android/settings/` | 設定 SDK（`net.hasumi.apppt:settings`）。組み込み手順は `android/settings/README.md` |

SDK は **AGP を使わない Kotlin/JVM ライブラリ** にし、Android の API（`Context`、`Uri` など）は `android.jar` をコンパイル時だけ参照して使う。
Android ライブラリ（AGP）にすると、composite build で参照するアプリと AGP の版が少しでも違うだけで
「Using multiple versions of the Android Gradle plugin in the same build is not allowed」でビルドが失敗し、全アプリの AGP を apppt と同じ版に揃え続ける必要があるため（2026-12-20 に KkpNovelViewer の組み込みで確認）。
Kotlin の版は揃えなくてよい（アプリ側は 2.1 以上）。代わりに Android lint は SDK にかからない。

`android.jar` は `android/local.properties` の `sdk.dir` か `ANDROID_HOME` から探す（platforms;android-35 が要る）。

依存（§6.4 で指定済みのもの）：`kotlinx-serialization-json` 1.9.0、`androidx.datastore:datastore-core` 1.1.7、`kotlinx-coroutines-core` 1.10.2。テストだけで使う依存：JUnit 4.13.2、`kotlinx-coroutines-test` 1.10.2。

各アプリからの参照：

```kotlin
// settings.gradle.kts
includeBuild("../apppt/android")
// app/build.gradle.kts
dependencies { implementation("net.hasumi.apppt:settings") }
```

### 6.5 完了条件

- ~~SDK のユニットテスト：書き出しと読み込みの往復、移行、`app` の不一致、新しすぎるスキーマ、未知のキー、secret が除外されること。~~（完了。`android/settings/src/test` に 43 件。DataStore を一時ファイルで動かし、端末間の移し替えも JVM 上で確認）
- ~~既存の自作アプリ1つに組み込み、別の端末へ設定を移せることを確認する。~~（完了。KkpNovelViewer に組み込み、実機2台で設定の移し替えを確認。2026-12-23）

## 7. Phase 3：設定同期（設定 API ＋ハブアプリ）

### 7.1 サーバー（apppt に追加）

- 保存先を SQLite に移す（APK 本体はファイルのまま）。純 Go のドライバ（例：`modernc.org/sqlite`）の追加を想定。D7 に従い理由を記録する。
- テーブル案：
  - `devices(id, name, token_hash, created_at, last_seen_at, revoked_at)`
  - `enroll_codes(code_hash, expires_at, used_at)`
  - `settings(app, scope, device_id NULL, key, value_json, rev, updated_at, updated_by)`
  - `rev` はサーバー全体で単調に増やす。
- API 案：

| メソッド・パス | 認証 | 内容 |
|---|---|---|
| `POST /api/admin/enroll-codes` | 管理（`UPLOAD_TOKEN` とは別の管理トークン） | 10分間有効の登録コードを発行。QR は管理ページに表示する |
| `POST /api/devices/enroll` | 登録コード | `{code, name}` を受けて端末トークンを返す（1回だけ表示。サーバーにはハッシュで保存） |
| `GET /api/sync?since={rev}` | 端末トークン | 全アプリについて `since` より新しい synced 値と、自端末向けの device 値を返す |
| `POST /api/sync` | 端末トークン | キー単位の変更を `{app, scope, key, value, baseRev}` の配列で送る。`baseRev` が古いキーは衝突として返す。それ以外は反映して新しい `rev` を返す |
| `GET /api/releases` | 端末トークン | 各アプリの最新 versionCode と、新しく署名した DL URL（ハブのバージョン比較用） |
| `GET /admin/` | 管理 | 端末一覧（最終同期、ハブが報告したインストール済みバージョン）、登録コードの発行、端末の失効 |

- 競合の扱いは **キー単位の後勝ち**。衝突として返したキーは、ハブがサーバーの値を採用し、ローカルの変更は捨てたことを記録する。個人利用なので UI での解決は作らない。
- secret はサーバーに送らない。

### 7.2 ハブアプリ

- 端末登録：QR を読み取り、`/api/devices/enroll` で端末トークンを得て、Android Keystore で暗号化して保存する。
- 同期：アプリ起動時、定期実行（WorkManager、目安15分以上）、ContentProvider への書き込み時に `/api/sync` を呼ぶ。
- ContentProvider：
  - authority は `{ハブのパッケージ名}.settings`。
  - URI は `content://{authority}/apps/{appId}`。読み取りは JSON の Bundle（`call()`）で、書き込みも `call()` で行う。
  - 変更は `ContentResolver.notifyChange` で各アプリに通知する。
- 権限：`{ハブのパッケージ名}.permission.SETTINGS`（`protectionLevel="signature"`）。
  - **SDK 側のマニフェストにも同じ `<permission>` を宣言する**。どのアプリが先に入っても権限が成立するようにするため（同じ鍵なので重複宣言できる）。
- 版の表示：自作アプリのパッケージ名を `<queries>` に列挙し、インストール済みと最新の versionCode を並べる。古いものには DL リンクを出す（インストールは手動。D1）。
- ハブ自身も apppt で配布する。

### 7.3 SDK のハブ連携

- ハブがあれば、ContentProvider を読み書きの正本にし、DataStore はキャッシュとして使う。
- ハブがない、または権限がなければ、ローカルだけで動く（Phase 2 と同じ挙動）。
- `device` と `secret` は常にローカルに置く。

### 7.4 完了条件

- 2台の端末で、片方の synced 設定の変更が、もう片方に次の同期で反映される。
- 端末を失効すると、その端末トークンでの同期が 401 になる。
- ハブを入れていない端末でも、SDK を組み込んだアプリが通常どおり動く。

## 8. 未決事項（実装前に所有者へ確認する）

1. ~~自作アプリのパッケージ名の接頭辞と、ハブアプリのパッケージ名~~ → D9（2026-12-20 決定）。既存の自作アプリのパッケージ名は変えない。
2. ~~minSdk~~ → D10（26）。
3. Windows 用の自作アプリ（Rust 製など）も設定同期の対象にするか：**未定**。形式だけは言語に依存しない仕様として独立させた（D12）。対象にするなら Rust のクライアントを別に作る。
4. ~~端末ごとに ntfy の購読ユーザーを分けるか~~ → D14（分けない。役割ごとに `phone` と `owner`）。
5. 設定 API を apppt に同居させるか、別サービスにするか（現案は同居）。
6. ~~設定 SDK の配布方法~~ → D11（このリポジトリ＋composite build）。

## 9. 開発の進め方（エージェント向け）

- 1タスクずつ進め、完了したら §5.8 / §6.5 / §7.4 のチェックを更新する。
- Go：`gofmt -l .` が空、`go vet ./...` が通る、`go test ./...` が通ることを完了条件にする。
- Android（`android/`）：`./gradlew build`（ユニットテストを含む）が通ることを完了条件にする。Android SDK の場所は `android/local.properties` の `sdk.dir` か `ANDROID_HOME` で渡す（`local.properties` はコミットしない）。
- ローカルでの起動例：

  ```sh
  DATA_DIR=/tmp/apppt LISTEN=127.0.0.1:8088 PUBLIC_BASE_URL=http://127.0.0.1:8088 \
  SIGNING_KEY=$(head -c32 /dev/urandom | base64) \
  UPLOAD_TOKEN=uploadtoken-0123456789abcdef VIEW_TOKEN=viewtoken-0123456789abcdefgh \
  go run .
  ```

- 秘密値を含む `.env`、keystore（`*.jks`、`*.keystore`）はコミットしない（`.gitignore` に入れる）。
- 新しい依存の追加、決定事項（§2）の変更、ファイル形式（`docs/settings-format.md`）の破壊的変更は、所有者に確認してから行う。
- コメントとドキュメントは日本語、識別子は英語。

### 変更履歴

- 2026-12-20：初版。Phase 1 の実装（apppt、ntfy、publish.sh、CI の例）に合わせて作成。
- 2026-12-20：§5.8-1 完了。`main_test.go` を追加し、テストのために `main.go` のサーバー組み立てを `newServer` / `routes` に切り出した（挙動の変更なし）。
- 2026-12-20：§4-8 に合わせ、`meta.json` の fsync と、rename 前後のディレクトリの fsync を追加。§5.8-2 をローカルで確認し、§5.8-3 のうちローカルの ntfy での確認を済ませた。
- 2026-12-20：ローカル確認用の `compose.local.yml` を追加。
- 2026-12-20：名称を apppt に統一（旧称 appdist）。Go モジュール名、バイナリ名、Compose のサービス名とボリューム名、Traefik のルーター名、`publish.sh` と CI の環境変数（`APPDIST_*` → `APPPT_*`）、§6.3 の形式名（`apppt-settings`）と拡張子（`.apppt.json`）を変更。§6.3 は未実装のため既存ファイルへの影響はない。
- 2026-12-20：§8 の 1・2・6 を所有者が決定し D9〜D11 とした。3 は未定のまま、形式を `docs/settings-format.md` に独立させた（D12）。§6.4 を確定版の API に書き直した。スコープの宣言は、明示的なキー定義ではなくアノテーション（`@SerialInfo`）を選んだ。データクラスの宣言とスコープが1か所にまとまり、`@SerialInfo` ならリフレクションも追加の依存も要らないため。
- 2026-12-20：Phase 2 の設定 SDK を `android/settings` に実装し、ユニットテストの完了条件（§6.5 の1つ目）を満たした。残りは実アプリへの組み込み。
- 2026-12-20：設定 SDK を Android ライブラリから Kotlin/JVM ライブラリに変えた（composite build で AGP の版が衝突するため。§6.4.1）。Context を使わない `AppSettings.create(file, ...)` を公開した。KkpNovelViewer に組み込んだ。
- 2026-12-20：ntfy を Unbox と共有する独立した基盤にした（D13）。`compose.yml` から ntfy を外し、外部ネットワーク `ntfy` に参加するだけにした。`ntfy/server.yml` は `../infra/ntfy/` に移した。`compose.local.yml` からも ntfy を外した（ローカルでも本番と同じく共有 ntfy に送る形で確かめるため）。§8 の 4 を所有者が決定し D14 とした（ユーザーは役割ごとに `publisher`・`unbox`・`phone`・`owner`）。
- 2026-12-22：`compose.yml` が外部ネットワーク `traefik` を前提にしていたのをやめた。本番の Traefik は `network_mode: host` で、ホストからコンテナの IP に直接つなぐため共有ネットワークは要らない。apppt 専用のネットワーク `apppt-proxy` を作り、`traefik.docker.network` でそれを指定する（infra/ntfy、Unbox と同じ形）。certresolver 名の例を本番に合わせ `myresolver` にした。
- 2026-12-22：Windows でのビルドと公開の手順 `docs/build-windows.md` を追加。`publish.sh` を Windows の Git Bash に対応させ（`aapt2.exe`、`apksigner.jar`、CRLF、パスの変換、日本語の値をファイル経由で渡す）、`.gitattributes` で改行を LF に固定した。Windows の実機では **未確認**。
- 2026-12-22：リリースビルドを Forgejo Actions に統一（D15）。`ci/release.yml` を作り直し、`ci/release.sh`、`ci/runner/`、`docs/release-ci.md` を追加した。`docs/build-windows.md` は debug ビルドまでを主とし、手動公開は非常用にした。KkpNovelViewer の release をリリース鍵の署名に切り替えた（D4）。
- 2026-12-23：本番の環境と実機で、CI からの公開、通知、インストール、上書き更新、2台の間の設定の移し替えを所有者が確認した。Phase 1（任意の §5.8-5 を除く）と Phase 2 は完了。
