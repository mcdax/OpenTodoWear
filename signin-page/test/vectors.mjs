// Writes the vectors page and app are both tested with. Only needed when the format changes.
import { createHash } from 'node:crypto'
import { writeFileSync } from 'node:fs'
import { fromBase64, seal } from '../../app/src/main/assets/signin/phone.js'

const key = 'AAECAwQFBgcICQoLDA0ODw'
const sid = 'EBESExQVFhcYGRobHB0eHw'
const nonce = 'ICEiIyQlJicoKSor'
const vectors = [
  { sid, kind: 'q', round: 1, json: '{"phone":"p","server":"todo.example","email":"a@b.example","password":"Grüße 🔑"}' },
  { sid, kind: 'a', round: 1, json: '{"state":"code"}' },
  { sid: 'local', kind: 'q', round: 12, json: '{"skip":true}' },
  { sid: 'local', kind: 'a', round: 12, json: '' },
].map(v => ({ key, nonce, ...v, sha256: createHash('sha256').update(seal(fromBase64(key), v.sid, v.kind, v.round, v.json, fromBase64(nonce))).digest('hex') }))
writeFileSync(new URL('../../app/src/test/resources/signin-vectors.json', import.meta.url), JSON.stringify(vectors, null, 2) + '\n')
