// End-to-end MCP check (2026-07-28 and older clients) against a running droid-mcp server, the way a desktop client talks to it.
//
//   node scripts/e2e/smoke.mjs <url> <token>
//
// For HTTPS, trust the phone's certificate with NODE_EXTRA_CA_CERTS, as Claude Code does.
// On an emulator, set E2E_ADB to adb's path to also check that a new SMS reaches a subscribed
// client. Exits non-zero on the first failure. Needs Node 18+ (fetch).

import { spawnSync } from 'node:child_process'
import { randomBytes } from 'node:crypto'

const [url, token] = process.argv.slice(2)
if (!url || !token) {
  console.error('usage: node smoke.mjs <url> <token>')
  process.exit(2)
}

const VERSION = '2026-07-28'
let nextId = 1

function fail(message) {
  console.error(`FAIL ${message}`)
  process.exit(1)
}

function check(condition, message) {
  if (!condition) fail(message)
  console.log(`ok   ${message}`)
}

/** The headers and `_meta` envelope a 2026-07-28 client sends with every request. */
function envelope(method, params = {}) {
  const meta = {
    'io.modelcontextprotocol/protocolVersion': VERSION,
    'io.modelcontextprotocol/clientCapabilities': {},
    'io.modelcontextprotocol/clientInfo': { name: 'droid-mcp-e2e', version: '1' },
    ...(params._meta ?? {}),
  }
  const headers = {
    'content-type': 'application/json',
    accept: 'application/json, text/event-stream',
    'mcp-protocol-version': VERSION,
    'mcp-method': method,
  }
  const name = method === 'resources/read' ? params.uri : ['tools/call', 'prompts/get'].includes(method) ? params.name : undefined
  if (name !== undefined) headers['mcp-name'] = name
  return { headers, params: { ...params, _meta: meta } }
}

/** One JSON-RPC request. Returns the HTTP status, and the result or the error. */
async function send(method, params, { auth = token, allowError = false, raw = false, version } = {}) {
  const id = nextId++
  const { headers, params: wrapped } = raw ? { headers: { 'content-type': 'application/json' }, params } : envelope(method, params)
  // From 2025-06-18 on, a client names the agreed version on every request after initialize.
  if (raw && version >= '2025-06-18') headers['mcp-protocol-version'] = version
  if (auth) headers.authorization = `Bearer ${auth}`
  const body = { jsonrpc: '2.0', id, method, ...(wrapped === undefined ? {} : { params: wrapped }) }
  const res = await fetch(url, { method: 'POST', headers, body: JSON.stringify(body) })
  if (res.status === 401) return { status: res.status }
  const type = res.headers.get('content-type') ?? ''
  const text = await res.text()
  let message
  if (type.includes('text/event-stream')) {
    // A reply may come as an event stream; the response is the event carrying our id.
    message = text
      .split(/\r?\n/)
      .filter((line) => line.startsWith('data:'))
      .map((line) => JSON.parse(line.slice(5)))
      .find((m) => m.id === id)
  } else {
    message = JSON.parse(text)
  }
  if (!message) fail(`${method}: no response in ${text.slice(0, 200)}`)
  if (message.error && !allowError) fail(`${method}: ${res.status} ${JSON.stringify(message.error)}`)
  return { status: res.status, result: message.result, error: message.error, headers: res.headers }
}

const anonymous = await send('server/discover', {}, { auth: null })
check(anonymous.status === 401, `refuses a request without the token (${anonymous.status})`)
const wrong = await send('server/discover', {}, { auth: 'not-the-token' })
check(wrong.status === 401, `refuses a wrong token (${wrong.status})`)

// An older client: initialize, then plain requests without the envelope or the Mcp-* headers.
for (const version of ['2024-11-05', '2025-06-18']) {
  const legacyAnonymous = await send('initialize', { protocolVersion: version, capabilities: {} }, { raw: true, auth: null })
  check(legacyAnonymous.status === 401, `refuses a ${version} client without the token`)
  const init = await send('initialize', { protocolVersion: version, capabilities: {}, clientInfo: { name: 'old', version: '1' } }, { raw: true })
  check(init.result?.protocolVersion === version && !init.headers.get('mcp-session-id'), `a ${version} client can initialize`)
  const initialized = await fetch(url, {
    method: 'POST',
    headers: { 'content-type': 'application/json', authorization: `Bearer ${token}` },
    body: JSON.stringify({ jsonrpc: '2.0', method: 'notifications/initialized' }),
  })
  check(initialized.status === 202, 'notifications/initialized is accepted')
  const listed = await send('tools/list', undefined, { raw: true, version })
  check(listed.result?.tools?.length >= 20, `a ${version} client lists ${listed.result?.tools?.length} tools`)
  const called = await send('tools/call', { name: 'get_device_info', arguments: {} }, { raw: true, version })
  check(called.result && !called.result.isError, `a ${version} client calls a tool`)
}

