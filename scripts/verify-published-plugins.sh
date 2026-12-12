#!/usr/bin/env bash
# Verify the exact public assets that an official host will download.
# No credentials are sent to the asset servers; this never publishes anything.
set -euo pipefail
cd "$(dirname "$0")/.."
PINNED_KEY="$(cat plugins/official-public-key.txt)"
export ORG_GRADLE_PROJECT_officialPluginPublicKey="${ORG_GRADLE_PROJECT_officialPluginPublicKey:-$PINNED_KEY}"
if [[ "$ORG_GRADLE_PROJECT_officialPluginPublicKey" != "$PINNED_KEY" ]]; then
  echo "Official plugin public key differs from the repository trust anchor" >&2
  exit 1
fi
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
umask 077
printf '%s' "$ORG_GRADLE_PROJECT_officialPluginPublicKey" | openssl base64 -d -A > "$TMP/public.der"
openssl pkey -pubin -inform DER -in "$TMP/public.der" -out "$TMP/public.pem"
openssl ec -pubin -in "$TMP/public.pem" -noout

download() {
  curl --fail --silent --show-error --location --max-redirs 5 \
    --proto '=https' --proto-redir '=https' --connect-timeout 15 --max-time 120 \
    --max-filesize "$3" --output "$2" "$1"
}
for id in moonlight ipv6; do
  name="opaldesk-$id.oplugin"
  url="https://github.com/lengsukq/OpalDesk/releases/download/plugins-$id/$name"
  limit=262144
  if [ "$id" = moonlight ]; then limit=6293516; fi
  echo "Verifying publicly downloadable $id package and signed manifest"
  download "$url" "$TMP/$name" "$limit"
  download "$url.manifest" "$TMP/$name.manifest" 2048
done
python3 scripts/verify-official-plugin-artifacts.py --verify-trust-key --core bridge/build/libs/opaldesk.jar \
  --moonlight "$TMP/opaldesk-moonlight.oplugin" --ipv6 "$TMP/opaldesk-ipv6.oplugin" \
  --key "$TMP/public.pem" "$@"
