import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import { Conversation, ENVELOPE_BYTES, PhoneError, RELAYS, ROUNDS, fromBase64, open, parseCode, seal } from '../../app/src/main/assets/signin/phone.js'
import { languages } from '../../app/src/main/assets/signin/texts.js'
import { startWatch } from './watch.mjs'

const KEY = 'AAECAwQFBgcICQoLDA0ODw'
const SID = 'EBESExQVFhcYGRobHB0eHw'

test('reads the codes of both ways and no others', () => {
  assert.deepEqual(parseCode(`#${KEY}`), { base: '', sid: 'local', key: fromBase64(KEY), ways: false, unlock: false, language: 'en' })
  assert.deepEqual(parseCode(`#b${SID}${KEY}u.de`), { base: 'https://relay02.opentodowear.mcdax.de', sid: SID, key: fromBase64(KEY), ways: false, unlock: true, language: 'de' })
  assert.equal(parseCode(`#b${SID}${KEY}`).unlock, false)
  for (const wrong of ['', '#', '#nonsense', `#z${SID}${KEY}`, `#${SID}${KEY}`, `#${KEY}x`, `#${KEY}.DE`]) assert.equal(parseCode(wrong), null, wrong)
})

test('app, page, headers and relay name the same addresses', () => {
  const read = name => readFileSync(new URL(`../../${name}`, import.meta.url), 'utf8')
  const inApp = [...read('app/src/main/java/de/mcdax/opentodowear/Dialogue.kt').matchAll(/^    Relay\('(\w)', "([^"]+)", "([^"]+)\/"\),$/gm)]
  assert.equal(inApp.length, 2)
  assert.deepEqual(Object.fromEntries(inApp.map(([, id, url]) => [id, url])), RELAYS)
  assert.deepEqual(/connect-src ([^;]+);/.exec(read('signin-page/_headers'))[1].split(' '), Object.values(RELAYS))
  const pages = inApp.map(([, , , page]) => page)
  assert.deepEqual(/"PAGE_ORIGINS": "([^"]+)"/.exec(read('relay/wrangler.jsonc'))[1].split(' '), pages)
  const [relay, page] = ['relay', 'signin-page'].map(dir => 'https://' + /"pattern": "([^"]+)"/.exec(read(`${dir}/wrangler.jsonc`))[1])
  assert.deepEqual([relay, page], [RELAYS.a, pages[0]])
})

test('seals like the watch (shared vectors)', () => {
  const vectors = JSON.parse(readFileSync(new URL('../../app/src/test/resources/signin-vectors.json', import.meta.url)))
  assert.ok(vectors.length >= 4)
  for (const v of vectors) {
    const envelope = seal(fromBase64(v.key), v.sid, v.kind, v.round, v.json, fromBase64(v.nonce))
    assert.equal(envelope.length, ENVELOPE_BYTES)
    assert.equal(createHash('sha256').update(envelope).digest('hex'), v.sha256)
    assert.equal(open(fromBase64(v.key), v.sid, v.kind, v.round, envelope), v.json)
  }
})

test('a message counts only for its round, its direction and its session, and unchanged', () => {
  const key = fromBase64(KEY)
  const envelope = seal(key, SID, 'a', 3, '{}')
  assert.equal(open(key, SID, 'a', 3, envelope), '{}')
  for (const [sid, kind, round] of [[SID, 'a', 4], [SID, 'q', 3], ['local', 'a', 3]]) assert.throws(() => open(key, sid, kind, round, envelope))
  envelope[2000] ^= 1
  assert.throws(() => open(key, SID, 'a', 3, envelope))
  assert.throws(() => seal(key, SID, 'q', 1, 'x'.repeat(ENVELOPE_BYTES)), e => e.kind === 'long')
})

test('all languages have the same texts', () => {
  assert.equal(Object.keys(languages).length, 16)
  for (const [name, texts] of Object.entries(languages)) {
    assert.deepEqual(Object.keys(texts), Object.keys(languages.en), name)
    for (const [key, text] of Object.entries(texts)) assert.ok(text.trim(), `${name}: ${key}`)
    assert.equal(parseCode(`#${KEY}.${name}`).language, name)
  }
})

/** A watch and a conversation whose clock and pauses pass at once. */
async function meet(t, answer, options = {}) {
  const watch = await startWatch(answer)
  t.after(watch.stop)
  let time = 0
  const code = { ...parseCode(new URL(watch.address()).hash), base: watch.base }
  const start = extra => new Conversation(code, { now: () => time, wait: async ms => { time += ms; await options.onWait?.(watch, time); await new Promise(setImmediate) }, ...extra })
  return { watch, start, talk: start() }
}

const kind = expected => e => e instanceof PhoneError && e.kind === expected

