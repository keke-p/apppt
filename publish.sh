#!/usr/bin/env bash
# APK を appdist にアップロードして通知する。手元でも CI でも使える。
#
#   publish.sh <app.apk> [changelog] [topics]
#
#   changelog : 通知と一覧ページに出す変更点（省略可）
#   topics    : 通知先トピックをカンマ区切りで（省略時はサーバー既定 = apps-all）
#               例: apps-dev-pixel7,apps-dev-iqoo
#
# 環境変数:
#   APPDIST_URL           例: https://apps.example.net         （必須）
#   APPDIST_UPLOAD_TOKEN  サーバーの UPLOAD_TOKEN               （必須）
#   APPDIST_CERT_SHA256   リリース鍵の証明書 SHA-256（任意。設定すると、
#                         debug 鍵などで署名された APK の誤配布を止める）
#   APPDIST_NOTIFY=false  通知せずにアップロードだけする
set -euo pipefail

apk=${1:?usage: publish.sh <app.apk> [changelog] [topics]}
changelog=${2:-}
topics=${3:-}
: "${APPDIST_URL:?APPDIST_URL is required}"
: "${APPDIST_UPLOAD_TOKEN:?APPDIST_UPLOAD_TOKEN is required}"

find_tool() { # build-tools の中から最新のものを探す
  local name=$1
  if command -v "$name" >/dev/null 2>&1; then command -v "$name"; return; fi
  local sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
  [[ -n $sdk ]] || { echo "error: $name not found (set ANDROID_HOME)" >&2; exit 1; }
  local p
  p=$(ls -1d "$sdk"/build-tools/*/"$name" 2>/dev/null | sort -V | tail -1)
  [[ -n $p ]] || { echo "error: $name not found under $sdk/build-tools" >&2; exit 1; }
  echo "$p"
}

aapt2=$(find_tool aapt2)
badging=$("$aapt2" dump badging "$apk")
pkg=$(sed -nE "s/^package: name='([^']+)'.*/\1/p" <<<"$badging")
vcode=$(sed -nE "s/^package: .*versionCode='([0-9]+)'.*/\1/p" <<<"$badging")
vname=$(sed -nE "s/^package: .*versionName='([^']*)'.*/\1/p" <<<"$badging")
label=$(sed -nE "s/^application-label:'(.*)'$/\1/p" <<<"$badging" | head -1)
[[ -n $pkg && -n $vcode && -n $vname ]] || { echo "error: failed to read package/version from $apk" >&2; exit 1; }

if [[ -n ${APPDIST_CERT_SHA256:-} ]]; then
  apksigner=$(find_tool apksigner)
  certs=$("$apksigner" verify --print-certs "$apk" | sed -nE 's/.*certificate SHA-256 digest: ([0-9a-f]+).*/\1/p')
  want=$(tr -d ': ' <<<"$APPDIST_CERT_SHA256" | tr 'A-F' 'a-f')
  grep -qx "$want" <<<"$certs" || { echo "error: APK is not signed with the release key" >&2; echo "$certs" >&2; exit 1; }
fi

echo "publishing ${label:-$pkg} $vname ($vcode) [$pkg]"
args=(-F "apk=@${apk};type=application/vnd.android.package-archive"
      --form-string "package=$pkg"
      --form-string "versionCode=$vcode"
      --form-string "versionName=$vname"
      --form-string "label=$label"
      --form-string "changelog=$changelog")
[[ -n $topics ]] && args+=(--form-string "topics=$topics")
[[ ${APPDIST_NOTIFY:-true} == false ]] && args+=(--form-string "notify=false")

curl --fail-with-body -sS \
  -H "Authorization: Bearer $APPDIST_UPLOAD_TOKEN" \
  "${args[@]}" \
  "${APPDIST_URL%/}/api/upload"
echo
