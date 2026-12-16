# Connecting clients

How a desktop MCP client reaches the phone's server. With the droid-mcp app, **Copy command** on the home screen does all of this for you; this page is for SDK hosts and client authors.

## Endpoint

The server speaks MCP Streamable HTTP at `/mcp` (protocol 2025-11-25, 2025-06-18, 2025-03-26, 2024-11-05).

| Request | Behavior |
|---|---|
| `POST /mcp` | JSON-RPC. `Content-Type: application/json` (else 415), at most 4 MB (else 413). |
| `GET /mcp` | The session's event stream for `list_changed` notifications. Needs `Accept: text/event-stream` and a session ID. |
| `DELETE /mcp` | Ends the session. |
| `GET /health` | Tool count and read-only state. Needs the token. |

Every request is checked for:

1. **Origin.** A browser `Origin` not in `allowedOrigins` gets 403. Native clients send none.
2. **Protocol version.** An unsupported `MCP-Protocol-Version` gets 400.
3. **Token.** `Authorization: Bearer <token>`; missing or wrong gets 401.
4. **Session.** `initialize` returns `Mcp-Session-Id`; send it on every later request. Missing gets 400; unknown, or issued to another token, gets 404.

Replies are plain JSON, except a `tools/call` whose tool reports progress or asks for input while it runs. That reply is an event stream, if the client accepts `text/event-stream`. The `GET /mcp` stream sends a keep-alive every 25 s; opening a second one closes the first.

## Tokens

- **Generated:** without `enableHttpServer(token = ...)`, `build()` creates a random 32-byte token. It lasts as long as that `DroidMcp` instance. A token you pass in must be 16+ characters.
- **Rotate:** `rotateToken()` replaces it; the old one stops working at once.
- **Per client:** `pairClient(label)` issues a separate token and `revokeClient(label)` removes it. `restoreClient(...)` re-registers saved ones after a restart. Rotating the main token doesn't touch them.
- **Per-client limits:** `restrictClientTools { label, tool -> ... }` decides which tools each client sees and can call (`label` is the pairing label, `"primary"` for the main token, or `"anonymous"`). Hidden tools are left out of `tools/list` and their resources and prompts; calling one returns an error with `tool_not_allowed`. Call `clientAccessChanged()` after changing the rules, so connected clients get `list_changed`. A policy that throws allows nothing.

## Discovery

With an Android `Context`, the server advertises `_mcp._tcp` over mDNS as `droid-mcp-<model>`. TXT records hold `version`, `auth`, `readonly` and `tls`. The token is never broadcast.

With HTTPS on, the droid-mcp app also answers to a name on Wi-Fi, `droid-mcp.local` by default (Settings > Network), so the address in a client's config survives the router handing out a new IP. Only with HTTPS: anyone on a network can answer for a `.local` name, and only the certificate proves to the computer that it reached your phone. It needs Android 14 or later, where the system's mDNS service shares its port with apps. Before using the name, the app checks that no other device on the network has it, and if one does, asks you to pick another. macOS, iOS, Linux with Avahi and Windows 10+ resolve `.local` names. WSL 2, some corporate networks and VPNs don't: there, switch Home to "Use the IP address instead".

## TLS

`enableTls(config)` serves HTTPS on port 8443 instead of plain HTTP. The opt-in `droid-mcp-tls` module makes and keeps a self-signed certificate:

```kotlin
val tls = SelfSignedCert.loadOrCreate(File(context.filesDir, "droid-mcp-tls.p12"))
DroidMcp.builder().enableHttpServer(context = context).enableTls(tls)
```

Clients can't check a self-signed certificate against a CA, so they pin its SHA-256 fingerprint (`DroidMcp.tlsFingerprint`, colon-separated hex). The same keystore file keeps the same fingerprint.

Clients that don't pin, Node-based ones such as Claude Code included, can trust the certificate itself: `TlsConfig.certificatePem` is the certificate in PEM. They still check that the host name matches, so pass the names clients will use:

```kotlin
SelfSignedCert.loadOrCreate(file, dnsNames = listOf("localhost", "droid-mcp.local"), ipAddresses = listOf("127.0.0.1"))
```

A stored certificate that's missing a requested name is replaced, which changes its fingerprint. Wi-Fi IP addresses change, so connect by name (or over USB to `localhost`) rather than putting the IP in the certificate.

### Claude Code over HTTPS

In the droid-mcp app, turn on HTTPS, then on Home send the certificate to your computer ("Send certificate") and save it in your home folder as `droid-mcp.pem`. Start Claude Code with it trusted:

```bash
NODE_EXTRA_CA_CERTS="$HOME/droid-mcp.pem" claude          # macOS / Linux
$env:NODE_EXTRA_CA_CERTS = "$HOME\droid-mcp.pem"; claude  # Windows PowerShell
```

Use the `https://droid-mcp.local:8443/mcp` command from Home, or `https://localhost:8443/mcp` with `adb forward tcp:8443 tcp:8443`. An IP address fails the name check.

## Read-only mode

`enableHttpServer(readOnly = true)` lists only tools marked `readOnlyHint`. Calling another tool returns `isError: true` with "not available in read-only mode".
