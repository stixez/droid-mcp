# Security model

What protects tool calls, where the trust boundaries are, and what's out of scope.

## Transports

- **In-process** (on-device model): no socket. The host app is the boundary; anything in its process can call any registered tool.
- **HTTP** (desktop clients): everything below.

On both, calls run off the main thread with a timeout (default 5 min), and `confirmToolCalls` can require approval first.

## An attacker on the same network

By default the server listens on every interface, so anyone on the same Wi-Fi can reach it. `enableHttpServer(host = HttpTransport.LOOPBACK)` listens on `127.0.0.1` only: `adb forward` over USB still works, and nothing on the network can connect (mDNS is skipped too).

| Attack | Defense |
|---|---|
| Call tools without credentials | Bearer token, on by default: random 32 bytes, or 16+ characters if you supply one. Compared in constant time. |
| A web page on the phone calls `127.0.0.1:8080` (drive-by, DNS rebinding) | Foreign `Origin` gets 403; only `application/json` bodies are accepted, which rules out CORS "simple" requests. |
| Answer another client's question (elicitation) | A `requestState` is random, works once, only for the client it was issued to and with the same tool and arguments, and lapses with the tool's timeout (10 minutes at most). Revoking or replacing that client's token drops it, and the tool is checked again before it resumes. |
| Make a proxy route or log one tool while another runs | `Mcp-Method` and `Mcp-Name` must match the body, or the request gets 400. Older clients send neither header; a proxy that relies on them should refuse requests without them. |
| Sniff traffic | Optional TLS with a pinned self-signed certificate. Without it the token travels in plain text, so treat the network as trusted, or listen on loopback only. |
| Reuse a leaked token | `rotateToken()`, or revoke one client's token (`revokeClient`). |
| One client reaches more than it should | `restrictClientTools` limits each paired client to the tools you choose; others are hidden and refused. `confirmClientToolCalls` can make one client ask first for every call. |
| Reach the server over a network it shouldn't serve | `acceptConnectionsOn` refuses requests by the local address they arrived on (403), before the token is checked. |
| Use someone else's file link | `/files/{id}` needs the token like `/mcp` does, and answers only the client the link was made for. Ids are random, last 10 minutes, and an upload id works once. The tool that made the link, and `read_file` or `write_file`, are checked again on use. Each transfer is in the audit log. |
| Reach files outside shared storage | Paths are resolved, symlinks included, and refused outside external storage. A zip of a folder doesn't follow links and leaves out `Android/`. Write tools are opt-in. See [Files](TOOLS.md#files). |
| Change things on an observe-only setup | `readOnly = true` lists and runs only read-only tools. |
| Call a tool you didn't mean to expose | `setDisabledTools` hides it from listing and calling; its resources and prompts disappear too. |
| Find the server | mDNS advertises version, auth, read-only and TLS flags, never the token. `/health` needs auth. |
| Exhaust resources | 4 MB body cap, 8 subscriptions per client, 8 calls waiting for input per client (64 in all), call timeouts, shell output caps. |

In the droid-mcp app:

- **All files** (Permissions, off by default, Android 11+) lets the file and download tools see what other apps saved in shared storage: documents, archives, backups, and the media folders some messengers keep under `Android/media/`. With "Allow file changes" on as well, the write tools can also change and delete those files, with the same approval as any risky action. The rest stays as it is: only shared storage, no private app data (`Android/data` stays closed to every app), and nothing written under `Android/`.
- **USB only** (Settings) binds `127.0.0.1`.
- **Without HTTPS**, joining a Wi-Fi or wired network the server hasn't served on pauses it until the user taps "Serve on this network" on Home. The network's name joins the trusted list, together with its fingerprint (router address, subnet, DNS domain). Android hides Wi-Fi names from background apps, for example after a reboot, so while the name is hidden a matching fingerprint counts as trusted. That's weaker than the name, since another network can use the same router address and subnet, so once the name shows it has to be on the trusted list itself; otherwise the server pauses and asks. Wired networks have no name and go by fingerprint only. Mobile data and the phone's own hotspot aren't paused. The server listens on every interface, so with several networks connected (a second Wi-Fi, Ethernet, or one with IPv6 only) each of them has to be trusted.
- **Trusted Wi-Fi only** serves on the trusted list and nowhere else, HTTPS or not.
- **Per computer**, each paired computer can be limited to read-only tools or a chosen list, and set to ask before risky calls, before every call, or only as the phone-wide setting says. The main token always has every enabled tool.
- **VPNs** (Tailscale and others): requests that arrive over a VPN, on its interface or any of its addresses (IPv6 included), get 403 unless Settings > Network > Tailscale and VPNs is on. A Wi-Fi that hands out addresses in Tailscale's range (carrier-grade NAT) is served as usual. Turning that setting off restarts the server, which drops clients already connected over a VPN. Before 0.18 the server answered on VPN interfaces like any other. With the setting on, anyone who can reach the phone over that VPN can try the token, so use it on a VPN you control.
- **Pairing through the browser** serves the only page that needs no token, and only for 5 minutes after the user opens it on the phone, over plain HTTP. Up to 3 pages wait at once and 10 may ask in all. The commands go once, to the one page whose code the user confirmed; the rest are turned away. Only that page can ask: the `Origin` must be the phone's own address, and an IP address, `localhost` or a `.local` name, so another website can't. As with any request over plain HTTP, someone who can read the network's traffic can read the token.
- **Active hours** pause the listener outside the chosen times, like the trusted Wi-Fi pause. **Stop when unused** turns the server off after a set time without a tool call, on a clock that keeps counting while the phone sleeps; a request that arrives after the limit is refused.
- **Screen control while an approval waits:** tools that tap, type or press notification buttons are refused while any approval or `ask_user` question waits, whatever the caller's approval level, so a model can't answer its own or another computer's request. A question can wait for up to an hour; the client that asked can take it back with `cancel_question`.
- **Remembered approvals** ("1 hour", "Always") don't cover a computer with its own approval level, and it isn't offered them.
- **The `.local` name** is answered over multicast DNS while the server serves HTTPS on Wi-Fi (Android 14+). It announces only the name and the phone's IPv4 address, and no token. Another device can claim the same name (mDNS has no authentication), so the app uses the name only with HTTPS, where a client that trusts the certificate refuses an impostor. Over plain HTTP, commands use the IP address.
- **Questions to the user.** What `ask_user` and `notify_user` show is written by the client's model, under the name of the computer it runs on. Don't type a password or a code into an answer: it goes to the model. The lock screen shows only that something waits, answering needs an unlocked phone, and a client can read only the answers to its own questions: the notification tools leave out what clients show, and removing a computer or replacing its token deletes them. Someone who may see the screen (`query_screen`, screenshots) can still read a question while it shows. These tools don't ask for approval first, and how much a client can send is limited.
- **Sharing to the computers.** The Share menu entry is open to every app, as Android requires, so any app on the phone can add an item, on screen. Only `content://` addresses are read, and none of the app's own, so another app can't have droid-mcp copy its own settings or keys to where a client could fetch them. A file must come with access granted by the sending app, which Android allows only to an app that can read it itself. When it comes without, droid-mcp could be reading it with its own permissions for an app that has none: photos and other media are then refused (Android 10+), and for the rest, such as contacts, and photos on Android 9, the Share screen asks before saving. As with approvals, screen control is refused while it asks, and taps count only once the question has been in front for a second with nothing covering it. Items are kept in private storage for 7 days, and every client with the share tools can fetch them. Treat shared text like any other text from the phone: see [Prompt injection](#prompt-injection).
- **Backups** (Settings > Backup) are encrypted with the user's password: PBKDF2-HMAC-SHA256 with 600,000 rounds and AES-256-GCM, with the header authenticated. Without the tick box they hold settings, trusted networks and approvals but no tokens and no private key. With it they hold the tokens and the HTTPS private key, so anyone with the file and the password can act as this phone's server. The app never uploads them anywhere.

> [!NOTE]
> Read-only means "changes nothing", not "harmless". Reading messages and taking silent screenshots are reads. Turn those tools off if a client shouldn't have them.

## Prompt injection

Web pages, messages, notifications, shared items, the clipboard and screen text can contain instructions for the model. droid-mcp returns them as data but can't stop a model from obeying. Two defenses:

- **Confirm on the phone:** `confirmToolCalls { request -> askUser(request) }` runs before every tool that changes something (`destructiveHint`) or reaches the internet (`openWorldHint`), since a fetched URL can carry data the model just read. The host app also refuses tools that tap, type, press notification buttons or draw overlays while an approval is waiting, so a model can't answer its own approval, and `invoke_notification_action` never acts on the host's own notifications. Decline, error or timeout returns `tool_call_declined` and the tool never runs. A confirmer that throws `ToolCallNotAnswered(reason)` (its prompt timed out, or couldn't be shown) gets `tool_call_declined: <reason>`, so clients and the audit log don't record a refusal the user never made.
- **Screen control is never pre-approved for good.** In the droid-mcp app, approvals can be remembered for an hour or always, but tools that tap, type or press notification buttons get at most an hour, with a warning in the dialog. Driving the screen reaches every app, so an agent allowed it could open a messaging app and press Send, getting around the approval on `send_message`. Entries saved by older versions are removed.
- **Calls ask every time.** In the droid-mcp app, `make_call` needs an OK on the phone for each call, even with "Ask before risky actions" off, and can't be remembered. The tool itself refuses emergency numbers, written with or without a `+`, short numbers the phone can't look up, and codes with `*` or `#`, which can change carrier settings such as call forwarding.
- **Confirm on the client:** `ToolCallConfirmer.viaClientElicitation(fallback)` asks the desktop user through MCP elicitation, for clients that support it. It catches a misled model, not a compromised client; for that, confirm on the phone.

- **Texts and pictures leave by MMS too.** `send_mms` can send a file from shared storage to any number, so it's approved like `send_message`, and a client without `send_message`, or without `read_file` for the file, can't use it. Pictures are re-encoded first, which drops location and other metadata; GIFs, videos, sound and contact cards go as they are.

## What the host app owns

- **The token.** Whoever sees it (in a QR code, say) has access.
- **Permissions.** The library never requests them; tools return an error without them. `make_call` is registered only once `CALL_PHONE` is granted, and health data is read only by the opt-in `health-connect` module.
- **Special access.** Accessibility, notification access, keyboard, Shizuku and root are broad. Any authenticated call gets that authority, so include only the modules you need. Shell tools are default-deny and have their own [safety controls](SHELL.md#safety).
- **The audit log**, if you use `droid-mcp-audit`. It stores call arguments (message text, names, paths) unencrypted in app-private storage for 7 days by default. `clear()` and `exportJson()` are yours to expose, or implement `AuditSink` yourself and keep nothing.
- **Notification history**, if you start `NotificationHistory` (off by default, also in the app). It keeps other apps' notifications for 24 hours, unencrypted in app-private storage. Codes for signing in are recognised by their wording, so one can slip through. Call `deleteExpired()` now and then (`start` does it too), or what is past its time stays in the file for a while; it is never returned.
- **Opening files from others.** `view_pdf` and the picture tools have Android's own decoders read the file inside your app's process. A crafted file that exploits one of them would run with your app's access, as in any app that shows such files. If you can't accept that for PDFs, turn `view_pdf` off; keeping Android's updates current closes known holes.

## Out of scope

- a malicious or compromised host app
- a caller that has the token (limit what it can reach with read-only mode, gating and confirmations)
- physical access to the device
- third-party dependencies (Shizuku, libsu, Room, BouncyCastle) beyond pinned versions

## Reporting a vulnerability

Open a private security advisory on GitHub, not a public issue.
