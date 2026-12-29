<p align="center"><img src="docs/images/logo.svg" width="96" alt="" /></p>

<h1 align="center">droid-mcp</h1>

<p align="center">
  <b>Let an AI use your Android phone.</b><br/>
  An app and an SDK that turn calendar, contacts, SMS, files, camera, notifications, screen control and more
  into <a href="https://modelcontextprotocol.io">MCP</a> tools for Claude Code, Codex, any other MCP client or an on-device model.
</p>

<p align="center">
  <a href="https://github.com/stixez/droid-mcp/actions/workflows/ci.yml"><img src="https://github.com/stixez/droid-mcp/actions/workflows/ci.yml/badge.svg" alt="CI" /></a>
  <a href="https://jitpack.io/#stixez/droid-mcp"><img src="https://jitpack.io/v/stixez/droid-mcp.svg" alt="JitPack" /></a>
  <a href="https://stixez.github.io/droid-mcp/"><img src="https://img.shields.io/badge/docs-API%20reference-blue" alt="API docs" /></a>
  <img src="https://img.shields.io/badge/min%20SDK-28-blue" alt="Min SDK 28" />
  <img src="https://img.shields.io/badge/license-Apache%202.0-orange" alt="License" />
  <a href="https://buymeacoffee.com/stixe"><img src="https://img.shields.io/badge/Buy%20Me%20a%20Coffee-FFDD00?logo=buymeacoffee&logoColor=000" alt="Buy Me a Coffee" /></a>
</p>

---

Three ways to use it:

- **The app:** install it, allow what you're comfortable with, and connect Claude Code, Codex, VS Code or any other MCP client. [No code needed](#use-your-phone-from-claude-code).
- **SDK, on-device:** your app runs a local model that calls the tools directly.
- **SDK, MCP server:** your app runs an HTTP server on the phone that any MCP client can reach over Wi-Fi.

There are 180+ tools in 50+ modules, each with only its own permissions. See [all tools](docs/TOOLS.md).

## Use your phone from Claude Code

