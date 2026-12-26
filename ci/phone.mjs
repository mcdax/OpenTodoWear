// Plays the phone for "Sign in on phone": loads the page the watch serves, checks it and sends the account through
// the page's own encryption. The connection goes through adb (nc on the watch), since the emulator's Wi-Fi cannot be
// reached from outside.
//
// Usage: node ci/phone.mjs <adb serial> <address from the code> '<{"server":...,"email":...,"password":...}>' ['<{"passphrase":...}>']
// Prints the watch's answer, e.g. {"state":"done"}.
import { spawn } from 'node:child_process'
import vm from 'node:vm'

const [serial, address, ...requests] = process.argv.slice(2)
const url = new URL(address)
const key = new Uint8Array(Buffer.from(url.hash.slice(1), 'base64url'))

// nc's input stays open until the whole answer is there: on Android 11 nc quits as soon as its input ends and cuts the
// answer off.
function http(method, path, body = '') {
  return new Promise((resolve, reject) => {
    const nc = spawn('adb', ['-s', serial, 'shell', '-T', `nc ${url.hostname} ${url.port}`])
    let answer = Buffer.alloc(0)
    let errors = ''
    const finish = (error, text) => {
      clearTimeout(timer)
      nc.kill()
      error ? reject(new Error(`${method} ${path}: ${error}`)) : resolve(text)
    }
    const timer = setTimeout(() => finish(`no full answer after 60 s, ${answer.length} bytes`), 60_000)
    nc.on('error', e => finish(e.message))
    nc.stderr.on('data', data => { errors += data })
    nc.stdin.on('error', () => {}) // "close" below reports it
    nc.stdout.on('data', data => {
      answer = Buffer.concat([answer, data])
      const end = answer.indexOf('\r\n\r\n')
      if (end < 0) return
      const head = answer.subarray(0, end).toString()
      const status = Number(head.split(' ')[1])
      if (status !== 200) return finish(`status ${status}`)
      const length = Number(/^content-length: *(\d+)/im.exec(head)[1])
      if (answer.length >= end + 4 + length) finish(null, answer.subarray(end + 4, end + 4 + length).toString())
    })
    nc.on('close', () => finish(`cut off after ${answer.length} bytes ${errors.trim()}`))
    nc.stdin.write(`${method} ${path} HTTP/1.1\r\nHost: ${url.host}\r\nContent-Length: ${body.length}\r\n\r\n${body}`)
  })
}

const page = await http('GET', '/')
if (/\{\{\w+\}\}/.test(page)) throw new Error('the page has unfilled texts')
const scripts = [...page.matchAll(/<script>([\s\S]*?)<\/script>/g)].map(m => m[1])
for (const s of scripts) new vm.Script(s)
const Gcm = vm.runInThisContext(`${scripts[0]}; Gcm`)
for (const values of requests) {
  const nonce = crypto.getRandomValues(new Uint8Array(12))
  const sealed = Gcm.seal(key, nonce, new TextEncoder().encode(values))
  const answer = await http('POST', '/signin', Buffer.from(sealed).toString('base64'))
  console.log(new TextDecoder().decode(Gcm.open(key, new Uint8Array(Buffer.from(answer, 'base64')))))
}
