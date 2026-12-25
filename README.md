# InsertaBot for Android

A native Android client for [InsertaBot](https://github.com/M1ztick/insertabot-cfworker), built with Kotlin and Jetpack Compose. It talks to an InsertaBot Cloudflare Worker: you chat, the Worker runs the model and any tools you attach.

> **Pre-release.** The app is under active development. Test builds are on the [Releases page](https://github.com/M1ztick/insertabot-android/releases). See **[ROADMAP.md](ROADMAP.md)** for where things stand, what's next, and what testers should expect.

## What it does

- Chat with an InsertaBot Worker, with replies streaming in as they're written
- Sign in with your email (a one-time code through Cloudflare Access); no tokens to paste
- Add tools such as web search or GitHub with one tap and, at most, one API key; they follow your account into every chat
- Show what the bot is doing while it works ("Thinking…", "Using Tavily · search…")
- Connect to your own server: the [Worker](https://github.com/M1ztick/insertabot-cfworker) is free software, so you can deploy it to your own Cloudflare account and point the app at it under **Settings > Server**

## Install

For testers. You need a phone or tablet with Android 8.0 or newer.

1. On the phone, open the [Releases page](https://github.com/M1ztick/insertabot-android/releases) and download the file ending in `.apk` under **Assets** of the newest release.
2. Open the downloaded file. If Android asks, allow your browser to install unknown apps, then go back and tap **Install**.
3. Open InsertaBot, tap **Sign in with email** and enter the one-time code you're sent. The default server only lets in invited testers, so if your email is refused, ask the person who invited you.

**Updating:** install the newer APK over the old one. You stay signed in. To hear about new versions, choose **Watch > Custom > Releases** at the top of the GitHub page.

**If Android says the app wasn't installed**, or that it conflicts with an existing package, you have an older test build signed with a different key. Uninstall it, then install again. You'll need to sign in again and re-enter any custom server or token, but your chats are kept on the server.

Only install APKs from this repository's Releases page. Each release lists the APK's checksum and its signing certificate.

## Build and run

Requirements:

- JDK 17
- The Android SDK platform named by `compileSdk` in [`app/build.gradle.kts`](app/build.gradle.kts), and an Android Studio release that supports the project's Android Gradle Plugin version

```bash
./gradlew :app:assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

A fresh install connects to the default Worker compiled in through `BuildConfig`, so there is nothing to configure: open the app and sign in. To use a different Worker, such as one you deployed yourself, choose **Settings > Server > Change server**.

Run the unit tests with:

```bash
./gradlew :app:testDebugUnitTest
```

## How it fits together

- **Transport:** `AgentWebSocket` speaks the Cloudflare Agents WebSocket protocol to the Worker's `ChatAgent`. The frames are documented in [docs/PROTOCOL.md](docs/PROTOCOL.md).
- **Chat state:** `ChatViewModel` owns the connection, streaming and reconnects; `TurnActivityTracker` decides what the "Thinking… / Using …" line says.
- **Sign-in:** `SignInScreen` runs the Cloudflare Access email login in a WebView; `Credentials` decides which auth headers each request carries.
- **Tools:** MCP servers run **in the Worker, not on the phone**. The app attaches and removes them over RPC; `McpPresets` holds the one-tap catalog.

## F-Droid

Testers get the app from GitHub Releases for now, and the main f-droid.org catalog comes later. Store metadata (descriptions, changelogs, screenshots) lives in [`fastlane/metadata/android/`](fastlane/metadata/android/), where F-Droid reads it; each release adds `changelogs/<versionCode>.txt`. The `fdroid/` directory documents an optional self-hosted repository. [docs/RELEASING.md](docs/RELEASING.md) covers signing and publishing a release. Never commit release keys, keystores, generated APKs, API tokens or Cloudflare credentials.

## License

The app is free software under the [GNU General Public License v3.0](LICENSE) (GPL-3.0-only). The [Worker](https://github.com/M1ztick/insertabot-cfworker) it talks to is under the GNU Affero GPL v3.0, so anyone running a modified server must share its source too.

The InsertaBot name and the Mistyk Media logo belong to Mistyk Media and are not covered by any code license.
