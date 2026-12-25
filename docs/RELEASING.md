# Releasing

Pushing a version tag makes GitHub build that commit, sign the APK and attach it to a **draft** release. Nobody else can see the draft until you press **Publish release**.

The signing key identifies the app to Android. Every update must be signed with the same key, so if you lose it, everyone has to uninstall before they can update. If someone else gets it, they can publish updates that Android accepts as yours. Never commit it, and never paste it or its password into a chat, an issue or a log.

## One-time setup

Run these on your own computer. They need JDK 17 (for `keytool`) and the [GitHub CLI](https://cli.github.com) (`sudo apt install gh`).

### 1. Make the key

If you already signed a release build that other people installed, use that key instead and skip to step 2.

```bash
mkdir -p ~/insertabot-keys && chmod 700 ~/insertabot-keys
keytool -genkeypair -keystore ~/insertabot-keys/insertabot-release.jks -storetype PKCS12 -alias insertabot -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=Mistyk Media"
```

It asks you to choose a password. Use a long one from your password manager and save it there. The name in `-dname` is visible to anyone who inspects the APK.

### 2. Back it up

Keep the `.jks` file in at least two places besides this computer, such as an encrypted USB drive and your password manager's file storage. Then check that a backup copy opens. This asks for the password and prints the certificate's fingerprint:

```bash
keytool -list -v -keystore /path/to/backup/insertabot-release.jks -alias insertabot | awk '/SHA256:/ {print $2}' | tr -d ':' | tr 'A-F' 'a-f'
```

Note the 64 characters it prints. They aren't secret, and every release must show the same ones.

### 3. Give it to GitHub

The key goes into a GitHub environment named `release` that only version tags can use, so branches and pull requests, including ones from forks, can't read it.

```bash
gh auth login
echo '{"deployment_branch_policy":{"protected_branches":false,"custom_branch_policies":true}}' | gh api -X PUT repos/M1ztick/insertabot-android/environments/release --input -
gh api -X POST repos/M1ztick/insertabot-android/environments/release/deployment-branch-policies -f name='v*' -f type=tag
base64 -w0 ~/insertabot-keys/insertabot-release.jks | gh secret set RELEASE_KEYSTORE_BASE64 --env release --repo M1ztick/insertabot-android
gh secret set RELEASE_KEYSTORE_PASSWORD --env release --repo M1ztick/insertabot-android
```

The last command asks for the password and doesn't show it. GitHub never shows a saved secret again, so these are not a backup.

To check, open **Settings > Environments > release** on GitHub. It should list the tag rule `v*` and both secrets.

## Each release

1. In a pull request, raise `versionCode` and `versionName` in `app/build.gradle.kts`, and add `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt`. Android refuses an update whose `versionCode` didn't go up. Merge it once CI is green.
2. Tag the merged commit. The tag must be `v` plus the `versionName`:

   ```bash
   git switch main && git pull
   git tag -a v0.5.1 -m "InsertaBot 0.5.1"
   git push origin v0.5.1
   ```

3. Wait for the **Release** run under **Actions** to finish. It stops if the tag isn't on `main`, doesn't match `versionName`, or has no changelog.
4. Open the draft under **Releases** and compare its certificate SHA-256 with the fingerprint you noted. Install the APK on your own phone and sign in.
5. Press **Publish release**. This makes it public.

If the signing step failed because of a wrong secret, set the secret again and choose **Re-run failed jobs**. If the code itself needs a fix, merge the fix with a higher version and use a new tag. Don't move a tag that was already pushed.

## Signing on your own computer

To sign a local build with the same key, create `key.properties` in the repo root. It is gitignored.

```properties
storeFile=/home/you/insertabot-keys/insertabot-release.jks
storePassword=...
keyAlias=insertabot
keyPassword=...
```

`keyPassword` is the same as `storePassword`. Then run `./gradlew :app:assembleRelease`. Publish the APKs GitHub builds rather than local ones, because Android Studio builds are harder for F-Droid to reproduce.

## Keeping this signature on F-Droid

By default F-Droid signs apps with a key of its own, and people who installed from GitHub would have to uninstall before switching. F-Droid can publish our APK with our signature instead if [its build matches ours exactly](https://f-droid.org/docs/Reproducible_Builds/). This has to be set up when the app is first accepted, because the F-Droid key can't be swapped out afterwards.

The first request to F-Droid should therefore include these two fields in its recipe:

```yaml
Binaries: https://github.com/M1ztick/insertabot-android/releases/download/v%v/insertabot-%v.apk
AllowedAPKSigningKeys: <certificate SHA-256 from a release, 64 lowercase hex digits>
```

The release workflow already does its part: it builds from a clean tag with Gradle and signs with a version of `apksigner` F-Droid can verify. Android CI checks on every pull request that F-Droid's tool can copy such a signature onto an unsigned build. Still to be tested before that request is whether F-Droid's own build matches. Its build machine uses JDK 21 or 25 and these releases use JDK 17, so the two may need to be brought to the same version first.
