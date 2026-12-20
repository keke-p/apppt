# apppt — 個人用 Android アプリ配布サーバー

自作アプリの APK を置き、ntfy で端末に「新しい版が出た」と通知する。
端末は通知をタップしてブラウザでダウンロードし、手動でインストールする。

```
CI / publish.sh ──APK──▶ apppt ──通知──▶ ntfy ──▶ 各端末の ntfy アプリ
                           ▲                              │ タップ
                           └──── 期限付き署名URLでDL ◀─────┘
```

| ファイル | 役割 |
|---|---|
| `main.go` | 配信サーバー（Go 標準ライブラリのみ） |
| `Dockerfile` / `compose.yml` | apppt + ntfy を既存 Traefik の配下で動かす |
| `compose.local.yml` | Traefik なしで手元で動かす確認用（使い方はファイル先頭のコメント） |
| `ntfy/server.yml` | ntfy 設定（認証必須・新規登録なし） |
| `.env.example` | 秘密値と各種設定 |
| `publish.sh` | APK を読んで公開＋通知（手元でも CI でも） |
| `ci/release.yml` | タグ push で ビルド→署名→公開 する Actions 例 |
| `android/settings/` | 自作アプリに組み込む設定 SDK（設定の保存・書き出し・取り込み）。[README](android/settings/README.md) |
| `docs/settings-format.md` | 設定ファイル（`.apppt.json`）の形式 |

## エンドポイント

| パス | 用途 |
|---|---|
| `POST /api/upload` | `Authorization: Bearer <UPLOAD_TOKEN>`。multipart で `apk`, `package`, `versionCode`, `versionName`, 任意で `label`, `changelog`, `topics`, `notify=false` |
| `GET /dl/{pkg}/{versionCode}?exp=&sig=` | HMAC-SHA256 の期限付き署名 URL。改ざん→403、期限切れ→410 |
| `GET /v/{VIEW_TOKEN}/` | 最新版一覧。開くたびに `PAGE_LINK_TTL` 有効のリンクを発行 |
| `GET /healthz` | ヘルスチェック |

保存先は `/data/apps/{package}/{versionCode}/{app.apk, meta.json}`。
同じ versionCode の再アップロードと、最新より小さい versionCode は 409 で拒否する（端末側で上書きインストールできないため）。
古い版は `KEEP_VERSIONS` 件を超えたら自動削除。

## セットアップ

### 1. サーバー

```sh
cp .env.example .env      # 秘密値を埋める（NTFY_TOKEN は手順 2 の後で）
# compose.yml のホスト名・Traefik のネットワーク名・certresolver 名を環境に合わせる
# ntfy/server.yml の base-url も合わせる
docker compose up -d --build
```

### 2. ntfy のユーザーとトピック権限

トピック名は `apps-all`（全端末）と `apps-dev-<端末名>`（端末別）に統一する。`apps-*` で一括で権限を付けられる。

```sh
# 発行用（apppt が使う）
docker compose exec ntfy ntfy user add publisher          # パスワードを聞かれる
docker compose exec ntfy ntfy access publisher 'apps-*' write-only
docker compose exec ntfy ntfy token add publisher         # 出てきた tk_... を .env の NTFY_TOKEN に
# 購読用（端末が使う）
docker compose exec ntfy ntfy user add phone
docker compose exec ntfy ntfy access phone 'apps-*' read-only

docker compose up -d       # NTFY_TOKEN を反映
```

端末ごとに購読ユーザーを分けたい場合は `phone-pixel7` などを作り、`apps-all` と自分の `apps-dev-pixel7` だけ read-only にする。

### 3. 端末（1台ずつ、最初の1回だけ）

1. ntfy アプリを入れる（F-Droid 版か Play 版）。
2. 設定 → ユーザー管理 で `https://ntfy.example.net` に `phone` ユーザーを登録。
3. 「＋」→「別のサーバーを使用」で `apps-all` と `apps-dev-<この端末>` を購読。
4. ntfy をバッテリー最適化の対象外にする（自前サーバーは常時接続で受信するため）。
5. ブラウザで `https://apps.example.net/v/<VIEW_TOKEN>/` を開いてブックマーク／ホーム画面に追加。
6. 最初の APK を開いたときに、そのブラウザに「提供元不明のアプリのインストール」を許可。

## アプリ側の準備（各リポジトリ）

全アプリを **同じリリース鍵** で署名する（後で設定同期の signature 権限にも使う）。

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

`publish.sh` を各リポジトリの `ci/` にコピーし、`ci/release.yml` を `.github/workflows/`（Forgejo は `.forgejo/workflows/`）に置く。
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
