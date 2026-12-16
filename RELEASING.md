# Releasing

Releases are built and signed by GitHub Actions ([release.yml](.github/workflows/release.yml)) when
a version tag is pushed.

## One-time setup

1. Create a release key. Keep the file **outside this repository** and back it up with its password.
   You can't publish updates without it.

   ```powershell
   keytool -genkeypair -v -keystore "$HOME\mobileproxy-release.jks" -alias mobileproxy -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=MobileProxy"
   ```

2. Copy the key as base64:

   ```powershell
   [Convert]::ToBase64String([IO.File]::ReadAllBytes("$HOME\mobileproxy-release.jks")) | Set-Clipboard
   ```

3. On GitHub: **Settings → Secrets and variables → Actions → New repository secret**:

   | Secret | Value |
   |---|---|
   | `RELEASE_KEYSTORE_BASE64` | the clipboard from step 2 |
   | `RELEASE_KEYSTORE_PASSWORD` | keystore password |
   | `RELEASE_KEY_ALIAS` | `mobileproxy` |
   | `RELEASE_KEY_PASSWORD` | key password (the same as the keystore password unless you chose another) |

## Publish a release

```powershell
git tag v1.0.0
git push origin v1.0.0
```

The workflow builds the APK, refuses to publish a debug-signed APK, and creates the release with
`MobileProxy-1.0.0.apk`, its SHA-256 and the signing certificate fingerprint. Tags must look like
`v1.2.3`. The version code is derived from the tag, so each new tag must be higher than the last.

## Local release builds (optional)

Add to `%USERPROFILE%\.gradle\gradle.properties` (not to this repository):

```properties
mp.keystore.file=C:/Users/<you>/mobileproxy-release.jks
mp.keystore.password=...
mp.key.alias=mobileproxy
mp.key.password=...
```

Without these, `assembleRelease` signs with the debug key.
