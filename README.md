# apppt — 個人用 Android アプリ配布サーバー

自作アプリの APK を置き、ntfy で端末に「新しい版が出た」と通知する。
端末は通知をタップしてブラウザでダウンロードし、手動でインストールする。

```
CI / publish.sh ──APK──▶ apppt ──通知──▶ ntfy ──▶ 各端末の ntfy アプリ
                           ▲                              │ タップ
                           └──── 期限付き署名URLでDL ◀─────┘
```

ntfy は Unbox（個人用 Web メール）と共有する独立した基盤で、このリポジトリの外（`~/git/infra/ntfy/`）にある（SPEC D13）。
apppt は外部ネットワーク `ntfy` に参加して `http://ntfy:80` に送るだけ。

| ファイル | 役割 |
|---|---|
| `main.go` | 配信サーバー（Go 標準ライブラリのみ） |
| `sync.go` | 設定同期の API と端末の管理画面（`ADMIN_TOKEN` を設定したときだけ有効） |
| `Dockerfile` / `compose.yml` | apppt を既存 Traefik の配下で動かす。外部ネットワーク `ntfy` で共有の ntfy に送る |
| `compose.local.yml` | Traefik なしで手元で動かす確認用（使い方はファイル先頭のコメント）。共有 ntfy のローカル版に送る |
| （`~/git/infra/ntfy/`） | 共有の ntfy（compose.yml、server.yml、README）。認証必須・新規登録なし・キャッシュ 72 時間 |
| `.env.example` | 秘密値と各種設定 |
| `publish.sh` | APK を読んで公開＋通知（手元でも CI でも） |
| `ci/release.yml` / `ci/release.sh` | タグ push で テスト→ビルド→署名→公開 する Forgejo Actions のワークフローと、その本体 |
| `ci/runner/` | リリースビルド用のイメージと Forgejo Runner の Compose |
| `docs/release-ci.md` | CI の準備とリリースのしかた |
| `hub/` | ハブアプリ（端末間の設定同期と、版の一覧）。`.forgejo/workflows/release-hub.yml` でリリースする |
| `docs/sync.md` | 設定同期の始め方（サーバー、ハブ、端末の登録） |
| `docs/prompts.md` | ほかのアプリのリポジトリで LLM に渡すプロンプト（組み込み、署名と CI だけの組み込み、リリース） |
| `docs/build-windows.md` | Windows の開発環境と、CI が使えないときの手動公開 |
| `android/settings/` | 自作アプリに組み込む設定 SDK（設定の保存・書き出し・取り込み）。[README](android/settings/README.md) |
| `docs/settings-format.md` | 設定ファイル（`.apppt.json`）の形式 |

## エンドポイント

| パス | 用途 |
|---|---|
| `POST /api/upload` | `Authorization: Bearer <UPLOAD_TOKEN>`。multipart で `apk`, `package`, `versionCode`, `versionName`, 任意で `label`, `changelog`, `topics`, `notify=false` |
| `GET /dl/{pkg}/{versionCode}?exp=&sig=` | HMAC-SHA256 の期限付き署名 URL。改ざん→403、期限切れ→410 |
| `GET /v/{VIEW_TOKEN}/` | 最新版一覧。開くたびに `PAGE_LINK_TTL` 有効のリンクを発行 |
| `GET /admin/` | 端末の管理（Basic 認証。パスワードが `ADMIN_TOKEN`）。登録番号の発行、失効 |
| `POST /api/devices/enroll`、`POST /api/sync`、`GET /api/releases` | ハブアプリ用（SPEC §7.2） |
| `GET /healthz` | ヘルスチェック |

保存先は `/data/apps/{package}/{versionCode}/{app.apk, meta.json}`。
同じ versionCode の再アップロードと、最新より小さい versionCode は 409 で拒否する（端末側で上書きインストールできないため）。
古い版は `KEEP_VERSIONS` 件を超えたら自動削除。

## セットアップ

### 1. 共有の ntfy

先に `~/git/infra/ntfy/` の ntfy を起動しておく（手順はそこの README の「1. 初めて立てる場合」）。外部ネットワーク `ntfy` もそこで作る。

**旧構成（この Compose の中に ntfy があった版）から更新する場合** は、`git pull` の前に `~/git/infra/ntfy/README.md` の
「2. apppt の Compose からの移行」に従う。ntfy のユーザーとトークンは旧ボリューム（`apppt_ntfy-data`）にあるので、
移行が終わるまで **`docker compose down -v` をしない**（ユーザー・トークン・APK がすべて消える）。

### 2. ntfy のユーザーとトピック権限

