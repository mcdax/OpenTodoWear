// The phone's part of the conversation with the watch, see relay/PROTOCOL.md. Does not touch the page, so that Node can
// run it in tests.
import { gcm } from './gcm.js'

export const ROUNDS = 12
export const ENVELOPE_BYTES = 4096
export const LIFETIME_MS = 600_000

/** The only addresses the page sends to; the code names one of them. */
export const RELAYS = {
  a: 'https://relay01.opentodowear.mcdax.de',
  b: 'https://relay02.opentodowear.mcdax.de',
}

const NONCE = 12
const TAG = 16
const PROTOCOL = 'opentodowear-signin/v1'
const ENDS = new Set(['done', 'watch', 'denied', 'taken', 'refused', 'expired', 'limited', 'failed'])

export const toBase64 = bytes => btoa(String.fromCharCode(...bytes)).replaceAll('+', '-').replaceAll('/', '_').replace(/=+$/, '')
export const fromBase64 = text => Uint8Array.from(atob(text.replaceAll('-', '+').replaceAll('_', '/')), c => c.charCodeAt(0))

/**
 * What the code says after "#", or null if it is not one of ours. Without a relay the watch itself served the page.
 * The last character of the key has four bits to spare. One of them says that the watch can tell how one signs in to a
 * server; those of apps up to 0.5.0 are zero.
 * @returns {{ base: string, sid: string, key: Uint8Array, ways: boolean, unlock: boolean, language: string } | null}
 */
export function parseCode(fragment, relays = RELAYS) {
  const match = /^#?(?:([a-z])([\w-]{22}))?([\w-]{22})(u)?(?:\.([a-z]{2,3}))?$/.exec(fragment)
  if (!match) return null
  const [, relay, sid, key, unlock, language] = match
  if (relay && !Object.hasOwn(relays, relay)) return null
  return { base: relay ? relays[relay] : '', sid: sid ?? 'local', key: fromBase64(key), ways: 'BRhx'.includes(key.at(-1)), unlock: !!unlock, language: language ?? 'en' }
}

const aad = (sid, kind, round) => new TextEncoder().encode(`${PROTOCOL}|${sid}|${kind}|${round}`)

/** nonce | AES-128-GCM(length, JSON, zeros) | tag, always of the same size. */
export function seal(key, sid, kind, round, text, nonce = crypto.getRandomValues(new Uint8Array(NONCE))) {
  const json = new TextEncoder().encode(text)
  const plain = new Uint8Array(ENVELOPE_BYTES - NONCE - TAG)
  if (json.length > plain.length - 2) throw new PhoneError('long')
  new DataView(plain.buffer).setUint16(0, json.length)
  plain.set(json, 2)
  const out = new Uint8Array(ENVELOPE_BYTES)
  out.set(nonce)
  out.set(gcm(key, nonce, aad(sid, kind, round)).encrypt(plain), NONCE)
  return out
}

/** Throws if the message was not made with this key for this round. */
export function open(key, sid, kind, round, envelope) {
  if (envelope.length !== ENVELOPE_BYTES) throw new Error('wrong size')
  const plain = gcm(key, envelope.slice(0, NONCE), aad(sid, kind, round)).decrypt(envelope.slice(NONCE))
  const length = new DataView(plain.buffer, plain.byteOffset).getUint16(0)
  if (length > plain.length - 2) throw new Error('wrong length')
  return new TextDecoder().decode(plain.slice(2, 2 + length))
}

/**
 * Why a question got no answer. lost: no connection, the same page can try again; long: what was entered does not fit.
 * All others are the end of this code: expired, ended (no longer shown on the watch), taken (another phone was first).
 */
export class PhoneError extends Error {
  constructor(kind) {
    super(kind)
    this.kind = kind
  }

  get last() { return this.kind !== 'lost' && this.kind !== 'long' }
}

const pause = ms => new Promise(done => setTimeout(done, ms))

/**
 * One conversation. [saved] is what [state] gave before the page was loaded again; [onChange] is called whenever it is
 * worth saving. It holds nothing that was entered.
 */
export class Conversation {
  constructor(code, { saved, onChange = () => {}, fetch = (...a) => globalThis.fetch(...a), wait = pause, visible = async () => {}, now = Date.now, patience = 30_000 } = {}) {
    Object.assign(this, { code, onChange, fetch, wait, visible, now, patience })
    this.phone = saved?.phone ?? toBase64(crypto.getRandomValues(new Uint8Array(16)))
    this.round = saved?.round ?? 1
    /** A question of this round may have reached the watch. */
    this.asked = saved?.asked ?? false
    this.until = saved?.until ?? now() + LIFETIME_MS
    this.finished = false
  }