const discover = await send('server/discover', {})
const serverInfo = discover.result?._meta?.['io.modelcontextprotocol/serverInfo']
check(serverInfo?.name, `server/discover: ${serverInfo?.name} ${serverInfo?.version}, protocol ${discover.result?.supportedVersions}`)
check(discover.result?.supportedVersions?.includes(VERSION), `speaks ${VERSION}`)
check(discover.result?.capabilities?.tools, 'server/discover: offers tools')
check(!discover.headers.get('mcp-session-id'), 'no session')

const tools = (await send('tools/list', {})).result
check(tools?.resultType === 'complete' && tools?.cacheScope === 'private', 'tools/list carries resultType and caching hints')
check(tools.tools.length >= 20, `tools/list: ${tools.tools.length} tools`)
const deviceInfo = tools.tools.find((t) => t.name === 'get_device_info')
check(deviceInfo, 'tools/list: has get_device_info')
check(deviceInfo.annotations?.readOnlyHint === true, 'get_device_info is marked read-only')

const call = (await send('tools/call', { name: 'get_device_info', arguments: {} })).result
check(call && !call.isError, 'tools/call get_device_info succeeds')
const info = call.structuredContent ?? JSON.parse(call.content?.[0]?.text ?? '{}')
check(typeof info.sdk_version === 'number' && info.sdk_version >= 28, `device: ${info.manufacturer} ${info.model}, API ${info.sdk_version}`)

/** Calls a tool that must succeed; returns its structured result and the content blocks. */
async function use(name, args = {}) {
  const { result } = await send('tools/call', { name, arguments: args })
  if (!result || result.isError) fail(`${name}: ${result?.content?.[0]?.text}`)
  return { ...result.structuredContent, content: result.content }
}

// Tools that load classes by name are the first to break in a minified build.
if (process.env.E2E_PICTURE) {
  const picture = { image_path: `/sdcard/Download/${process.env.E2E_PICTURE}` }
  const seen = await use('recognize_text', picture)
  check(/droid\s*mcp/i.test(seen.text ?? ''), `recognize_text reads the picture: ${JSON.stringify(seen.text)}`)
  await use('label_image', picture)
  await use('detect_faces', picture)
  check(true, 'label_image and detect_faces run')
  // Android files a pushed picture in the gallery by itself only on newer versions.
  const { results } = await use('search_media', { query: process.env.E2E_PICTURE, media_type: 'images' })
  if (results.length > 0) {
    const view = await use('view_media', { media_id: results[0].id })
    check(view.width > 0 && view.content.some((c) => c.type === 'image'), `view_media returns the picture (${view.width}x${view.height})`)
  } else {
    console.log('skipped view_media: the picture is not in the gallery')
  }
}
const qr = await use('generate_qr_code', { text: 'droid-mcp e2e' })
check(qr.content.some((c) => c.type === 'image'), 'generate_qr_code returns an image')

// Files both ways, through the temporary addresses.
{
  const file = { method: 'GET', headers: { authorization: `Bearer ${token}` } }
  const path = `/sdcard/Download/droid-mcp-e2e-${Date.now()}.bin`
  const bytes = randomBytes(5 * 1024 * 1024 + 17)
  const up = await use('create_upload_link', { path })
  check(new URL(up.url).origin === new URL(url).origin, 'the upload address is the one this client uses')
  const anonymousPut = await fetch(up.url, { method: 'PUT', body: bytes.subarray(0, 100) })
  check(anonymousPut.status === 401, `the address is refused without the token (${anonymousPut.status})`)
  const put = await fetch(up.url, { ...file, method: 'PUT', body: bytes })
  const saved = await put.json()
  check(put.status === 201 && saved.size_bytes === bytes.length, `uploads ${saved.size_bytes} bytes (${put.status})`)
  const again = await fetch(up.url, { ...file, method: 'PUT', body: bytes.subarray(0, 100) })
  check(again.status === 404, `an upload address works once (${again.status})`)
  const down = await use('create_download_link', { path })
  check(down.size_bytes === bytes.length, 'create_download_link knows the size')
  const got = Buffer.from(await (await fetch(down.url, file)).arrayBuffer())
  check(got.equals(bytes), 'downloads the same bytes')
  await use('delete_file', { path })
  const gone = await fetch(down.url, file)
  check(gone.status === 410, `a deleted file is gone (${gone.status})`)
}

