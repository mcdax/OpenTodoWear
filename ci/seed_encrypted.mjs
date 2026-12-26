// Adds a second account with end-to-end encryption to the throwaway server of ci/demo_server.sh, the way OpenTodo's
// own apps do it: the texts are sealed here, the server only ever sees cipher text.
//
// Usage: node ci/seed_encrypted.mjs http://localhost:8080
// Account: vault@example.com, password as for the demo account (ci/seed_server.py), passphrase below.
import { randomUUID, webcrypto } from 'node:crypto'

const EMAIL = 'vault@example.com'
const PASSWORD = 'opentodowear-demo'
const PASSPHRASE = 'grüne Äpfel im Winter'
const ITERATIONS = 600_000

const base = process.argv[2].replace(/\/$/, '')
const { subtle } = webcrypto
const utf8 = (text) => new TextEncoder().encode(text)
const base64 = (bytes) => Buffer.from(bytes).toString('base64url')

async function call(method, path, body, auth = {}) {
  const res = await fetch(`${base}/api/v1${path}`, {
    method, headers: { 'Content-Type': 'application/json', ...auth }, body: body && JSON.stringify(body),
  })
  const text = await res.text()
  if (!res.ok) throw new Error(`${method} ${path}: ${res.status} ${text}`)
  const cookie = res.headers.get('set-cookie')?.split(';')[0]
  return { json: text ? JSON.parse(text) : null, cookie }
}

// Only the first account of a server can sign up by itself; the demo account invites this one.
const owner = await call('POST', '/auth/login', { email: 'demo@example.com', password: PASSWORD })
const invite = await call('POST', '/invitations', { email: EMAIL }, { Cookie: owner.cookie })
const invitation = invite.json.link.split('/invite/')[1]
const { cookie } = await call('POST', '/auth/register', { email: EMAIL, name: 'Robin', password: PASSWORD, invitation })
const session = { Cookie: cookie }

const salt = webcrypto.getRandomValues(new Uint8Array(16))
const key = await subtle.generateKey({ name: 'AES-GCM', length: 256 }, true, ['encrypt', 'decrypt'])
const wrap = async (secret, iterations) => {
  const from = await subtle.importKey('raw', secret, 'PBKDF2', false, ['deriveKey'])
  const kek = await subtle.deriveKey({ name: 'PBKDF2', hash: 'SHA-256', salt, iterations }, from, { name: 'AES-KW', length: 256 }, false, ['wrapKey'])
  return base64(await subtle.wrapKey('raw', key, kek, 'AES-KW'))
}
await call('PUT', '/encryption/keys', {
  version: 1, kdf: 1, salt: base64(salt), iterations: ITERATIONS,
  wrappedByPassphrase: await wrap(utf8(PASSPHRASE.normalize('NFC')), ITERATIONS),
  // Nobody ever recovers this account, so the recovery key is thrown away.
  wrappedByRecovery: await wrap(webcrypto.getRandomValues(new Uint8Array(32)), ITERATIONS),
}, session)

const { json: me } = await call('GET', '/me', undefined, session)
const device = randomUUID()
const ops = []
let ts = Date.now() - 60_000

async function put(entity, fields, sealed) {
  const id = randomUUID()
  for (const [field, plain] of Object.entries(fields)) {
    let value = plain
    if (sealed.includes(field) && plain) {
      const iv = webcrypto.getRandomValues(new Uint8Array(12))
      const box = await subtle.encrypt({ name: 'AES-GCM', iv, additionalData: utf8(`${entity}\0${id}\0${field}`) }, key, utf8(plain))
      value = `enc:v1:${base64(Buffer.concat([iv, Buffer.from(box)]))}`
    }
    ops.push({ id: randomUUID(), entity, entityId: id, field, value, ts: ts++, device })
  }
  return id
}

const day = (n) => {
  const d = new Date()
  d.setDate(d.getDate() + n)
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}
const common = () => ({ position: ts, created_at: ts, deleted_at: null })
const project = (name, color) => put('project', { name, color, archived: false, ...common() }, ['name'])
const label = (name, color) => put('label', { name, color, ...common() }, ['name'])
const task = (title, more = {}) => put('task', {
  title, description: '', project_id: null, parent_id: null, priority: 4, due: null, labels: [], completed_at: null,
  created_by: me.user.id, ...common(), ...more,
}, ['title', 'description'])

const home = await project('Home', '#22a06b')
const health = await project('Health', '#e0533d')
const errand = await label('errand', '#f5a623')
await task('Call the lawyer', { priority: 1, due: { date: day(0), time: '17:00' }, description: 'Ask about the **deposit**.' })
await task('Pick up the test results', { project_id: health, priority: 2, due: { date: day(0) }, labels: [errand] })
await task('Water the plants', { project_id: home, due: { date: day(0) }, recurrence: 'every 3 days' })
await task('Book a check-up', { project_id: health, due: { date: day(3) } })
await task('Present for Jo')
await put('view', { name: 'Errands', query: '@errand & !##Home', color: '#14a3a8', ...common() }, ['name', 'query'])

const { json: token } = await call('POST', '/tokens', { name: 'seed' }, session)
const { json: answer } = await call('POST', '/sync', { device, cursor: 0, ops, features: ['invalid_ops'] }, { Authorization: `Bearer ${token.secret}` })
if (answer.rejected?.length) throw new Error(JSON.stringify(answer.rejected))
console.log('seeded the encrypted account')
if (process.env.SHOW_TOKEN) console.log(token.secret)
