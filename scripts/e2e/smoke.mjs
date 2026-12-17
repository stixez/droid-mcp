// End-to-end MCP check against a running droid-mcp server, the way a desktop client talks to it.
//
//   node scripts/e2e/smoke.mjs <url> <token>
//
// For HTTPS, trust the phone's certificate with NODE_EXTRA_CA_CERTS, as Claude Code does.
// On an emulator, set E2E_ADB to adb's path to also check that a new SMS reaches a subscribed
// client. Exits non-zero on the first failure. Needs Node 18+ (fetch).

import { spawnSync } from 'node:child_process'

const [url, token] = process.argv.slice(2)
if (!url || !token) {
  console.error('usage: node smoke.mjs <url> <token>')
  process.exit(2)
}

let session = null
let nextId = 1

function fail(message) {
  console.error(`FAIL ${message}`)
  process.exit(1)
}

function check(condition, message) {
  if (!condition) fail(message)
  console.log(`ok   ${message}`)
}

/** One JSON-RPC message. Returns the HTTP status, and for requests the result or the error. */
async function send(method, params, { notify = false, auth = token, allowError = false } = {}) {
  const headers = {
    'content-type': 'application/json',
    accept: 'application/json, text/event-stream',
  }
  if (auth) headers.authorization = `Bearer ${auth}`
  if (session) headers['mcp-session-id'] = session
  const id = notify ? undefined : nextId++
  const body = { jsonrpc: '2.0', method, ...(params === undefined ? {} : { params }), ...(notify ? {} : { id }) }
  const res = await fetch(url, { method: 'POST', headers, body: JSON.stringify(body) })
  if (notify || !res.ok) return { status: res.status }
  session ??= res.headers.get('mcp-session-id')
  const type = res.headers.get('content-type') ?? ''
  const text = await res.text()
  let message
  if (type.includes('text/event-stream')) {
    // Streamable HTTP may answer with an event stream; the response is the event carrying our id.
    message = text
      .split(/\r?\n/)
      .filter((line) => line.startsWith('data:'))
      .map((line) => JSON.parse(line.slice(5)))
      .find((m) => m.id === id)
  } else {
    message = JSON.parse(text)
  }
  if (!message) fail(`${method}: no response in ${text.slice(0, 200)}`)
  if (message.error && !allowError) fail(`${method}: ${JSON.stringify(message.error)}`)
  return { status: res.status, result: message.result, error: message.error }
}

const anonymous = await send('initialize', {}, { auth: null })
check(anonymous.status === 401, `refuses a request without the token (${anonymous.status})`)
const wrong = await send('initialize', {}, { auth: 'not-the-token' })
check(wrong.status === 401, `refuses a wrong token (${wrong.status})`)

const init = await send('initialize', {
  protocolVersion: '2025-06-18',
  capabilities: {},
  clientInfo: { name: 'droid-mcp-e2e', version: '1' },
})
check(init.result?.serverInfo?.name, `initialize: ${init.result?.serverInfo?.name} ${init.result?.serverInfo?.version}, protocol ${init.result?.protocolVersion}`)
check(init.result?.capabilities?.tools, 'initialize: offers tools')
check(session, 'initialize: starts a session')

const initialized = await send('notifications/initialized', undefined, { notify: true })
check(initialized.status === 202 || initialized.status === 200, `notifications/initialized accepted (${initialized.status})`)

check((await send('ping')).result !== undefined, 'ping')

const tools = (await send('tools/list')).result?.tools ?? []
check(tools.length >= 20, `tools/list: ${tools.length} tools`)
const deviceInfo = tools.find((t) => t.name === 'get_device_info')
check(deviceInfo, 'tools/list: has get_device_info')
check(deviceInfo.annotations?.readOnlyHint === true, 'get_device_info is marked read-only')

const call = (await send('tools/call', { name: 'get_device_info', arguments: {} })).result
check(call && !call.isError, 'tools/call get_device_info succeeds')
const info = call.structuredContent ?? JSON.parse(call.content?.[0]?.text ?? '{}')
check(typeof info.sdk_version === 'number' && info.sdk_version >= 28, `device: ${info.manufacturer} ${info.model}, API ${info.sdk_version}`)

const missing = await send('tools/call', { name: 'no_such_tool', arguments: {} }, { allowError: true })
check(missing.error || missing.result?.isError, 'an unknown tool is an error, not a crash')

const resources = (await send('resources/list')).result?.resources
check(Array.isArray(resources), `resources/list: ${resources?.length} resources`)

// Live resources: a client can subscribe to be told when they change.
const live = resources.find((r) => r.uri.startsWith('droidmcp://notifications/') || r.uri.startsWith('droidmcp://sms/'))
if (init.result?.capabilities?.resources?.subscribe && live) {
  check((await send('resources/subscribe', { uri: live.uri })).result !== undefined, `resources/subscribe ${live.uri}`)
  check((await send('resources/unsubscribe', { uri: live.uri })).result !== undefined, `resources/unsubscribe ${live.uri}`)
}

// A subscribed client hears about a new SMS (the emulator can receive one from adb).
const inbox = resources.find((r) => r.uri === 'droidmcp://sms/inbox')
if (process.env.E2E_ADB && inbox) {
  const abort = new AbortController()
  const stream = await fetch(url, {
    method: 'GET',
    headers: { accept: 'text/event-stream', authorization: `Bearer ${token}`, 'mcp-session-id': session },
    signal: abort.signal,
  })
  check(stream.ok, `opens the event stream (${stream.status})`)
  await send('resources/subscribe', { uri: inbox.uri })
  const heard = (async () => {
    const reader = stream.body.getReader()
    const decoder = new TextDecoder()
    let seen = ''
    for (;;) {
      const { value, done } = await reader.read()
      if (done) return false
      seen += decoder.decode(value, { stream: true })
      if (seen.includes('notifications/resources/updated') && seen.includes(inbox.uri)) return true
    }
  })().catch(() => false)
  const marker = `droid-mcp e2e ${Date.now()}`
  const sms = spawnSync(process.env.E2E_ADB, ['emu', 'sms', 'send', '5550100', marker], { encoding: 'utf8' })
  check(sms.status === 0, 'the emulator receives an SMS')
  const timeout = new Promise((resolve) => setTimeout(() => resolve(false), 20000))
  const updated = await Promise.race([heard, timeout])
  abort.abort()
  check(updated, 'the subscriber gets notifications/resources/updated for the inbox')
  await send('resources/unsubscribe', { uri: inbox.uri })
  // The first update can come as the SMS arrives, before the messaging app files it in the inbox,
  // and another follows; a client reads again on each, so allow a few seconds.
  let latest = ''
  for (let i = 0; i < 20 && !latest.includes(marker); i++) {
    if (i > 0) await new Promise((resolve) => setTimeout(resolve, 500))
    latest = (await send('resources/read', { uri: inbox.uri })).result?.contents?.[0]?.text ?? ''
  }
  check(latest.includes(marker), 'the inbox resource shows the new message')
}

const closed = await fetch(url, { method: 'DELETE', headers: { authorization: `Bearer ${token}`, 'mcp-session-id': session } })
check(closed.status < 300, `ending the session (${closed.status})`)

console.log('all checks passed')