// A folder and several files as one zip.
{
  const folder = `/sdcard/Download/droid-mcp-e2e-zip-${Date.now()}`
  await use('write_file', { path: `${folder}/a.txt`, content: 'first', create_dirs: true })
  await use('write_file', { path: `${folder}/sub/b.txt`, content: 'second', create_dirs: true })
  const down = await use('create_download_link', { path: folder })
  check(down.file_count === 2 && down.skipped === 0 && down.file_name.endsWith('.zip'), 'create_download_link offers a folder as a zip')
  const auth = { authorization: `Bearer ${token}` }
  const zip = Buffer.from(await (await fetch(down.url, { headers: auth })).arrayBuffer())
  check(zip.length === down.size_bytes && zip.includes('first') && zip.includes('second'), `downloads the zip (${zip.length} bytes)`)
  const rest = await fetch(down.url, { headers: { ...auth, range: 'bytes=100-' } })
  check(rest.status === 206 && Buffer.from(await rest.arrayBuffer()).equals(zip.subarray(100)), 'a broken zip download can be resumed')
  await use('delete_file', { path: `${folder}/sub/b.txt` })
  check((await fetch(down.url, { headers: auth })).status === 410, 'a zip with a deleted file is gone')
  await use('delete_file', { path: folder, recursive: true })
}

// Questions for the user. Nobody answers here, so it's asked, found again and taken back.
{
  const asked = await use('ask_user', { question: 'droid-mcp e2e?', options: ['Yes', 'No'], wait_seconds: 0 })
  check(asked.status === 'waiting' && asked.answer === null, 'ask_user returns while nobody has answered')
  check((await use('get_answer', { wait_seconds: 1 })).question_id === asked.question_id, 'get_answer finds the question')
  check((await use('cancel_question', { question_id: asked.question_id })).cancelled, 'cancel_question takes it back')
  check((await use('get_answer', { question_id: asked.question_id })).status === 'cancelled', 'and get_answer says so')
  check((await use('notify_user', { title: 'droid-mcp e2e' })).shown, 'notify_user shows a notification')
}

const free = await use('find_free_time', { start_date: '2030-01-07', day_start: '09:00', day_end: '17:00' })
check(Array.isArray(free.slots) && Array.isArray(free.all_day_events), `find_free_time finds ${free.count} gaps`)

// A document another app saved, which Android 11+ hides without "All files" access.
if (process.env.E2E_DOCUMENT) {
  const { files } = await use('search_downloads', { query: process.env.E2E_DOCUMENT })
  check(files.length === 1, 'search_downloads finds a document another app saved')
  const read = await use('read_file', { path: `/sdcard/Download/${process.env.E2E_DOCUMENT}` })
  check(JSON.stringify(read.content).includes('saved by another app'), 'read_file reads it')
}

// What was shared from another app: listed, fetched and deleted.
if (process.env.E2E_SHARED) {
  let shared
  for (let i = 0; i < 20 && !shared; i++) {
    if (i > 0) await new Promise((resolve) => setTimeout(resolve, 500))
    shared = (await use('list_shared_items')).items.find((s) => s.preview === process.env.E2E_SHARED)
  }
  check(shared?.kind === 'text' && shared.name === 'e2e', 'list_shared_items shows a link shared from another app')
  check((await use('get_shared_item', { id: shared.id })).text === process.env.E2E_SHARED, 'get_shared_item returns it')
  check((await use('delete_shared_items', { ids: [shared.id] })).deleted === 1, 'delete_shared_items deletes it')
}

const missing = await send('tools/call', { name: 'no_such_tool', arguments: {} }, { allowError: true })
check(missing.error || missing.result?.isError, 'an unknown tool is an error, not a crash')

const resources = (await send('resources/list', {})).result?.resources
check(Array.isArray(resources), `resources/list: ${resources?.length} resources`)

