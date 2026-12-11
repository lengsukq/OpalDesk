#!/usr/bin/env bash
# Verify official mode with an ephemeral key. Never publish these test artifacts.
set -euo pipefail
cd "$(dirname "$0")/.."
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
umask 077
openssl ecparam -name prime256v1 -genkey -noout -out "$TMP/test-key.pem"
export ORG_GRADLE_PROJECT_officialPluginPublicKey
ORG_GRADLE_PROJECT_officialPluginPublicKey="$(openssl pkey -in "$TMP/test-key.pem" -pubout -outform DER | openssl base64 -A)"
TASKS=(:bridge:test :bridge:testGameStreamEnetNative :bridge:dexBridgeJar :bridge:stageMoonlightPluginPayload :bridge:stageIpv6PluginPayload)
HELPER_ARGS=()
VERIFY_ROOT=build/official-verification
case "${1:-}" in
  "") TASKS+=(:helper:testDebugUnitTest :helper:assembleDebug)
      HELPER_ARGS=(--helper "$VERIFY_ROOT/helper/outputs/apk/debug/helper-debug.apk") ;;
  --release) TASKS+=(:helper:testDebugUnitTest :helper:assembleRelease -PallowUnsignedRelease=true -PopalBuildBatch=official-verification)
      # The key in this build is temporary; never install or distribute this APK.
      ;;
  --bridge-only) echo "Verifying plugin payloads and daemon only (Helper excluded)" ;;
  *) echo "Usage: $0 [--bridge-only|--release]" >&2; exit 2 ;;
esac
bash scripts/verify-android.sh -PofficialPluginMode=official -PopalPluginVerification=true "${TASKS[@]}"
if [[ "${1:-}" == --release ]]; then
  # Gradle reports the exact output name in output-metadata.json, avoiding stale APKs.
  RELEASE_APK=$(python3 -c 'import json,pathlib; d=pathlib.Path("build/official-verification/helper/outputs/apk/release"); m=json.loads((d/"output-metadata.json").read_text()); assert len(m["elements"])==1; p=d/m["elements"][0]["outputFile"]; assert p.name.endswith("-unsigned.apk"), "Verification release must be unsigned"; print(p)')
  HELPER_ARGS=(--helper "$RELEASE_APK")
fi
python3 scripts/package-official-plugin.py --id moonlight --version-name 1.0.0 --abi arm64-v8a \
  --dex "$VERIFY_ROOT/bridge/plugins/moonlight/plugin.dex" --native "$VERIFY_ROOT/bridge/plugins/moonlight/libopal_enet.so" \
  --key "$TMP/test-key.pem" --output "$TMP/moonlight.oplugin"
python3 scripts/package-official-plugin.py --id ipv6 --version-name 1.0.0 --abi any \
  --dex "$VERIFY_ROOT/bridge/plugins/ipv6/plugin.dex" --key "$TMP/test-key.pem" --output "$TMP/ipv6.oplugin"
openssl pkey -in "$TMP/test-key.pem" -pubout -out "$TMP/test-public.pem"
python3 scripts/verify-official-plugin-artifacts.py --verify-trust-key --core "$VERIFY_ROOT/bridge/libs/opaldesk.jar" \
  --moonlight "$TMP/moonlight.oplugin" --ipv6 "$TMP/ipv6.oplugin" --key "$TMP/test-public.pem" "${HELPER_ARGS[@]}"
