# Connecting clients

How a desktop MCP client reaches the phone's server. With the droid-mcp app, **Copy command** on the home screen does all of this for you; this page is for SDK hosts and client authors.

## Endpoint

The server speaks MCP 2026-07-28 over Streamable HTTP at `/mcp`. That revision has no `initialize` handshake and no sessions: each request stands alone. Clients that speak an older version (2024-11-05 to 2025-11-25) connect at the same address; see [Older clients](#older-clients).

| Request | Behavior |
|---|---|
| `POST /mcp` | JSON-RPC, one message per request. `Content-Type: application/json` (else 415), at most 4 MB (else 413). |
| `GET /mcp`, `DELETE /mcp` | 405. Notifications come through `subscriptions/listen` instead. |
| `GET /files/{id}`, `PUT /files/{id}` | Download or upload one file, at an address a tool gave out. See [File links](#file-links). |
| `GET /`, `POST /pair`, `POST /pair/answer` | The [browser pairing](#pairing-through-the-browser) page, only while its window is open; otherwise 404. No token. |
| `GET /health` | Tool count and read-only state. Needs the token. |

Every request is checked for (the last two only from 2026-07-28 clients):

1. **Origin.** A browser `Origin` not in `allowedOrigins` gets 403. Native clients send none.
2. **Token.** `Authorization: Bearer <token>`; missing or wrong gets 401.
3. **Headers.** `MCP-Protocol-Version` and `Mcp-Method` must be present and match the body, and so must `Mcp-Name` for `tools/call` and `prompts/get` (the name) and `resources/read` (the URI). Otherwise 400 with `-32020`; a version the server doesn't speak gets `-32022`. Values in the `=?base64?…?=` form are decoded first.
4. **Envelope.** `params._meta` must carry `io.modelcontextprotocol/protocolVersion` (matching the header) and `io.modelcontextprotocol/clientCapabilities`. Otherwise 400 with `-32602`.

`server/discover` describes the server: supported versions, capabilities and `serverInfo`. Every result carries `resultType`; lists, `resources/read` and `server/discover` also carry `ttlMs` and `cacheScope` (always `private`, since what a client sees depends on its token). An unknown method gets 404 with `-32601`.

Replies are plain JSON, except a `tools/call` whose tool reports progress while it runs: with a `progressToken` and `Accept: text/event-stream`, that reply is an event stream of `notifications/progress` ending with the result. Closing it cancels the call.

A tool that asks the user something while it runs (`elicit`, for clients that declare `elicitation` in their capabilities) uses a multi round-trip request: the `tools/call` result is `resultType: "input_required"` with the question under `inputRequests.elicitation` and an opaque `requestState`. The tool waits on the phone; the client asks its user, then sends the same `tools/call` again with `inputResponses.elicitation` and that `requestState`, and gets the result (or the next question). A `requestState` works once, only for the client it was issued to (its token's label) and with the same tool and arguments, and lapses when the tool's timeout runs out (5 minutes by default; `toolTimeout(...)` changes it) or after 10 minutes, whichever comes first; the tool then sees a cancel. Revoking or replacing that client's token does the same, and a tool that was disabled or taken from the client while it waited isn't resumed. A client can have 8 calls waiting at once; past that, the tool's question gets a cancel.

### Older clients

A client that opens with `initialize` is served the way its version expects: `initialize` agrees on 2025-11-25, 2025-06-18, 2025-03-26 or 2024-11-05 (or offers the newest of them), `ping` works, and tools, resources, prompts, completions and progress do too. Token, Origin, approvals and per-client limits apply as for any client. What they don't get:

- **Sessions.** No `Mcp-Session-Id` is issued, which these versions allow. Nothing is remembered between requests.
- **Questions from tools** (`elicit`). It returns null, as for any client without elicitation.
- **Notifications of changes.** `GET /mcp` is 405, and `initialize` advertises neither `listChanged` nor `subscribe`.
- **HTTP+SSE.** The separate transport from 2024-11-05 isn't served, only Streamable HTTP.

A request counts as an older client's only if its `_meta` names no protocol version, it has no `Mcp-Method` or `Mcp-Name` header (`initialize` aside), and `MCP-Protocol-Version` is absent or one of the versions above. Anything else must follow the 2026-07-28 rules, so where those headers are present they always match what runs. SDK hosts that call `McpProtocolImpl.handleMessage` themselves get 2026-07-28 only.

## Pairing through the browser

Saves retyping a token. In the app: Computers > Add a computer > "Connect through its browser". The phone shows an address; the page there shows a six-digit code, and once the user confirms on the phone that the codes match, the page shows the commands with a token only for that computer.

In the SDK, pass a `BrowserPairing` to `pairInBrowser(...)`:

```kotlin
val pairing = BrowserPairing()
val mcp = DroidMcp.builder().enableHttpServer(context = context).pairInBrowser(pairing).build()

pairing.open()                          // when the user asks; 5 minutes by default
pairing.requests.collect { show(it) }   // each has the code its page shows
pairing.approve(request.id) { listOf(BrowserPairing.Snippet("Claude Code", commandWith(mcp.pairClient("Laptop")))) }
```

It works over plain HTTP only. Over HTTPS a browser would warn about the phone's certificate, so use the one-line command from Home there. The limits are in [SECURITY.md](SECURITY.md).

## File links

`create_download_link`, `create_upload_link` and `get_shared_item` return a temporary URL, so a file of any type or size travels outside the JSON messages. `create_download_link` also packs a folder or several files into one zip. `command` in the result is a `curl` line for it, for a POSIX shell (Git Bash on Windows). It never contains the token but reads it from an environment variable, so set that before starting the client. The droid-mcp app has the command ready to copy, on Home and for each computer under Computers. Over HTTPS the line also uses the certificate the app's setup command saved as `~/droid-mcp.pem`.

```bash
export DROID_MCP_TOKEN='<the token this computer uses>'   # macOS, Linux, Git Bash
claude
```

```powershell
$env:DROID_MCP_TOKEN = '<the token this computer uses>'   # Windows PowerShell
claude
```

The variable lasts as long as that terminal. Every program started from it can read the token, so set it only where you start the client.

A client that knows its own token can also make the request itself.

- **Token.** The URL alone opens nothing: send the same `Authorization` header as for `/mcp`. Another client's token gets 404.
- **Lifetime.** 10 minutes. A download address works until then; an upload address takes one file. Addresses go away when the server stops or the client's token is revoked or replaced.
- **Resuming.** Downloads take a `Range` with one range, so `curl -C -` continues a broken one (leave out the check at the start of `command`, which refuses to replace a file). A file that changed since the link was made needs a new link.
- **Stalls.** A transfer that doesn't move for 60 s is ended.
- **How many.** A client can hold 1,000 addresses; past that the oldest stop working.
- **Uploads** need a `Content-Length` (else 411). The file appears under its name only once all of it has arrived; an interrupted upload leaves nothing behind.
- **Limits and approvals.** The tool is checked again when the address is used, so taking it from a client stops its links too. An approval covers handing out the address, for that one path.

Tools of your own can offer links with `offerTransfer(...)` from `io.droidmcp.core`; it returns null when the call didn't come over HTTP.

## Tokens

- **Generated:** without `enableHttpServer(token = ...)`, `build()` creates a random 32-byte token. It lasts as long as that `DroidMcp` instance. A token you pass in must be 16+ characters.
- **Rotate:** `rotateToken()` replaces it; the old one stops working at once.
- **Per client:** `pairClient(label)` issues a separate token and `revokeClient(label)` removes it. `restoreClient(...)` re-registers saved ones after a restart. Rotating the main token doesn't touch them.
- **Per-client approvals:** `confirmClientToolCalls({ tool, label -> ... }, confirmer)` decides per call whether to ask first, given the client's label (null in-process), instead of one rule for everyone (`confirmToolCalls`). Reads count too, so a rule can ask before an unfamiliar computer reads anything.
- **Per-client limits:** `restrictClientTools { label, tool -> ... }` decides which tools each client sees and can call (`label` is the pairing label, `"primary"` for the main token, or `"anonymous"`). Hidden tools are left out of `tools/list` and their resources and prompts; calling one returns an error with `tool_not_allowed`. Call `clientAccessChanged()` after changing the rules, so connected clients get `list_changed`. A policy that throws allows nothing.

## Live resources

Clients can subscribe to a resource and hear when it changes, instead of polling. `subscriptions/listen` (with `Accept: text/event-stream`) opens a stream for what `params.notifications` asks for: `toolsListChanged`, `promptsListChanged`, `resourcesListChanged`, and `resourceSubscriptions`, a list of URIs. The first message, `notifications/subscriptions/acknowledged`, says what the server agreed to: URIs this client can't read are left out, and one subscription watches at most 100. Then each change arrives as `notifications/resources/updated` (or `…/list_changed`), tagged with the subscription's id (the request's id) in `_meta["io.modelcontextprotocol/subscriptionId"]`, and the client reads it again. The client ends a subscription by closing the stream. The server ends one with a final response when it stops, when the client's token is revoked or replaced (including `restoreClient` with a new token for a known label), or when the client opens more than 8. A keep-alive comment comes every 25 s.

Two providers are made for this:

| URI | From | Changes when |
|---|---|---|
| `droidmcp://notifications/active` | `NotificationsReplyTools.resources(context)` | `NotificationListenerBus.changes` emits: a notification posts, updates or goes away |
| `droidmcp://sms/inbox` | `SmsTools.resources(context)` | `SmsTools.observeInbox(context) { ... }` fires |

The host connects the two: on each change, call `DroidMcp.notifyResourceUpdated(uri)`. The droid-mcp app does, collapsing bursts within 500 ms. Both resources are hidden from a client that can't see the matching tool (`list_notifications`, `read_messages`).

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

In the droid-mcp app, turn on HTTPS. On Home (and in each computer's sheet), the quickest way is one command for your shell: it saves the certificate in your home folder as `droid-mcp.pem`, adds the phone to Claude Code and starts Claude Code trusting it. Run it in the folder where you use Claude Code.

By hand: send the certificate to your computer ("Send certificate") and save it in your home folder as `droid-mcp.pem`. Either way, start Claude Code with it trusted from then on:

```bash
NODE_EXTRA_CA_CERTS="$HOME/droid-mcp.pem" claude          # macOS / Linux
$env:NODE_EXTRA_CA_CERTS = "$HOME\droid-mcp.pem"; claude  # Windows PowerShell
```

Use the `https://droid-mcp.local:8443/mcp` command from Home, or `https://localhost:8443/mcp` with `adb forward tcp:8443 tcp:8443`. An IP address fails the name check.

## Tailscale and other VPNs

The server listens on every interface, but `acceptConnectionsOn { localAddress -> ... }` can refuse requests by the phone address they arrived on, with 403 `Not served on this network`. A filter that throws refuses.

The droid-mcp app refuses requests that arrive over a VPN unless Settings > Network > Tailscale and VPNs is on. With it on, Home offers a VPN route that uses the phone's VPN address. For [Tailscale](https://tailscale.com), install it on both the phone and the computer and sign them in to the same tailnet; the phone's Tailscale address (100.64.0.0/10) is stable, so the app also puts it in the HTTPS certificate. Other VPNs work over HTTP, or over HTTPS with a client that doesn't check names, since their addresses change. The trusted Wi-Fi pause applies over a VPN too.

## Read-only mode

`enableHttpServer(readOnly = true)` lists only tools marked `readOnlyHint`. Calling another tool returns `isError: true` with "not available in read-only mode".
