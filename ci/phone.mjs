// Plays the phone for "Sign in on phone": loads the page the watch serves, checks it and sends the account through
// the page's own encryption. The connection goes through adb (nc on the watch), since the emulator's Wi-Fi cannot be
// reached from outside.
//
// Usage: node ci/phone.mjs <adb serial> <address from the code> '<{"server":...,"email":...,"password":...}>'
// Prints the watch's answer, e.g. {"state":"done"}.
import { execFileSync } from 'node:child_process'
import vm from 'node:vm'

const [serial, address, values] = process.argv.slice(2)
const url = new URL(address)
const key = new Uint8Array(Buffer.from(url.hash.slice(1), 'base64url'))

function http(method, path, body = '') {
  const request = `${method} ${path} HTTP/1.1\r\nHost: ${url.host}\r\nContent-Length: ${body.length}\r\n\r\n${body}`
  const answer = execFileSync('adb', ['-s', serial, 'shell', '-T', `nc ${url.hostname} ${url.port}`],
    { input: request, timeout: 60_000, maxBuffer: 1 << 24 })
  const end = answer.indexOf('\r\n\r\n')
  const status = Number(answer.subarray(0, end).toString().split(' ')[1])
  if (status !== 200) throw new Error(`${method} ${path}: ${status}`)
  return answer.subarray(end + 4).toString()
}

const page = http('GET', '/')
if (/\{\{\w+\}\}/.test(page)) throw new Error('the page has unfilled texts')
const scripts = [...page.matchAll(/<script>([\s\S]*?)<\/script>/g)].map(m => m[1])
for (const s of scripts) new vm.Script(s)
const Gcm = vm.runInThisContext(`${scripts[0]}; Gcm`)
const nonce = crypto.getRandomValues(new Uint8Array(12))
const sealed = Gcm.seal(key, nonce, new TextEncoder().encode(values))
const answer = http('POST', '/signin', Buffer.from(sealed).toString('base64'))
console.log(new TextDecoder().decode(Gcm.open(key, new Uint8Array(Buffer.from(answer, 'base64')))))
