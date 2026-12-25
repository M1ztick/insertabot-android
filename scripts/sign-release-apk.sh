#!/usr/bin/env bash
# Signs an unsigned release APK and checks the result.
#
#   KEYSTORE_BASE64=... KEYSTORE_PASSWORD=... scripts/sign-release-apk.sh in.apk out.apk
#
# The release workflow runs this with the real key. Android CI runs it with a
# key it makes up and throws away, so a mistake here shows up on a pull request
# rather than on release day.
set -euo pipefail

if [[ $# -ne 2 ]]; then
  echo "usage: $0 <unsigned.apk> <signed.apk>" >&2
  exit 2
fi
unsigned=$1
signed=$2

: "${KEYSTORE_BASE64:?is not set. Add RELEASE_KEYSTORE_BASE64 to the release environment (docs/RELEASING.md)}"
: "${KEYSTORE_PASSWORD:?is not set. Add RELEASE_KEYSTORE_PASSWORD to the release environment (docs/RELEASING.md)}"
export KEYSTORE_PASSWORD
alias=${KEY_ALIAS:-insertabot}

# Pinned on purpose. F-Droid can only ship our signature by copying it onto its
# own build, and it documents that APKs signed by apksigner 35 or newer cannot
# be verified that way: https://f-droid.org/docs/Reproducible_Builds/
build_tools=34.0.0
sdk=${ANDROID_HOME:?ANDROID_HOME is not set}
if [[ ! -x $sdk/build-tools/$build_tools/apksigner ]]; then
  "$sdk/cmdline-tools/latest/bin/sdkmanager" "build-tools;$build_tools" >/dev/null
fi
apksigner=$sdk/build-tools/$build_tools/apksigner
zipalign=$sdk/build-tools/$build_tools/zipalign

umask 077
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
base64 --decode <<<"$KEYSTORE_BASE64" >"$work/release.jks"

# The Android Gradle Plugin already aligns the APK. Check rather than realign,
# because realigning would make it differ from a plain build of the same tag.
"$zipalign" -c 4 "$unsigned"

"$apksigner" sign \
  --ks "$work/release.jks" \
  --ks-key-alias "$alias" \
  --ks-pass env:KEYSTORE_PASSWORD \
  --v4-signing-enabled false \
  --out "$work/signed.apk" \
  "$unsigned"
"$apksigner" verify --verbose --print-certs "$work/signed.apk"

install -m 644 "$work/signed.apk" "$signed"