トピック名は `apps-all`（全端末）と `apps-dev-<端末名>`（端末別）に統一する。`apps-*` で一括で権限を付けられる。
ユーザーは役割ごとに分け、端末ごとには分けない（SPEC D14）。作り方は `~/git/infra/ntfy/README.md` の「3. ユーザーとトピック権限」。

| ユーザー | 権限 | 使う場所 |
|---|---|---|
| `publisher` | `apps-*` 書き込みのみ | apppt（トークンを `.env` の `NTFY_TOKEN` に） |
| `phone` | `apps-*` 読み取りのみ | 全端末（`owner` の端末を除く） |
| `unbox` | `mail-*` 書き込みのみ | Unbox（Unbox 用のトークン） |
| `owner` | `apps-*` と `mail-*` 読み取りのみ | 持ち歩くスマホだけ |

ntfy アプリはサーバー1つにユーザーを1人しか登録できないので、メールも受ける端末は `phone` の代わりに `owner` を登録する。
`owner` は `apps-*` も読めるので、配布の通知はその端末にも届く。

### 3. サーバー

```sh
cp .env.example .env      # 秘密値を埋める。NTFY_TOKEN は手順 2 の publisher のトークン
# compose.yml のホスト名・エントリポイント名・certresolver 名を手元の Traefik に合わせる
docker compose up -d --build
```

### 4. 端末（1台ずつ、最初の1回だけ）

1. ntfy アプリを入れる（F-Droid 版か Play 版）。
2. 設定 → ユーザー管理 で `https://ntfy.example.net` に `phone` ユーザーを登録（持ち歩くスマホは `owner`。手順 2 の表）。
3. 「＋」→「別のサーバーを使用」で `apps-all` と `apps-dev-<この端末>` を購読。
4. ntfy をバッテリー最適化の対象外にする（自前サーバーは常時接続で受信するため）。
5. ブラウザで `https://apps.example.net/v/<VIEW_TOKEN>/` を開いてブックマーク／ホーム画面に追加。
6. 最初の APK を開いたときに、そのブラウザに「提供元不明のアプリのインストール」を許可。

## アプリ側の準備（各リポジトリ）

全アプリを **同じリリース鍵** で署名する（後で設定同期の signature 権限にも使う）。
リリースビルドは Forgejo Actions で行う（準備と使い方は [docs/release-ci.md](docs/release-ci.md)）。Windows の開発環境は [docs/build-windows.md](docs/build-windows.md)。

`app/build.gradle.kts`:

```kotlin
android {
    signingConfigs {
        create("release") {
            storeFile = System.getenv("RELEASE_STORE_FILE")?.let { file(it) }
            storePassword = System.getenv("RELEASE_STORE_PASSWORD")
            keyAlias = System.getenv("RELEASE_KEY_ALIAS")
            keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
        }
    }
    buildTypes {
        release { signingConfig = signingConfigs.getByName("release") }
    }
}
```

`ci/release.yml` を各リポジトリの `.forgejo/workflows/release.yml` にコピーする。処理の本体は `ci/release.sh` と `publish.sh` で、CI が apppt リポジトリから取ってくる。
`versionCode` はリリースごとに必ず上げる。

`APPPT_CERT_SHA256` には次で得た値を入れておくと、debug 鍵で署名した APK の誤配布をスクリプトが止める:

```sh
keytool -list -v -keystore release.jks -alias <alias> | grep 'SHA256:'
```

## 運用

```sh
# 手元から公開（全端末へ通知）
APPPT_URL=https://apps.example.net APPPT_UPLOAD_TOKEN=... \
  ./publish.sh app-release.apk "- ルビ表示を修正"

# 特定の端末だけ（テスト配布）
./publish.sh app-release.apk "検証版" apps-dev-pixel7

# 通知せずに置くだけ（一覧ページには出る）
APPPT_NOTIFY=false ./publish.sh app-release.apk
```

CI では `v1.4.0` のようなタグを push するだけ。端末別に送りたいときは workflow_dispatch の `topics` に指定する。

## セキュリティメモ

- **リリース鍵** を失うと全アプリが更新不能になる。オフラインに2か所以上バックアップする。
- `SIGNING_KEY` を変えると、発行済みのダウンロードリンクはすべて無効になる（漏えい時の一括失効に使える）。
- `VIEW_TOKEN` は一覧ページの鍵。漏れたら変更して、各端末のブックマークを差し替える。
- アップロード API は、CI をセルフホストランナーで回すなら `compose.yml` のコメントにある IP 制限を有効にする。
- アクセスログでは一覧ページのパスを `/v/***/` に伏せている。Traefik 側のアクセスログには残るので、必要なら同様に除外する。
