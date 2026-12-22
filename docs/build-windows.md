# Windows で自作アプリを開発する

Windows では debug ビルドまでを行う。リリースは、タグを push すると CI がビルドして公開する（[release-ci.md](release-ci.md)）。
そのため、普段の PC にリリース鍵やトークンを置く必要はない。

## 1. 必要なものを入れる（PowerShell）

```powershell
winget install Git.Git
winget install Google.AndroidStudio
winget install EclipseAdoptium.Temurin.17.JDK   # 設定 SDK のビルドに使う
winget install EclipseAdoptium.Temurin.21.JDK   # KkpNovelViewer のビルドに使う
```

JDK は **17 と 21 の両方** が要る。設定 SDK が 17、KkpNovelViewer が 21 を指定しているため（Gradle が自動で使い分ける）。

Android Studio を一度起動して初期設定を済ませ、SDK Manager で次を入れる。

- SDK Platforms：**API 35**（設定 SDK 用）と、アプリの `compileSdk`（KkpNovelViewer は **API 37**）
- SDK Tools：**Android SDK Build-Tools**（`publish.sh` が APK の情報と署名を読むのに使う）

環境変数を設定する。設定後、開いているターミナルと Android Studio は開き直す。

```powershell
$jdk = (Get-ChildItem "$env:ProgramFiles\Eclipse Adoptium" -Filter 'jdk-21*' | Sort-Object Name | Select-Object -Last 1).FullName
[Environment]::SetEnvironmentVariable('JAVA_HOME', $jdk, 'User')
[Environment]::SetEnvironmentVariable('ANDROID_HOME', "$env:LOCALAPPDATA\Android\Sdk", 'User')
```

`ANDROID_HOME` を設定しておけば、`local.properties` は書かなくてよい。

## 2. リポジトリを並べて置く（Git Bash）

アプリは設定 SDK を `../apppt/android` として参照するので、**同じ階層** に clone する。
パスに日本語が入るとビルドに失敗することがあるので、`C:\dev` のような場所にする。

```sh
mkdir -p /c/dev && cd /c/dev
git clone https://github.com/keke-p/apppt.git
git clone https://github.com/keke-p/KkpNovelViewer.git
```

設定 SDK の変更を取り込むときは、`apppt` 側でも `git pull` する。

## 3. 開発してリリースする

Android Studio でアプリのフォルダ（例：`C:\dev\KkpNovelViewer`）を開き、普段どおり debug ビルドで開発する。
リリースするときは `versionCode` と `versionName` を上げてコミットし、タグを push する。

```sh
git push && git tag v0.2.0 && git push origin v0.2.0
```

debug 版とリリース版は署名が違うので、同じ端末で上書きし合えない。入れ替えるには一度アンインストールが必要で、**アプリ内のデータは消える**。

## CI が使えないときに手で公開する

非常用の手順。リリース鍵を PC に置くことになるので、終わったら `keys` フォルダを消す。

### リリース鍵と秘密値を置く

全アプリで同じリリース鍵を使う（SPEC D4）。**すでに作ってあれば、新しく作らずにその `release.jks` をコピーする。**
置き場所はリポジトリの外の `C:\Users\<ユーザー名>\keys\` とする。

まだ無い場合だけ、PowerShell で作る（Git Bash の画面では `keytool` のパスワード入力がうまく動かないことがある）。

```powershell
mkdir "$HOME\keys" -Force
& "$env:JAVA_HOME\bin\keytool" -genkeypair -v -keystore "$HOME\keys\release.jks" -alias release -keyalg RSA -keysize 4096 -validity 36500
```

鍵とパスワードを失うと、どのアプリも上書き更新できなくなる。必ず別の場所にもバックアップする。

証明書の指紋を調べる。

```powershell
& "$env:JAVA_HOME\bin\keytool" -list -v -keystore "$HOME\keys\release.jks" -alias release | Select-String 'SHA256:'
```

`C:\Users\<ユーザー名>\keys\apppt.env` を作り、値を埋める。パスは `/` で区切る。値は `'` で囲む。

```sh
export RELEASE_STORE_FILE='C:/Users/<ユーザー名>/keys/release.jks'
export RELEASE_STORE_PASSWORD='...'
export RELEASE_KEY_ALIAS='release'
export RELEASE_KEY_PASSWORD='...'        # 普通は RELEASE_STORE_PASSWORD と同じ
export APPPT_URL='https://apps.example.net'
export APPPT_UPLOAD_TOKEN='...'          # サーバーの .env の UPLOAD_TOKEN
export APPPT_CERT_SHA256='AA:BB:...'     # 上で調べた指紋。debug 鍵の APK の誤公開を止める
```

このファイルには秘密値が平文で入る。リポジトリや、クラウドと同期するフォルダには置かない。

### ビルドして公開する（Git Bash）

1. `app/build.gradle.kts` の `versionCode` を前回より大きくし、`versionName` も更新してコミットする。
2. ビルドして公開する。

```sh
cd /c/dev/KkpNovelViewer
eval "$(tr -d '\r' < ~/keys/apppt.env)"       # このターミナルでだけ有効

sh ./gradlew testDebugUnitTest assembleRelease
bash ../apppt/publish.sh app/build/outputs/apk/release/app-release.apk "- ルビ表示を修正"
```

最初は、通知せずに置くだけにして一覧ページで確かめるとよい。

```sh
APPPT_NOTIFY=false bash ../apppt/publish.sh app/build/outputs/apk/release/app-release.apk "動作確認"
```

同じ `versionCode` は再び公開できないので、試した後に通知付きで公開するときは `versionCode` を上げる。

## うまくいかないとき

| 症状 | 原因と対処 |
|---|---|
| `$'\r': command not found` | `publish.sh` が CRLF になっている。`apppt` を `git pull` してから `rm publish.sh && git checkout publish.sh` |
| `No matching toolchains found` / `Cannot find a Java installation` | JDK 17 か 21 が無い。`sh ./gradlew javaToolchains` で見つかっている JDK を確認する |
| `Android SDK が見つかりません` | `ANDROID_HOME` が未設定。設定後にターミナルと Android Studio を開き直す |
| `platforms/android-35/android.jar がありません` | SDK Manager で API 35 の SDK Platform を入れる |
| `includeBuild` の `../apppt/android` が見つからない | `apppt` がアプリと同じ階層にない（手順 2） |
| `Keystore file not set for signing config release` | `apppt.env` を読み込んでいない。上の `eval` を同じターミナルで実行する |
| `APK is not signed with the release key` | debug 鍵などで署名されている。アプリの `signingConfigs` と `APPPT_CERT_SHA256` を確認する |
| `aapt2.exe not found` / `lib/apksigner.jar not found` | SDK Manager で Build-Tools を入れる |
| 端末で更新できない（署名が一致しない） | 別の鍵で署名した版が入っている |