1. **Install the app.** Download `droid-mcp-<version>-arm64-v8a.apk` from the [latest release](https://github.com/stixez/droid-mcp/releases/latest) (older 32-bit phones: `armeabi-v7a`). [Obtainium](https://github.com/ImranR98/Obtainium) can keep it updated.
2. **Allow what clients may use.** The setup screen explains each permission and how many tools it unlocks. Only notifications are needed.
3. **Start the server and copy the command** into a terminal on your computer:

   ```bash
   claude mcp add --transport http phone http://192.168.1.20:8080/mcp --header "Authorization: Bearer <token>"
   ```

   To skip retyping the token, open Computers > Add a computer > "Connect through its browser" and copy the command from the page it gives you.

   The same card has config for Codex and VS Code, and JSON for other clients. Clients on older MCP versions work too. Phone and computer must share a Wi-Fi, use USB with `adb forward tcp:8080 tcp:8080`, or reach each other over [Tailscale](docs/PAIRING.md#tailscale-and-other-vpns). With HTTPS on, one command per shell also saves the phone's certificate and starts Claude Code trusting it.

Then ask *"What's on my calendar today?"*

<p align="center">
  <img src="docs/images/ask-first.gif" width="820" alt="Claude Code is asked to text Mom; the phone shows an approval notification, the user taps Allow, the text appears in Messages, and Claude confirms it was sent" />
</p>

The app asks you before a client sends, deletes or changes anything (once, for an hour, or always; per computer, if you like), copies files of any size between phone and computer, takes photos, files and links you send it with the Share button of any app, shows you questions from your AI that you answer right in the notification, logs every call with totals and CSV export, can give each computer its own token and its own set of tools (picked by hand or from ready-made sets), can pause itself off your home Wi-Fi or outside set hours, and can stop when unused. Clients can subscribe to your notifications and text messages to hear when they change. With HTTPS it answers as `droid-mcp.local` on Wi-Fi, moves to a new phone through a password-protected backup, and is in English, Chinese (Simplified), Spanish and German. It isn't on Google Play, whose policies don't allow AI control through accessibility or SMS access, so the app checks GitHub once a day and notifies you of a new version (Settings > Check for updates).

<p align="center">
  <img src="docs/images/home.png" width="260" alt="Home screen: server on, a client connected, and the command to copy" />
  <img src="docs/images/point-and-wait.gif" width="260" alt="An AI agent points at the add-alarm button in the Clock app, the user taps it through the overlay, then taps Done" />
</p>

For steps only you should do, the agent can point at the right spot on your screen and wait until you've done it (`guide_user`, the clip on the right). Your taps go through to the app underneath.

## Use the SDK

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories { maven { url = uri("https://jitpack.io") } }
}

// build.gradle.kts: pick modules, or droid-mcp-all for everything except the opt-in ones
dependencies {
    implementation("com.github.stixez.droid-mcp:droid-mcp-core:0.23.0")
    implementation("com.github.stixez.droid-mcp:droid-mcp-calendar:0.23.0")
}
```

Call tools from an on-device model:

```kotlin
val mcp = DroidMcp.builder()
    .addTools(CalendarTools.all(context))
    .build()

val toolsJson = mcp.listToolsJson()      // hand this to the model
val result = mcp.callTool("read_calendar", mapOf("start_date" to "2026-10-01"))
```

Or serve them to desktop clients:

```kotlin
val mcp = DroidMcp.builder()
    .addTools(CalendarTools.all(context))
    .enableHttpServer(context = context)  // port 8080, token generated
    .build()
mcp.startServer()
val token = mcp.serverToken
```

Calls run off the main thread with a timeout. Beyond that, the builder can:

- ask the user before risky calls (`confirmToolCalls`, or per client with `confirmClientToolCalls`)
- serve resources and prompts, and tell subscribed clients when a resource changes (`notifyResourceUpdated`)
- refuse connections arriving on some networks (`acceptConnectionsOn`)
- enable HTTPS (`enableTls`)
- go read-only (`readOnly = true`)

[Connecting clients](docs/PAIRING.md) covers the protocol, tokens and TLS.

<details>
<summary>Packaging error about duplicate <code>META-INF</code> files?</summary>

```kotlin
android {
    packaging {
        resources {
            excludes += setOf(
                "META-INF/INDEX.LIST",
                "META-INF/io.netty.versions.properties",
                "META-INF/LICENSE.md",
                "META-INF/NOTICE.md",
                "META-INF/license/**",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF", // droid-mcp-tls only
            )
        }
    }
}
```

</details>

### Modules

| Area | Modules |
|------|---------|
| Personal data | `calendar` `contacts` `sms` `calllog` `media` `files` `downloads` `share` `clipboard` |
| Device | `device` `screen` `settings` `sensors` `health` `biometric` `keyguard` `flashlight` `vibration` `audio` `usb` `wallpaper` `ringtone` `dnd` |
| Connectivity | `network` `wifi` `bluetooth` `telephony` `nfc` `location` `web` |
| Camera & vision | `camera` `screenshot` `qr` `mlkit` |
| Apps & intents | `apps` `alarms` `intent` `print` `tts` `playback` |
| Notifications | `notifications` `notifications-reply` `notification-watch` `ask` |
| UI automation | `accessibility` `ime` `overlay` |
| Opt-in | `shizuku` `root` ([shell tools](docs/SHELL.md)), `health-connect` (sleep, workouts, heart rate; Android 14+), `audit`, `tls`, `server-service` |

Your app requests permissions; the library never does. Each module has `requiredPermissions()` and `hasPermissions(context)`, and some need special access granted in Settings ([which ones](docs/TOOLS.md#special-access)).

## Security

The server needs a bearer token and checks Origin, the MCP headers and body size. File tools stay in shared storage, and web tools refuse private addresses. It listens on every network the phone joins unless you bind it to localhost for USB (`host = HttpTransport.LOOPBACK`), so use trusted networks, TLS or USB. The app asks before serving unencrypted on a new Wi-Fi. See the [security model](docs/SECURITY.md). droid-mcp sends no analytics; ML Kit (`mlkit`, `qr`) reports usage to Google.

## Requirements

Android 9 (API 28)+ at runtime; `compileSdk` 36+, AGP 8.9.1+ and Kotlin 2.3+ to build.

## Documentation

| | |
|---|---|
| [Tools](docs/TOOLS.md) | Every tool, its parameters and permissions |
| [Connecting clients](docs/PAIRING.md) | The protocol (MCP 2026-07-28, and older clients), tokens, live resources, mDNS, `.local` names, TLS, Tailscale, Claude Code over HTTPS |
| [Security](docs/SECURITY.md) | Threat model and what the host app owns |
| [Shell tools](docs/SHELL.md) | Shizuku and root |
| [Versioning](docs/VERSIONING.md) | How releases change things |
| [API reference](https://stixez.github.io/droid-mcp/) | KDoc |

`sample-app` is a one-screen example: calling tools in-process, asking for a permission and serving over HTTP. `app` is the full host app, with a foreground service, approvals and every kind of special access. Contributions are welcome; for anything non-trivial, open an issue first. Licensed under [Apache 2.0](LICENSE).
