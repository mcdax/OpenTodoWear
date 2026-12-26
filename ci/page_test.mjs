// Checks the page of the phone sign-in (app/src/main/assets/signin.html): its own AES-GCM (browsers offer
// WebCrypto only on https pages) must agree with a real implementation, and its scripts must parse.
// Usage: node ci/page_test.mjs
import assert from 'node:assert/strict'
import { createCipheriv, createDecipheriv, randomBytes } from 'node:crypto'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'

const html = readFileSync(new URL('../app/src/main/assets/signin.html', import.meta.url), 'utf8')
const scripts = [...html.matchAll(/<script>([\s\S]*?)<\/script>/g)].map(m => m[1])
assert.equal(scripts.length, 2)
for (const s of scripts) new vm.Script(s)
const Gcm = vm.runInThisContext(`${scripts[0]}; Gcm`)

const reference = {
  seal(key, nonce, plain) {
    const c = createCipheriv('aes-128-gcm', key, nonce)
    return Buffer.concat([nonce, c.update(plain), c.final(), c.getAuthTag()])
  },
  open(key, sealed) {
    const d = createDecipheriv('aes-128-gcm', key, sealed.subarray(0, 12))
    d.setAuthTag(sealed.subarray(-16))
    return Buffer.concat([d.update(sealed.subarray(12, -16)), d.final()])
  },
}

for (let length = 0; length <= 70; length++) {
  const key = randomBytes(16), nonce = randomBytes(12), plain = randomBytes(length)
  const sealed = Buffer.from(Gcm.seal(new Uint8Array(key), new Uint8Array(nonce), new Uint8Array(plain)))
  assert.deepEqual(sealed, reference.seal(key, nonce, plain), `seal, ${length} bytes`)
  assert.deepEqual(reference.open(key, sealed), plain)
  assert.deepEqual(Buffer.from(Gcm.open(new Uint8Array(key), new Uint8Array(sealed))), plain, `open, ${length} bytes`)
  sealed[sealed.length - 1 - (length % 16)] ^= 1
  assert.throws(() => Gcm.open(new Uint8Array(key), new Uint8Array(sealed)))
}
console.log('page_test: ok')