/** Opens a subscriptions/listen stream; resolves with a reader of its JSON messages. */
async function listen(notifications, signal) {
  const { headers, params } = envelope('subscriptions/listen', { notifications })
  headers.authorization = `Bearer ${token}`
  const id = nextId++
  const res = await fetch(url, {
    method: 'POST',
    headers,
    body: JSON.stringify({ jsonrpc: '2.0', id, method: 'subscriptions/listen', params }),
    signal,
  })
  check(res.ok && (res.headers.get('content-type') ?? '').includes('text/event-stream'), `subscriptions/listen opens a stream (${res.status})`)
  const reader = res.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  return async function next() {
    for (;;) {
      // Only whole lines: a data line can arrive in pieces.
      const end = buffer.indexOf('\n')
      if (end >= 0) {
        const line = buffer.slice(0, end).replace(/\r$/, '')
        buffer = buffer.slice(end + 1)
        if (line.startsWith('data:')) return JSON.parse(line.slice(5))
        continue
      }
      const { value, done } = await reader.read()
      if (done) return null
      buffer += decoder.decode(value, { stream: true })
    }
  }
}

// Live resources: a client can subscribe to be told when they change.
const live = resources.find((r) => r.uri.startsWith('droidmcp://notifications/') || r.uri.startsWith('droidmcp://sms/'))
if (discover.result?.capabilities?.resources?.subscribe && live) {
  const abort = new AbortController()
  const next = await listen({ resourceSubscriptions: [live.uri] }, abort.signal)
  const ack = await next()
  check(ack?.method === 'notifications/subscriptions/acknowledged', 'the subscription is acknowledged first')
  check(ack.params?.notifications?.resourceSubscriptions?.includes(live.uri), `subscribed to ${live.uri}`)
  abort.abort()
}

// A subscribed client hears about a new SMS (the emulator can receive one from adb).
const inbox = resources.find((r) => r.uri === 'droidmcp://sms/inbox')
if (process.env.E2E_ADB && inbox) {
  const abort = new AbortController()
  const next = await listen({ resourceSubscriptions: [inbox.uri] }, abort.signal)
  await next() // the acknowledgement
  const heard = (async () => {
    for (;;) {
      const message = await next()
      if (!message) return false
      if (message.method === 'notifications/resources/updated' && message.params?.uri === inbox.uri) return true
    }
  })().catch(() => false)
  const marker = `droid-mcp e2e ${Date.now()}`
  const sms = spawnSync(process.env.E2E_ADB, ['emu', 'sms', 'send', '5550100', marker], { encoding: 'utf8' })
  check(sms.status === 0, 'the emulator receives an SMS')
  // As long as the inbox check below waits: on a slow CI machine the messaging app starts late.
  let timer
  const timeout = new Promise((resolve) => { timer = setTimeout(() => resolve(false), 60000) })
  const updated = await Promise.race([heard, timeout])
  clearTimeout(timer) // or node stays up until it runs out
  abort.abort()
  check(updated, 'the subscriber gets notifications/resources/updated for the inbox')
  // The first update can come as the SMS arrives, before the messaging app files it in the inbox,
  // and another follows; a client reads again on each. On a slow CI machine that app's first start
  // alone can take over 10 s.
  let latest = ''
  let reply
  const deadline = Date.now() + 60000
  do {
    reply = await send('resources/read', { uri: inbox.uri })
    latest = reply.result?.contents?.[0]?.text ?? ''
    if (!latest.includes(marker)) await new Promise((resolve) => setTimeout(resolve, 500))
  } while (!latest.includes(marker) && Date.now() < deadline)
  if (!latest.includes(marker)) {
    // Ours to fix, or did Android never file it?
    const stored = spawnSync(process.env.E2E_ADB, ['shell', 'content query --uri content://sms/inbox --projection body'], { encoding: 'utf8' })
    console.error(`on the phone: ${stored.stdout}${stored.stderr}\nour answer: ${JSON.stringify(reply).slice(0, 1000)}`)
  }
  check(latest.includes(marker), 'the inbox resource shows the new message')
  const { conversations } = await use('list_conversations')
  const thread = conversations.find((c) => c.participants.some((p) => p.includes('5550100')))
  check(thread?.last_message?.body === marker && thread.is_group === false, 'list_conversations shows it as the last message')
  const { messages } = await use('read_messages', { thread_id: thread.thread_id, limit: 1 })
  check(messages[0]?.body === marker && messages[0].type === 'sms', 'read_messages reads the conversation')
}

const get = await fetch(url, { method: 'GET', headers: { authorization: `Bearer ${token}` } })
check(get.status === 405, `GET /mcp is gone (${get.status})`)

console.log('all checks passed')
