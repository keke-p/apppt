#!/usr/bin/env bash
# CI でのリリース：テスト → リリース鍵で署名してビルド → apppt に公開。
# Gradle プロジェクトの直下で実行する（ci/release.yml と .forgejo/workflows/release-hub.yml から呼ばれる）。
#
# 環境変数（すべて必須。TOPICS だけ任意）:
#   RELEASE_KEYSTORE_B64 RELEASE_STORE_PASSWORD RELEASE_KEY_ALIAS RELEASE_KEY_PASSWORD
#   APPPT_URL APPPT_UPLOAD_TOKEN APPPT_CERT_SHA256
#   TOPICS  通知先（空なら全端末）
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)

for v in RELEASE_KEYSTORE_B64 RELEASE_STORE_PASSWORD RELEASE_KEY_ALIAS RELEASE_KEY_PASSWORD \
         APPPT_URL APPPT_UPLOAD_TOKEN APPPT_CERT_SHA256; do
  [[ -n ${!v:-} ]] || { echo "error: secret $v is not set" >&2; exit 1; }
done

keys=$(mktemp -d)
trap 'rm -rf "$keys"' EXIT
base64 -d <<<"$RELEASE_KEYSTORE_B64" >"$keys/release.jks"

RELEASE_STORE_FILE="$keys/release.jks" \
  sh ./gradlew --no-daemon testDebugUnitTest assembleRelease

# 変更点：前のタグからのコミット件名（最大 20 件）。このディレクトリに関わるものだけ（ハブは apppt リポジトリの一部なので）
prev=$(git describe --tags --abbrev=0 HEAD^ 2>/dev/null || true)
changelog=$(git log --no-merges --max-count=20 --pretty='- %s' "${prev:+$prev..}HEAD" -- .)

apks=(app/build/outputs/apk/release/*.apk)
[[ ${#apks[@]} -eq 1 && -f ${apks[0]} ]] || { echo "error: expected exactly one release APK" >&2; exit 1; }
bash "$here/../publish.sh" "${apks[0]}" "$changelog" "${TOPICS:-}"