test('goes from round to round until the watch is done', async t => {
  const { watch, talk } = await meet(t, ({ code }) => code ? { state: 'done', message: '' } : { state: 'code', message: '' })
  assert.equal(await talk.resume(), null)
  assert.equal((await talk.ask({ server: 's', email: 'e', password: 'p' })).state, 'code')
  assert.equal(talk.finished, false)
  assert.equal((await talk.ask({ code: '123' })).state, 'done')
  assert.equal(talk.finished, true)
  assert.deepEqual(watch.asked, [{ server: 's', email: 'e', password: 'p' }, { code: '123' }])
})

test('sends the same question again after a lost connection, and the watch acts once', async t => {
  let drops = 2
  const { watch, talk } = await meet(t, () => ({ state: 'done' }), { onWait: w => { if (--drops <= 0) w.down = false } })
  watch.down = true
  assert.equal((await talk.ask({ token: 't' })).state, 'done')
  assert.equal(watch.asked.length, 1)
})

test('after a lost connection the answer to the question before comes first', async t => {
  const { watch, talk } = await meet(t, ({ password }) => ({ state: 'error', message: `no ${password}` }))
  const real = talk.fetch
  talk.fetch = async (...a) => { const r = await real(...a); if (a[1].method === 'POST') watch.down = true; return r }
  await assert.rejects(talk.ask({ password: 'one' }), kind('lost'))
  assert.equal(talk.asked, true)
  watch.down = false
  talk.fetch = real
  assert.equal((await talk.ask({ password: 'two' })).message, 'no one')
  assert.equal((await talk.ask({ password: 'two' })).message, 'no two')
  assert.equal(watch.asked.length, 2)
})

test('a question that never arrived is replaced by the new one', async t => {
  const { watch, talk } = await meet(t, () => ({ state: 'done' }))
  watch.down = true
  await assert.rejects(talk.ask({ password: 'one' }), kind('lost'))
  watch.down = false
  await talk.ask({ password: 'two' })
  assert.deepEqual(watch.asked, [{ password: 'two' }])
})

test('goes on after the page was loaded again', async t => {
  let answer, again
  // The watch answers only once the second page is there, or the first one might be through before its state is taken.
  const { talk, start } = await meet(t, () => new Promise(done => { answer = done }), { onWait: () => again && answer({ state: 'code' }) })
  const pending = talk.ask({ password: 'p' })
  while (!answer) await new Promise(done => setTimeout(done, 5))
  again = start({ saved: talk.state })
  assert.equal((await again.resume()).state, 'code')
  assert.equal(again.round, 2)
  await pending
  assert.equal(await start({ saved: again.state }).resume(), null)
})

test('looking for an earlier answer does not end a conversation that was started meanwhile', async t => {
  for (const status of [202, 409, 404]) {
    const { talk } = await meet(t, () => ({ state: 'code' }))
    const real = talk.fetch
    let found
    talk.fetch = () => new Promise(done => { found = done })
    const looking = talk.resume()
    talk.fetch = real
    await talk.ask({ password: 'p' })
    found(new Response(null, { status }))
    assert.equal(await looking, null)
    assert.equal(talk.round, 2)
  }
})

test('a second phone with the same code is turned away and ends it', async t => {
  const { watch, talk, start } = await meet(t, () => ({ state: 'code' }))
  await talk.ask({ password: 'p' })
  await assert.rejects(start().resume(), kind('taken'))
  const stranger = start({ saved: { ...start().state, round: 2 } })
  assert.equal((await stranger.ask({ code: '1' })).state, 'taken')
  await assert.rejects(talk.ask({ code: '2' }), kind('taken'))
  assert.equal(watch.asked.length, 1)
})

test('says why a code no longer works', async t => {
  const { watch, talk } = await meet(t, () => ({ state: 'done' }))
  for (const [status, why] of [[404, 'expired'], [410, 'ended'], [409, 'taken']]) {
    watch.status = status
    await assert.rejects(talk.resume(), kind(why))
  }
  watch.status = 500
  await assert.rejects(talk.ask({}), kind('lost'))
})

test('waits as long as the relay asks for, without counting it as lost', async t => {
  const { watch, talk } = await meet(t, () => ({ state: 'done' }), { onWait: (w, time) => { if (time >= 50_000) w.status = null } })
  watch.status = 429
  assert.equal((await talk.ask({})).state, 'done')
})

test('the last round and the time end it', async t => {
  const { talk, start } = await meet(t, () => ({ state: 'error', message: '' }))
  for (let n = 1; n < ROUNDS; n++) await talk.ask({ password: `${n}` })
  await assert.rejects(talk.ask({ password: 'last' }), kind('expired'))
  await assert.rejects(start({ saved: { ...talk.state, round: 1, asked: false, until: 0 } }).ask({}), kind('expired'))
})
