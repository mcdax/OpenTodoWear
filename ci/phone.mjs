// Plays the phone for "Sign in on phone": opens the address from the code in Chromium and fills in the page.
//
// Usage: node ci/phone.mjs <adb serial> <address from the code> [<relay as this machine sees it>]
// Needs signin-page/node_modules (npm ci) and Chrome or Chromium (CHROME if it is somewhere unusual).
// Reads one JSON object per line, what to do on the page:
//   {"server": …}, {"email": …, "password": …}, {"passphrase": …}: fill in these fields and send the form
//   {"press": "switch"}: the button below the form ("Other ways", "Later")
//   {"reload": true}
// and prints what the page says then, first of all after it was opened:
//   {"form": "server"|"browser"|"others"|"account"|"mfa"|"locked"|null, "says": …}
//
// On the same Wi-Fi the watch serves the page. The connection goes through adb (nc on the watch), since the emulator's
// Wi-Fi cannot be reached from outside. Over the internet the page comes from this checkout and the relay is the one given.
import { spawn } from 'node:child_process'
import { existsSync } from 'node:fs'
import { readFile } from 'node:fs/promises'
import { createServer } from 'node:net'
import { createInterface } from 'node:readline'
import { chromium } from '../signin-page/node_modules/playwright-core/index.mjs'
import { RELAYS } from '../app/src/main/assets/signin/phone.js'

const [serial, address, relay] = process.argv.slice(2)
const url = new URL(address)
const local = url.protocol === 'http:'
const problems = []

/** Whether [answer] is a whole HTTP answer. */
function whole(answer) {
  const end = answer.indexOf('\r\n\r\n')
  if (end < 0) return false
  const length = /^content-length: *(\d+)/im.exec(answer.subarray(0, end).toString())
  return answer.length >= end + 4 + Number(length?.[1] ?? 0)
}

/** A port of this machine that leads to the watch. */
function bridge() {
  const server = createServer(client => {
    // nc's input stays open until the whole answer is there: on Android 11 nc quits as soon as its input ends and cuts
    // the answer off.
    const nc = spawn('adb', ['-s', serial, 'shell', '-T', `nc ${url.hostname} ${url.port}`])
    let answer = Buffer.alloc(0)
    const close = () => { nc.kill(); client.end() }
    client.on('data', data => nc.stdin.write(data))
    client.on('close', () => nc.kill())
    client.on('error', () => nc.kill())
    nc.stdin.on('error', () => {})
    nc.on('error', close)
    nc.on('close', close)
    nc.stdout.on('data', data => {
      answer = Buffer.concat([answer, data])
      client.write(data)
      if (whole(answer)) close()
    })
  })
  return new Promise(done => server.listen(0, '127.0.0.1', () => done(server)))
}

const TYPES = { html: 'text/html; charset=utf-8', css: 'text/css; charset=utf-8', js: 'text/javascript; charset=utf-8' }

/** The page's own host and the relay named in the code, neither of which the tests may depend on. */
async function hosted(route) {
  const request = route.request()
  const target = new URL(request.url())
  if (target.origin === RELAYS[url.hash[1]]) return route.fulfill({ response: await route.fetch({ url: relay + target.pathname }) })
  if (target.origin !== url.origin) {
    problems.push(`the page asked for ${target.origin}`)
    return route.abort()
  }
  const name = target.pathname.slice(1) || 'index.html'
  const body = await readFile(new URL(`../app/src/main/assets/signin/${name}`, import.meta.url))
  return route.fulfill({ body, contentType: TYPES[name.split('.').pop()] })
}

const server = local ? await bridge() : null
const browser = await chromium.launch({
  executablePath: [process.env.CHROME, '/usr/bin/google-chrome', '/usr/bin/chromium'].find(p => p && existsSync(p)),
  args: local ? [`--host-resolver-rules=MAP ${url.host} 127.0.0.1:${server.address().port}`] : [],
})
try {
  const page = await browser.newPage()
  page.setDefaultTimeout(60_000)
  page.on('pageerror', e => problems.push(e.message))
  page.on('console', m => { if (m.type() === 'error' && !/Failed to load resource/.test(m.text())) problems.push(m.text()) })
  if (!local) await page.route('**/*', hosted)

  async function report() {
    // Either the form can be used, or it is gone for good.
    await page.waitForFunction(() => {
      const [form, fields, intro] = ['form', 'fields', 'intro'].map(id => document.getElementById(id))
      return intro?.textContent && (form.hidden || !fields.disabled)
    })
    const state = await page.evaluate(() => {
      const on = id => !document.getElementById(id).hidden
      const part = ['browser', 'others', 'account', 'mfa', 'locked'].find(on)
      const server = part === 'account' && document.querySelectorAll('#account label:not([hidden])').length === 1 && !document.querySelector('.server').hidden
      return { form: !on('form') ? null : server ? 'server' : part, says: document.getElementById(on('message') ? 'message' : 'intro').textContent }
    })
    if (problems.length) throw new Error(problems.join('; '))
    console.log(JSON.stringify(state))
  }

  await page.goto(address)
  await report()
  for await (const line of createInterface({ input: process.stdin })) {
    const { press, reload, ...values } = JSON.parse(line)
    if (reload) await page.reload()
    else if (press) await page.locator(`#${press}`).click()
    else {
      for (const [id, value] of Object.entries(values)) await page.locator(`#${id}`).fill(value)
      await page.locator('#go').click()
    }
    await report()
  }
} finally {
  await browser.close()
  server?.close()
}
