// A watch on the same Wi-Fi for tests: serves the page and answers by the rules of relay/PROTOCOL.md.
import { createServer } from 'node:http'
import { createHash } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import { ENVELOPE_BYTES, open, seal, toBase64 } from '../../app/src/main/assets/signin/phone.js'

const TYPES = { html: 'text/html', css: 'text/css', js: 'text/javascript' }
const PAGE = new URL('../../app/src/main/assets/signin/', import.meta.url)
const ENDS = ['done', 'watch', 'denied', 'taken', 'refused', 'expired', 'limited', 'failed']

export const marked = key => key.slice(0, -1) + { A: 'B', Q: 'R', g: 'h', w: 'x' }[key.at(-1)]

/** [answer]: what the watch says to { values, round }; may be a promise. */
export async function startWatch(answer) {
  const key = crypto.getRandomValues(new Uint8Array(16))
  const watch = { asked: [], down: false, status: null, rounds: new Map(), phone: null, over: false }
  const server = createServer(async (request, response) => {
    const send = (status, body = '', type = 'application/octet-stream') => response.writeHead(status, {
      'Content-Type': type, 'Cache-Control': 'no-store',
      'Content-Security-Policy': "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src data:; base-uri 'none'; form-action 'none'",
    }).end(body)
    const round = Number(/^\/v1\/sessions\/local\/rounds\/(\d+)$/.exec(request.url)?.[1])
    if (!round) {
      const name = request.url === '/' ? 'index.html' : request.url.slice(1)
      return readFile(new URL(name, PAGE)).then(body => send(200, body, TYPES[name.split('.').pop()]), () => send(404))
    }
    const chunks = []
    for await (const chunk of request) chunks.push(chunk)
    if (watch.down) return response.destroy()
    if (watch.status) return send(watch.status)
    const current = watch.rounds.get(round)
    const next = !watch.over && round === watch.rounds.size + 1 && (round === 1 || watch.rounds.get(round - 1).envelope)
    if (request.method === 'GET') return current ? current.envelope ? send(200, current.envelope) : send(202) : send(next ? 204 : 409)
    const body = new Uint8Array(Buffer.concat(chunks))
    if (body.length !== ENVELOPE_BYTES) return send(400)
    const digest = createHash('sha256').update(body).digest('hex')
    if (current) return send(current.digest === digest ? 202 : 409)
    if (!next) return send(409)
    const { phone, ...values } = JSON.parse(open(key, 'local', 'q', round, body))
    const entry = { digest }
    watch.rounds.set(round, entry)
    const finish = result => {
      if (ENDS.includes(result.state)) watch.over = true
      entry.envelope = seal(key, 'local', 'a', round, JSON.stringify(result))
    }
    watch.phone ??= phone
    if (watch.phone !== phone) finish({ state: 'taken' })
    else {
      watch.asked.push(values)
      Promise.resolve(answer(values, round)).then(finish)
    }
    send(202)
  })
  await new Promise(done => server.listen(0, '127.0.0.1', done))
  const base = `http://127.0.0.1:${server.address().port}`
  return Object.assign(watch, {
    base, key,
    /** [ways]: of a watch that can tell how one signs in to a server; marked in the last character of the key. */
    address: (extra = '', ways = false) => `${base}/#${ways ? marked(toBase64(key)) : toBase64(key)}${extra}`,
    stop: () => { server.closeAllConnections(); server.close() },
  })
}
