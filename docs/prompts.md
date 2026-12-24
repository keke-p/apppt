# 各アプリのリポジトリで LLM に渡すプロンプト

自作の Android アプリのリポジトリで、Claude Code などのコーディングエージェントにそのまま貼り付ける。

アプリごとに最初の1回、1 か 2 のどちらかを使う。

- [1. apppt を組み込む](#1-apppt-を組み込む)：設定 SDK（端末間の同期、書き出しと読み込み）と、署名・CI
- [2. 署名と CI だけを組み込む](#2-署名と-ci-だけを組み込む)：設定の保存処理は変えない。他の開発者のアプリを改造し、元の更新を取り込み続ける場合などに

リリースのたびに使う。

- [3. リリースする](#3-リリースする)

## 1. apppt を組み込む

```text
このリポジトリの Android アプリに、apppt（https://github.com/keke-p/apppt）を組み込んでください。
apppt は、自作アプリを自分の端末に配布し、設定を端末間で移し替え・同期するための仕組みです。
目的は次の2つです。
A. 設定の保存を apppt の設定 SDK（uk.mm0.apppt:settings）に置き換える
B. v* タグの push で、CI（Forgejo Actions）が署名・ビルド・公開するようにする

## 準備
- apppt は、このリポジトリと同じ階層の ../apppt に置く。無ければ clone し、あれば最新か確かめる。apppt 側のファイルは変更しない。
- 次を読んでから始める。このプロンプトと食い違うときは、apppt の文書を優先する。
  - ../apppt/android/settings/README.md（SDK の組み込みと使い方）
  - ../apppt/README.md の「アプリ側の準備」（署名）
  - ../apppt/docs/release-ci.md（CI）
  - ../apppt/ci/runner/Dockerfile（CI にある JDK と Android SDK の版）
- 変更前に、既存のテストと debug ビルドが通ることを確かめる。

## 実装の前に確認すること
今の設定の保存箇所と、リリース版の署名方法を調べ、次をまとめて提示し、私の回答を待ってから実装する。
1. 設定項目の一覧と、それぞれの扱いの案
   - @Synced：全端末で揃える。1台で変えると全端末で変わる（通信量や課金に影響する項目は明記する）
   - @DeviceLocal：端末ごと（画面の向き、端末内のパス、端末ごとに選ぶアカウントなど）
   - @Secret：トークンやパスワード。書き出しも同期もしない
   - 対象外：キャッシュ、前回の実行結果、履歴など、設定ではないもの。SDK に入れず、今の場所に残す
2. リリース鍵の切り替えの影響
   全アプリ共通のリリース鍵で署名する。今の端末に別の鍵で署名した版が入っていると上書き更新できず、アンインストールが必要になる。そのとき消えるデータを挙げる。
3. minSdk、Kotlin などの版を上げる必要があるか

applicationId は変えない。変える必要があると思ったら、理由を示して確認する。

## A. 設定 SDK
- 組み込み方、アノテーション、バージョンの条件は SDK の README に従う。SDK の AppSettings は、アプリで1つだけ作る。
- applicationIdSuffix の有無にかかわらず、appId に元の applicationId を渡す。
- 既存の設定は、更新後の初回起動で1回だけ移す。必ず Context 版の AppSettings.create を呼ぶ前に移し終える。後から移すと、ほかの端末の設定まで古い値で上書きする（README の「これまでの設定を移す」）。
- 設定の値は、画面の操作だけでなく、ハブの同期やファイルの読み込みでも変わる。値の変更に伴う処理（WorkManager の再登録、通知やアラームの更新など）は、画面の操作ではなく settings.flow の変化を見て行う。
- 設定ファイルにはアプリの想定外の値も書けるので、使うときに範囲に収める。
- 設定画面に「ファイルに書き出す」「ファイルから読み込む」を足す（README の SAF の例）。
- マニフェスト：<uses-permission> と <queries> は main に、<permission> は app/src/release/AndroidManifest.xml だけに置く。

## B. 署名と CI
- signingConfigs は、apppt の README のとおり RELEASE_* 環境変数から読む形にする。
- ../apppt/ci/release.yml を .forgejo/workflows/release.yml に、内容を変えずにコピーする。
- CI は testDebugUnitTest と assembleRelease を実行し、app/build/outputs/apk/release/ の APK がちょうど1つであることを求める。モジュール名が app でない、flavor や ABI 分割がある、などで合わないときは報告する。
- compileSdk と build-tools が CI のイメージにあるか確かめる。build-tools は、AGP の既定の版がイメージに無ければ buildToolsVersion をイメージの版に合わせる。compileSdk が無いときは、apppt 側の変更が要ると報告する。
- versionCode は、これまでに端末へ入れた版より大きくする。

## 確認すること
- 次のユニットテストを書く：書き出しと読み込みの往復で @DeviceLocal が上書きされないこと、旧設定の移行が1回だけ行われること、設定の変化に伴う処理が動くこと。
- テスト、lint、debug ビルドが通ること。
- ./gradlew :app:processReleaseMainManifest を実行し、<permission> の宣言が release だけに入ること。

## 守ること
- 鍵（*.jks、*.keystore）、パスワード、トークン、local.properties をコミットしない。ログにも出さない。既にある鍵のファイルは消さない。
- リリース鍵やシークレットの値を私に聞かない。CI に登録済みなので、手元でリリース版に署名する必要はない。
- README のビルド手順と設定の説明も更新する。
- コミットはしてよい。push とタグ付けはしない。

## 最後に報告すること
- 変更した内容、設定ごとの扱い、確認できたことと、できていないこと（実機、Forgejo）
- 私がする作業：push、Forgejo でのミラー作成と Actions の有効化（タグを付ける前に行う。Forgejo に直接 push するアプリでは、代わりに apppt の docs/release-ci.md の手順 5）、最初のタグ、端末での入れ直しの有無
```

## 2. 署名と CI だけを組み込む

```text
このリポジトリの Android アプリを、apppt（https://github.com/keke-p/apppt）でリリースできるようにしてください。
apppt は、自作アプリを自分の端末に配布する仕組みです。v* タグを push すると、CI（Forgejo Actions）がテスト、署名、ビルド、公開、端末への通知まで行います。
今回組み込むのは署名と CI だけです。apppt の設定 SDK は入れず、設定の保存処理は変えないでください。

## 準備
- apppt は、このリポジトリと同じ階層の ../apppt に置く。無ければ clone し、あれば最新か確かめる。apppt 側のファイルは変更しない。
- 次を読んでから始める。このプロンプトと食い違うときは、apppt の文書を優先する。
  - ../apppt/README.md の「アプリ側の準備」（署名）
  - ../apppt/docs/release-ci.md（CI。Forgejo に直接 push するアプリは手順 5）
  - ../apppt/ci/release.sh（CI が実行する内容）
  - ../apppt/ci/runner/Dockerfile（CI にある JDK、Android SDK、NDK、CMake などの版）
- git remote -v を見て、他の開発者のリポジトリを改造したものか確かめる。分からなければ私に聞く。
- 変更前に、既存のテストと debug ビルドが通ることを確かめる。

## 実装の前に確認すること
次を調べてまとめて提示し、私の回答を待ってから実装する。
1. 今のリリース版の署名方法と、全アプリ共通のリリース鍵に切り替える影響
   今の端末に別の鍵で署名した版が入っていると上書き更新できず、アンインストールが必要になる。そのとき消えるデータを挙げる。
2. applicationId。変えないのが原則。改造したアプリで元のアプリと同じ値なら、両方を同じ端末には入れられないことを伝え、変えるかどうかを確認する。変える場合は、影響する箇所（ContentProvider の authority、固定で書かれたパッケージ名、外部サービスへの登録など）も挙げる。
3. CI の条件に合わない点と、その対処の案
   - CI は、リポジトリの直下で ./gradlew testDebugUnitTest assembleRelease を実行し、app/build/outputs/apk/release/ の APK がちょうど1つであることを求める。Gradle プロジェクトの場所、モジュール名、flavor、ABI 分割が合うか。
   - JDK、compileSdk、build-tools、ndkVersion、CMake の版と、ビルドに使うコマンドがイメージにあるか。
   - サブモジュール、Git LFS、Gradle の外で先に実行する準備（依存の取得やネイティブライブラリのビルド）が要るか。
   - google-services.json や API キーなど、コミットされていないファイルや値が要るか。値そのものは表示しない。

## 実装
- signingConfigs は、apppt の README のとおり RELEASE_* 環境変数から読む形にし、release ビルドに使う。Groovy の build.gradle なら同じ内容を Groovy で書く。環境変数が無くても、debug ビルドとテストが通るようにする。
- ../apppt/ci/release.yml を .forgejo/workflows/release.yml に、内容を変えずにコピーする。例外は、サブモジュールの取得など、このアプリに欠かせない手順を足すときだけ。足した行と理由を報告する。署名鍵を扱うので、外部のアクション（uses:）は使わない。
- build-tools は、AGP の既定の版がイメージに無ければ buildToolsVersion をイメージの版に合わせる。ndkVersion と CMake の版は明記する。イメージに無いものが要るときは、apppt の Dockerfile に足す内容を報告する。
- versionCode は、これまでに端末へ入れた版より大きくする。

## 他の開発者のアプリを改造したものの場合
元のリポジトリの更新を今後も取り込むので、衝突を減らすため、元のファイルの変更は最小限にする。
- 整形、名前の変更、依存や Gradle の更新など、今回の目的に要らない変更をしない。
- 元の .github/workflows は消さず、変更もしない（.forgejo/workflows があれば、Forgejo では使われない）。
- versionName は <元の版>-kkp.<番号> にする。
- 元の README は書き換えず、改造版のビルドとリリースの手順は別のファイル（README-kkp.md）に書く。

## 確認すること
- テストと debug ビルドが、RELEASE_* 環境変数なしで通ること。
- リリースビルドが通ること。リポジトリの外の一時フォルダに使い捨ての鍵を keytool で作り、RELEASE_* 環境変数で渡して、CI と同じ ./gradlew testDebugUnitTest assembleRelease を実行する。APK がちょうど1つできること、apksigner verify --print-certs で使い捨ての鍵の署名になっていることを確かめる。終わったら、その鍵と APK を消す。この APK は端末に入れず、公開もしない。
- 手元で実行できないものがあれば、理由と一緒に報告する。

## 守ること
- 鍵（*.jks、*.keystore）、パスワード、トークン、local.properties をコミットしない。ログにも出さない。既にある鍵のファイルは消さない。
- 本物のリリース鍵やシークレットの値を私に聞かない。CI に登録済みなので、手元では要らない。
- 改造したものでなければ、README のビルドとリリースの手順も更新する。
- コミットはしてよい。push、タグ付け、リモートの変更はしない。

## 最後に報告すること
- 変更した内容、確認できたことと、できていないこと（実機、Forgejo）
- 私がする作業。実行するコマンドも示す：
  - Forgejo の準備（タグを付ける前に行う）。GitHub に push するアプリは、ミラーの作成と Actions の有効化（release-ci.md の手順 4）。Forgejo に直接 push するアプリは、空のリポジトリの作成とリモートの設定（手順 5）
  - 必要なら、CI のイメージの作り直しと、このアプリだけのシークレットの登録
  - push、最初のタグ、端末での入れ直しの有無
```

## 3. リリースする

```text
このリポジトリの Android アプリをリリースしてください。
- 新しい版（versionName）：未指定なら、前回からの変更を見て案を出す
- 配布先：apppt（https://github.com/keke-p/apppt）。v* のタグを push すると、Forgejo Actions がテスト、署名、公開、端末への通知まで行う（仕組みは apppt の docs/release-ci.md）

## 1. 確認
次を確かめ、問題があれば進めずに報告する。
- .forgejo/workflows/release.yml があり、リリースの署名が RELEASE_* 環境変数を使っている。無ければ、組み込みが先に必要と伝える。
- 未コミットの変更がない。あれば勝手にコミットも破棄もせず、内容を示して確認する。
- git fetch --tags をして、リリースするブランチがリモートより遅れていない。
- 前回のタグ以降の変更。前回のタグがなければ、最初のリリースと伝える。

## 2. 版を上げる
- app/build.gradle.kts の versionCode を、前回リリースした版より大きくする（普通は +1）。前回の値は、前回のタグの時点のファイルで確かめる。既に上がっていれば、二重には上げない。
- 他の開発者のアプリを改造したもの（リモートに upstream がある）では、versionName を <元の版>-kkp.<番号> とし、前回の版は自分のタグ（-kkp. を含むもの）で調べる。git push --tags は使わない。
- versionName を新しい版にし、タグ名を v<versionName> にする。同名のタグがリモートにあれば、別の版にする。
- 前回のタグから HEAD までのコミット件名（マージを除く、新しい順に最大20件）が、そのまま端末に出る変更点になる。版を上げるコミットの件名も載るので、簡潔に書く。過去のコミットは書き換えない。

## 3. テスト
- ./gradlew testDebugUnitTest assembleDebug を実行する。設定 SDK を使うアプリでは、同じ階層に ../apppt が要る。
- 失敗したらリリースせずに報告する。テストを飛ばしたり、無効にしたりしない。
- 手元でリリース版の署名や公開はしない。

## 4. コミットと push
- 版の変更をコミットする。
- push の前に、版（versionName と versionCode）、タグ名、端末に出る変更点を示し、私の確認を取る。タグを push すると、全端末に通知が届く。
- 確認が取れたら、ブランチを push し、それが成功してからタグを付けて push する。
  git push origin HEAD
  git tag v<versionName> && git push origin v<versionName>
- 認証がなくて push できないときは、実行するコマンドを示して終わる。
- force push や、push 済みのタグの付け替え・削除はしない。

## 5. 報告
- リリースした版と、端末に出る変更点を伝える。
- CI の結果を自分で確かめられないときは、「タグを push した」までを報告し、公開が完了したとは言わない。
- origin が Forgejo なら、CI はすぐ始まり、ミラーは要らない。origin が GitHub なら、CI が始まるまで、ミラーの間隔（最大10分ほど）待つことがある。最初のリリースでは、タグより先に Forgejo でミラーを作り、Actions を有効にしておく必要がある。後から有効にしたときは、Actions の画面から release を手動で実行する。

## CI が失敗したとき
私がログを貼ったら、apppt の docs/release-ci.md の「うまくいかないとき」と照らして原因を調べる。
- 設定や通信が原因なら、直した後に Forgejo で再実行する。
- コードの修正が要るなら、修正をコミットし、新しい版とタグでやり直す。
- 鍵、パスワード、トークンの値は聞かない。ログに出ていたら、値を繰り返さずに知らせる。
```
