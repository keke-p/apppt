# Forgejo Actions でリリースする

リリースビルドは CI に統一する（SPEC D15）。普段の作業はこれだけ。

1. `app/build.gradle.kts` の `versionCode` を上げ、`versionName` も更新してコミットし、push する。
2. タグを付けて push する。

```sh
git tag v0.2.0 && git push origin v0.2.0
```

テスト → リリース鍵で署名してビルド → apppt へ公開 → ntfy で通知、まで自動で進む。
変更点には、前のタグからのコミット件名が入る。

```
GitHub（push 先）──ミラー──▶ Forgejo ──▶ Runner ──APK──▶ apppt ──▶ ntfy ──▶ 端末
```

コードの置き場所は GitHub のままでよい。Forgejo はミラーとして取り込み、CI だけを受け持つ。
他の開発者のリポジトリを改造したアプリなど、Forgejo に直接 push したいものは、ミラーの代わりに[普通のリポジトリを作る](#5-forgejo-に直接-push-する他の開発者のアプリを改造したときなど)。

## 1. Runner を動かす（1回だけ）

Forgejo がまだ無ければ、先に `~/git/infra/forgejo/` で立てる（手順はそこの README）。

Forgejo と apppt の両方に HTTPS で届き、メモリに 4 GB ほど余裕がある Docker ホストで動かす。

1. Forgejo のユーザー設定 → Actions → Runners で Runner を作り、表示される UUID とトークンを控える。
   **ユーザーの** Runner として作る（サイト全体で共有しない）。Runner は Docker ソケットを使うため、動かしたワークフローはホストの root 権限を持つのと同じになる。
2. ビルド用イメージを作り、Runner を起動する。

```sh
git clone https://github.com/keke-p/apppt.git && cd apppt/ci/runner
docker build -t apppt-android-ci:latest .
cp config.example.yml config.yml && nano config.yml          # url / uuid / token を埋める
sudo chown 1000 config.yml && sudo chmod 600 config.yml      # Runner は UID 1000 で読む
echo "DOCKER_GID=$(stat -c %g /var/run/docker.sock)" > .env
docker compose up -d && docker compose logs -f
```

### Forgejo や apppt に接続できないとき

Runner を Traefik と同じホストで動かすと、ルーターによっては、自宅の中から自宅のグローバル IP に届かない。
そのときは、ホスト名がホスト自身を指すようにする。Runner と、Runner が作るジョブのコンテナの両方に要る。

- `compose.yml` の `extra_hosts` のコメントを外し、ホスト名を書き換える（Runner 用）。
- `config.yml` の `options` のコメントを外し、ホスト名を書き換える（ジョブ用）。

その後、`docker compose up -d --force-recreate` で作り直す。

アプリの `compileSdk`、NDK、CMake の版を上げたときは、`Dockerfile` の `platforms;...`、`ndk;...`、`cmake;...` を合わせてイメージを作り直す。
Runner を動かしているホストで次を実行する。次のジョブから新しいイメージが使われるので、Runner の再起動は要らない。

```sh
cd apppt && git pull
docker build -t apppt-android-ci:latest ci/runner
```

## 2. シークレットを登録する（1回だけ）

Forgejo の **ユーザー設定** → Actions → Secrets に登録すると、自分の全リポジトリで使える。アプリごとの登録は要らない。

| 名前 | 値 |
|---|---|
| `RELEASE_KEYSTORE_B64` | `release.jks` を base64 にしたもの（下のコマンド） |
| `RELEASE_STORE_PASSWORD` | キーストアのパスワード |
| `RELEASE_KEY_ALIAS` | 鍵の別名（例：`release`） |
| `RELEASE_KEY_PASSWORD` | 鍵のパスワード。普通は `RELEASE_STORE_PASSWORD` と同じ |
| `APPPT_URL` | 例：`https://apps.example.net` |
| `APPPT_UPLOAD_TOKEN` | サーバーの `.env` の `UPLOAD_TOKEN` |
| `APPPT_CERT_SHA256` | リリース鍵の証明書の指紋（`AA:BB:...`） |

```powershell
# Windows：base64 をクリップボードに入れる（登録したらクリップボードの履歴も消す）
[Convert]::ToBase64String([IO.File]::ReadAllBytes("$HOME\keys\release.jks")) | Set-Clipboard
# 指紋
& "$env:JAVA_HOME\bin\keytool" -list -v -keystore "$HOME\keys\release.jks" -alias release | Select-String 'SHA256:'
```

```sh
# Linux
base64 -w0 release.jks
keytool -list -v -keystore release.jks -alias release | grep 'SHA256:'
```

シークレットは登録後に読み出せない。`release.jks` とパスワードは、必ず別の場所にもバックアップしておく。

## 3. アプリに CI を入れる（アプリごとに1回）

- `app/build.gradle.kts` に [README の「アプリ側の準備」](../README.md#アプリ側の準備各リポジトリ)の `signingConfigs` を入れる。
- `ci/release.yml` を、アプリの `.forgejo/workflows/release.yml` にコピーする。中身は変えなくてよい。

`apppt` を GitHub 以外から取るときは、Forgejo のユーザー設定 → Actions → Variables の `APPPT_REPO` に URL を入れる。

## 4. Forgejo にミラーを作る（アプリごとに1回）

Forgejo に直接 push するアプリでは、この手順の代わりに手順 5 を行う。

1. 「＋」→ 移行（New migration）→ GitHub で、アプリのリポジトリの URL を入れ、**「ミラーにする」** を選ぶ。
2. リポジトリの設定 → ユニットで **Actions を有効にする**。ミラーでは初めは無効になっている。

タグを push してから CI が始まるまで、最大でミラーの間隔（`infra/forgejo` の設定では 10 分）だけ待つ。すぐ始めたいときは、設定の「今すぐ同期」を押す。

Actions を有効にする前に取り込まれたタグでは CI は動かない。そのときは Actions の画面から `release` を手動で実行する。
手動実行では、`topics` に `apps-dev-pixel7` などを入れると、特定の端末にだけ通知できる。

## 5. Forgejo に直接 push する（他の開発者のアプリを改造したときなど）

ミラーは使わない。ワークフローもシークレットも、手順 2・3 のものがそのまま使える。

1. Forgejo の「＋」→ 新しいリポジトリで、**空の**非公開リポジトリを作る（README などは追加しない）。Actions は初めから有効になっている。
2. Forgejo のユーザー設定 → アプリケーションで、リポジトリの読み書き（`write:repository`）ができるアクセストークンを作る。push のとき、パスワードの代わりに使う。
3. 手元のクローンで、元のリポジトリを `upstream`、Forgejo を `origin` にして push する。

```sh
git remote rename origin upstream
git config remote.upstream.tagOpt --no-tags         # 元の開発者のタグを取り込まない
git remote set-url --push upstream DISABLED         # 元のリポジトリに誤って push しない
git remote add origin https://<Forgejo のホスト名>/<ユーザー名>/<リポジトリ名>.git
git push -u origin HEAD
```

リリースは、版を上げてコミットした後に次を実行する。待ち時間なしで CI が始まる。

```sh
git push origin HEAD
git tag v1.2.3-kkp.1 && git push origin v1.2.3-kkp.1
```

- **タグ名**：`v<元の版>-kkp.<番号>` のようにして、元の開発者のタグと重ならないようにする。`v` で始まれば CI は動く。
- **`git push --tags` と `--mirror` は使わない**。元の開発者のタグまで送られ、`.forgejo/workflows/` が無い版では、元の `.github/workflows/` が動こうとする。
- **変更点**：前のタグが無い最初のリリースと、元の更新を取り込んだリリースでは、元の開発者のコミット件名も載る（全体で最大 20 件）。
- **元の更新の取り込み**：`git fetch upstream` の後に `git merge upstream/<ブランチ名>` とする。`versionCode` は、前に配布した版より大きくする。
- **取り込む前に差分を見る**。ビルドのスクリプトは、リリース鍵を読める状態の CI で動く。特に `*.gradle*`、`gradle/`、`buildSrc/`、CMake や Meson のスクリプト、依存の追加に注意する。
- **元のアプリとの共存**：`applicationId` が同じだと、配布元の署名が違うので、元のアプリの上には入らない。両方を入れたいときは `applicationId` を変える。
- **サブモジュール**：`release.yml` はサブモジュールを取得しない。使っているアプリでは、チェックアウトの後に `git submodule update --init --recursive --depth 1` を足す。
- **バックアップ**：Forgejo が唯一の置き場所になる。`infra/forgejo` の README の手順でバックアップを取る。

## うまくいかないとき

| 症状 | 原因と対処 |
|---|---|
| CI が始まらない | ミラーが同期済みか（ミラーの場合）、Actions が有効か、タグが `v` で始まるかを確認する |
| 「待機中」のまま進まない | Runner が動いていないか、ラベル `android` が無い。`docker compose logs` を見る |
| `error: secret ... is not set` | その名前のシークレットが未登録（手順 2） |
| `this versionCode already exists` | `versionCode` を上げ忘れている。上げてコミットし、新しいタグを付ける |
| `APK is not signed with the release key` | `APPPT_CERT_SHA256` と署名した鍵が違う。ログに出る2つの指紋を、手元の `release.jks` の指紋と比べる。`APK certificate` が手元と同じなら `APPPT_CERT_SHA256` を直し、違うなら `RELEASE_KEYSTORE_B64` に別の鍵が入っている |
| `APPPT_CERT_SHA256 is not a SHA-256 fingerprint` | 指紋が途中で切れているか、SHA-1 など別の値を貼っている |
| `Failed to find target with hash string 'android-NN'` | ビルド用イメージにその SDK が無い（手順 1 の最後） |
| `NDK not configured`、`CMake ... was not found` | アプリの `ndkVersion` や CMake の版が、ビルド用イメージの版と違う（手順 1 の最後） |

CI が使えないときは、[Windows から手で公開する](build-windows.md#ci-が使えないときに手で公開する)。
