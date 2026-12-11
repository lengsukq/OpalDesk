# Release APK diagnostics and verification

Every Helper Release APK contains its own Sentry ProGuard UUID. The build archives
the corresponding mapping and APK/mapping SHA-256 digests in
`.opaldesk-r8-mappings/<uuid>/` (ignored by Git, outside normal build cleanup).
Keep this directory backed up privately for the lifetime of supported APKs; do not
commit mappings or attach them to public release downloads.

To locate and verify an archived mapping for a local APK:

```sh
python3 scripts/verify-r8-mapping.py path/to/OpalDesk.apk
```

Use the returned UUID to locate `mapping.txt` for R8 Retrace or Sentry upload.
For a signed local build, with Sentry credentials and CLI already configured:

```sh
UUID=$(python3 scripts/verify-r8-mapping.py path/to/OpalDesk.apk)
sentry-cli upload-proguard --uuid "$UUID" --require-one \
  ".opaldesk-r8-mappings/$UUID/mapping.txt"
```

CI validates the matching archive before publishing and uploads its mapping to
Sentry when reporting is configured. A configured Sentry DSN without upload
credentials, or an unsuccessful upload, blocks formal publication. The separate
GitHub Actions artifact is a 90-day recovery copy; Sentry and private backups
provide the longer-lived copies. Never reuse a mapping merely because the APK
has the same version number.

Run `bash scripts/verify-official-plugin-build.sh --release` to test the official
plugin distribution using an ephemeral plugin key. It produces an unsigned APK
under `build/official-verification/`, not the normal Release output directory.
The verification build has its own generated assets and mapping archive. It must
never be installed or published as an official release.