  get state() { return { phone: this.phone, round: this.round, asked: this.asked, until: this.until } }

  /** For a page that has just been loaded: the answer to a question asked before, or null if there is none to wait for. */
  async resume() {
    const { asked, round } = this
    let status
    try {
      ({ status } = await this.#get())
    } catch {
      // Without a connection the form is still of use; sending it finds out.
      return null
    }
    // The form was sent meanwhile: that question goes its own way, and what was found is no longer true.
    if (!asked && (this.asked || this.round !== round)) return null
    if (status === 204) {
      if (asked) this.#asked(false)
      return null
    }
    if (status === 200 || status === 202) {
      if (asked) return this.#answer()
      throw new PhoneError('taken')
    }
    this.#check(status)
    return null
  }

  /** Sends [values] and waits for what the watch says: { state, message }. */
  async ask(values) {
    if (this.round > ROUNDS) throw new PhoneError('expired')
    if (this.asked) {
      // The question before got no answer in time. If it arrived after all, its answer comes first.
      const { status } = await this.#retry(() => this.#get())
      if (status === 200 || status === 202) return this.#answer()
      if (status !== 204) this.#check(status, true)
    }
    const envelope = seal(this.code.key, this.code.sid, 'q', this.round, JSON.stringify({ phone: this.phone, ...values }))
    this.#asked(true)
    await this.#post(envelope)
    return this.#answer(envelope)
  }

  async #post(envelope) {
    const { status } = await this.#retry(() => this.#request({ method: 'POST', headers: { 'Content-Type': 'application/octet-stream' }, body: envelope }))
    if (status !== 202) this.#check(status, true)
  }

  /** [envelope]: to send once more should the question be gone. */
  async #answer(envelope) {
    while (true) {
      const response = await this.#retry(() => this.#get())
      if (response.status === 200) return this.#opened(response.body)
      if (response.status === 204) {
        if (!envelope) {
          this.#asked(false)
          throw new PhoneError('lost')
        }
        await this.#post(envelope)
      } else if (response.status !== 202) this.#check(response.status, true)
      await this.wait(1_000)
      await this.visible()
    }
  }

  #opened(envelope) {
    let answer
    try {
      answer = JSON.parse(open(this.code.key, this.code.sid, 'a', this.round, envelope))
    } catch {
      throw new PhoneError('ended')
    }
    this.finished = ENDS.has(answer.state)
    if (!this.finished && this.round >= ROUNDS) throw new PhoneError('expired')
    this.round++
    this.#asked(false)
    return answer
  }

  #asked(value) {
    this.asked = value
    this.onChange()
  }

  #get() { return this.#request({}) }

  async #request(options) {
    const url = `${this.code.base}/v1/sessions/${this.code.sid}/rounds/${this.round}`
    const response = await this.fetch(url, { cache: 'no-store', credentials: 'omit', referrerPolicy: 'no-referrer', redirect: 'error', signal: AbortSignal.timeout(10_000), ...options })
    const body = new Uint8Array(await response.arrayBuffer())
    return { status: response.status, body, after: Number(response.headers.get('Retry-After')) || 0 }
  }

  /** Until there is an answer that says something about the conversation; gives up when the connection stays away. */
  async #retry(request) {
    let since = this.now()
    for (let delay = 500; ; delay = Math.min(delay * 2, 5_000)) {
      if (this.now() >= this.until) throw new PhoneError('expired')
      let limited = 0
      try {
        const response = await request()
        if (response.status !== 408 && response.status !== 429 && response.status < 500) return response
        if (response.status === 429) limited = Math.min(response.after || 10, 60) * 1_000
      } catch {
        // No connection, or none in time.
      }
      // Being asked to wait is not a lost connection.
      if (limited) since = this.now() + limited
      else if (this.now() - since >= this.patience) throw new PhoneError('lost')
      await this.wait(limited || delay)
      await this.visible()
    }
  }

  /** [asking]: 204 and the like are no answer to a question that was sent. */
  #check(status, asking = false) {
    if (status === 404) throw new PhoneError('expired')
    if (status === 409) throw new PhoneError('taken')
    if (status === 410 || status === 403) throw new PhoneError('ended')
    if (asking) throw new PhoneError('lost')
  }
}
