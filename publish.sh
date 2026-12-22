#!/usr/bin/env bash
# APK を apppt にアップロードして通知する。手元でも CI でも使える。
# Windows では Git Bash で実行する（docs/build-windows.md）。
#
#   publish.sh <app.apk> [changelog] [topics]
#
#   changelog : 通知と一覧ページに出す変更点（省略可）
#   topics    : 通知先トピックをカンマ区切りで（省略時はサーバー既定 = apps-all）
#               例: apps-dev-pixel7,apps-dev-iqoo
#
# 環境変数:
#   APPPT_URL           例: https://apps.example.net         （必須）
#   APPPT_UPLOAD_TOKEN  サーバーの UPLOAD_TOKEN               （必須）
#   APPPT_CERT_SHA256   リリース鍵の証明書 SHA-256（任意。設定すると、
#                         debug 鍵などで署名された APK の誤配布を止める）
#   APPPT_NOTIFY=false  通知せずにアップロードだけする
set -euo pipefail

apk=${1:?usage: publish.sh <app.apk> [changelog] [topics]}
changelog=${2:-}
topics=${3:-}
: "${APPPT_URL:?APPPT_URL is required}"
: "${APPPT_UPLOAD_TOKEN:?APPPT_UPLOAD_TOKEN is required}"

windows=false
if command -v cygpath >/dev/null 2>&1; then windows=true; fi # Git Bash / MSYS2 / Cygwin

native_path() { # Windows のプログラムに渡すパス（C:/...）。Windows 以外ではそのまま
  if $windows; then cygpath -m "$1"; else printf '%s\n' "$1"; fi
}

find_tool() { # build-tools の中から最新のものを探す
  local name=$1
  if command -v "$name" >/dev/null 2>&1; then command -v "$name"; return; fi
  local sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
  if $windows && [[ -n $sdk ]]; then sdk=$(cygpath -u "$sdk"); fi # C:\... のままでは glob に使えない
  [[ -n $sdk ]] || { echo "error: $name not found (set ANDROID_HOME)" >&2; exit 1; }
  local p
  p=$(ls -1d "$sdk"/build-tools/*/"$name" 2>/dev/null | sort -V | tail -1)
  [[ -n $p ]] || { echo "error: $name not found under $sdk/build-tools" >&2; exit 1; }
  echo "$p"
}

print_certs() {
  if $windows; then
    # apksigner.bat は空白を含むパスの引用で失敗しやすいので、中身の jar を直接実行する
    local jar java=java
    jar=$(find_tool lib/apksigner.jar)
    if [[ -n ${JAVA_HOME:-} ]]; then java=$(cygpath -u "$JAVA_HOME")/bin/java; fi
    "$java" -jar "$(native_path "$jar")" verify --print-certs "$apk"
  else
    local apksigner
    apksigner=$(find_tool apksigner)
    "$apksigner" verify --print-certs "$apk"
  fi
}

[[ -f $apk ]] || { echo "error: $apk not found" >&2; exit 1; }
apk=$(native_path "$apk")
if $windows; then aapt2=$(find_tool aapt2.exe); else aapt2=$(find_tool aapt2); fi
badging=$("$aapt2" dump badging "$apk" | tr -d '\r') # Windows の出力は CRLF
pkg=$(sed -nE "s/^package: name='([^']+)'.*/\1/p" <<<"$badging")
vcode=$(sed -nE "s/^package: .*versionCode='([0-9]+)'.*/\1/p" <<<"$badging")
vname=$(sed -nE "s/^package: .*versionName='([^']*)'.*/\1/p" <<<"$badging")
label=$(sed -nE "s/^application-label:'(.*)'$/\1/p" <<<"$badging" | head -1)
[[ -n $pkg && -n $vcode && -n $vname ]] || { echo "error: failed to read package/version from $apk" >&2; exit 1; }

if [[ -n ${APPPT_CERT_SHA256:-} ]]; then
  certs=$(print_certs | tr -d '\r' | sed -nE 's/.*certificate SHA-256 digest: ([0-9a-f]+).*/\1/p')
  # keytool の出力行（"SHA256: AA:BB:..."）をそのまま貼った値も受け付ける
  want=$(tr -d ':[:space:]' <<<"$APPPT_CERT_SHA256" | tr 'A-F' 'a-f' | sed -E 's/^SHa-?256//')
  [[ $want =~ ^[0-9a-f]{64}$ ]] || { echo "error: APPPT_CERT_SHA256 is not a SHA-256 fingerprint (need 64 hex digits)" >&2; exit 1; }
  grep -qx "$want" <<<"$certs" || {
    echo "error: APK is not signed with the release key" >&2
    echo "  APK certificate:   $certs" >&2
    echo "  APPPT_CERT_SHA256: $want" >&2
    exit 1
  }
fi

echo "publishing ${label:-$pkg} $vname ($vcode) [$pkg]"
# 日本語になりうる値はファイル経由で渡す（Windows の curl は引数を ANSI コードページで読むことがあり、文字化けする）
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
printf '%s' "$vname" >"$tmp/versionName"
printf '%s' "$label" >"$tmp/label"
printf '%s' "$changelog" >"$tmp/changelog"
tmpn=$(native_path "$tmp")

args=(-F "apk=@${apk};type=application/vnd.android.package-archive"
      --form-string "package=$pkg"
      --form-string "versionCode=$vcode"
      -F "versionName=<$tmpn/versionName"
      -F "label=<$tmpn/label"
      -F "changelog=<$tmpn/changelog")
[[ -n $topics ]] && args+=(--form-string "topics=$topics")
[[ ${APPPT_NOTIFY:-true} == false ]] && args+=(--form-string "notify=false")

# MSYS*: Git Bash が引数をパスとみなして書き換えるのを止める（パスは変換済み）
MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*' curl --fail-with-body -sS \
  -H "Authorization: Bearer $APPPT_UPLOAD_TOKEN" \
  "${args[@]}" \
  "${APPPT_URL%/}/api/upload"
echo
