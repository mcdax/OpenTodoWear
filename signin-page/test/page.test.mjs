// The page itself in Chromium, against a watch on the same Wi-Fi. Set CHROME if the browser is somewhere unusual, and
// PICTURES to a directory to get a picture of every state.
import assert from 'node:assert/strict'
import { existsSync } from 'node:fs'
import { after, before, test } from 'node:test'
import { chromium } from 'playwright-core'
import { languages } from '../../app/src/main/assets/signin/texts.js'
import { startWatch } from './watch.mjs'

const { en, de } = languages
const executablePath = [process.env.CHROME, '/usr/bin/google-chrome', '/usr/bin/chromium'].find(p => p && existsSync(p))
let browser
before(async () => { browser = await chromium.launch({ executablePath }) })
after(() => browser?.close())

async function open(t, answer, extra = '', ways = false) {
  const watch = await startWatch(answer)
  const context = await browser.newContext({ viewport: { width: 390, height: 780 }, deviceScaleFactor: 2, colorScheme: t.name.includes('dark') ? 'dark' : 'light' })
  const page = await context.newPage()
  const errors = []
  page.on('pageerror', e => errors.push(e.message))
  page.on('console', m => { if (m.type() === 'error' && !/Failed to load resource/.test(m.text())) errors.push(m.text()) })
  t.after(async () => {
    await context.close()
    watch.stop()
    assert.deepEqual(errors, [])
  })
  await page.goto(watch.address(extra, ways))
  return { watch, page, context }
}

const see = (page, text) => page.getByText(text, { exact: true }).waitFor({ timeout: 5_000 })
const secrets = page => page.evaluate(() => ['password', 'token', 'code', 'passphrase'].map(id => document.getElementById(id).value))
const picture = (page, name) => process.env.PICTURES ? page.screenshot({ path: `${process.env.PICTURES}/${name}.png` }) : null
async function account(page, password = 'secret') {
  await page.locator('#server').fill('todo.example')
  await page.locator('#email').fill('a@b.example')
  await page.locator('#password').fill(password)
  await page.locator('#go').click()
}

test('signs in with password, second factor and passphrase', async t => {
  const { watch, page } = await open(t, ({ code, passphrase }) => passphrase ? { state: 'done' } : code ? { state: 'passphrase' } : { state: 'code' })
  await see(page, en.title)
  assert.equal(new URL(page.url()).hash, '', 'the key stays in the address')
  await picture(page, 'account')
  await account(page)
  await page.locator('#code').fill('123456')
  await picture(page, 'code')
  await page.locator('#code').press('Enter')
  await see(page, en.unlockTitle)
  assert.deepEqual(await secrets(page), ['', '', '', ''], 'still there after it was used')
  await page.locator('#passphrase').fill('correct horse')
  await picture(page, 'passphrase')
  await page.locator('#go').click()
  await see(page, en.done)
  await picture(page, 'done')
  assert.equal(await page.locator('#form').isVisible(), false)
  assert.deepEqual(watch.asked, [{ server: 'todo.example', email: 'a@b.example', password: 'secret' }, { code: '123456' }, { passphrase: 'correct horse' }])
  assert.equal(await page.evaluate(() => sessionStorage.length), 0)
})

test('keeps what was entered when the password was wrong', async t => {
  const { watch, page } = await open(t, ({ password }) => password === 'right' ? { state: 'done' } : { state: 'error', message: 'Wrong password' })
  await account(page, 'wrong')
  await see(page, 'Wrong password')
  await picture(page, 'wrong')
  assert.equal(await page.locator('#server').inputValue(), 'todo.example')
  await page.locator('#password').fill('right')
  await page.locator('#go').click()
  await see(page, en.done)
  assert.equal(watch.asked.length, 2)
})

test('signs in with a token and puts the passphrase off, in German and dark', async t => {
  const { watch, page } = await open(t, ({ skip }) => ({ state: skip ? 'done' : 'passphrase' }), '.de')
  await see(page, de.title)
  assert.equal(await page.locator('html').getAttribute('lang'), 'de')
  await page.getByRole('button', { name: de.useToken }).click()
  assert.equal(await page.locator('#password').isVisible(), false)
  await picture(page, 'token-de-dark')
  await page.locator('#server').fill('todo.example')
  await page.locator('#token').fill('otd_1')
  await page.locator('#go').click()
  await page.getByRole('button', { name: de.later }).click()
  await see(page, de.done)
  assert.deepEqual(watch.asked, [{ server: 'todo.example', token: 'otd_1' }, { skip: true }])
})

test('a field that is no longer shown does not stop the form', async t => {
  const { watch, page } = await open(t, () => ({ state: 'done' }))
  await page.locator('#email').fill('no address')
  await page.getByRole('button', { name: en.useToken }).click()
  await page.locator('#server').fill('todo.example')
  await page.locator('#token').fill('otd_1')
  await page.locator('#go').click()
  await see(page, en.done)
  assert.deepEqual(watch.asked, [{ server: 'todo.example', token: 'otd_1' }])
})

test('forgets what was entered when the code expires', async t => {
  const { page } = await open(t, () => ({ state: 'done' }))
  await page.clock.install()
  await page.reload()
  await page.locator('#password').fill('secret')
  await page.clock.fastForward(599_000)
  assert.equal(await page.locator('#password').inputValue(), 'secret')
  await page.clock.fastForward(1_000)
  await see(page, en.expired)
  assert.equal(await page.locator('#form').isVisible(), false)
  assert.deepEqual(await secrets(page), ['', '', '', ''])
  assert.equal(await page.evaluate(() => sessionStorage.length), 0)
})

test('keeps nothing of an old code while it still waits for an answer', async t => {
  let answer
  const { page } = await open(t, () => new Promise(done => { answer = done }))
  await page.clock.install()
  await page.reload()
  await account(page)
  await see(page, en.confirm)
  assert.equal(await page.evaluate(() => sessionStorage.length), 1)
  await page.clock.fastForward(601_000)
  assert.equal(await page.evaluate(() => sessionStorage.length), 0)
  answer({ state: 'code' })
  await see(page, en.expired)
  assert.equal(await page.evaluate(() => sessionStorage.length), 0)
})

test('notices after a sleep that the code has expired', async t => {
  const { page } = await open(t, () => ({ state: 'done' }))
  await page.locator('#password').fill('secret')
  // Only the clock goes on, not the timers.
  await page.clock.setFixedTime(Date.now() + 601_000)
  await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')))
  await see(page, en.expired)
  assert.deepEqual(await secrets(page), ['', '', '', ''])
})

test('does not go back to an old code, but takes a new one', async t => {
  const { watch, page } = await open(t, () => ({ state: 'done' }))
  const old = () => page.evaluate(() => sessionStorage.setItem('opentodowear', JSON.stringify({ ...JSON.parse(sessionStorage.getItem('opentodowear')), until: 1 })))
  await old()
  await page.reload()
  await see(page, en.expired)
  assert.equal(await page.evaluate(() => sessionStorage.length), 0)
  await page.goto('about:blank')
  await page.goto(watch.address())
  await old()
  await page.goto('about:blank')
  await page.goto(watch.address())
  await account(page)
  await see(page, en.done)
})

test('only asks for the passphrase when the watch is signed in', async t => {
  const { watch, page } = await open(t, () => ({ state: 'done' }), 'u')
  await see(page, en.unlockTitle)
  assert.equal(await page.locator('#switch').isVisible(), false)
  assert.equal(await page.locator('#server').isVisible(), false)
  await page.locator('#passphrase').fill('p')
  await page.locator('#go').click()
  await see(page, en.done)
  assert.deepEqual(watch.asked, [{ passphrase: 'p' }])
})

test('says to confirm on the watch, and goes on after a reload', async t => {
  let answer
  const { watch, page } = await open(t, () => new Promise(done => { answer = done }))
  await account(page)
  await see(page, en.confirm)
  await picture(page, 'confirm')
  assert.equal(await page.locator('#go').isEnabled(), false)
  const stored = await page.evaluate(() => JSON.stringify(sessionStorage))
  for (const secret of ['secret', 'a@b.example', 'todo.example']) assert.ok(!stored.includes(secret))
  await page.reload()
  answer({ state: 'code' })
  await see(page, en.code)
  await page.reload()
  await see(page, en.code)
  assert.equal(watch.asked.length, 1)
})

test('ends with the reason, and a reload does not bring the code back', async t => {
  for (const [state, text] of [['denied', en.denied], ['watch', en.watch]]) {
    const { page } = await open(t, () => ({ state }))
    await account(page)
    await see(page, text)
    await page.reload()
    await see(page, en.noCode)
  }
})

test('turns a second phone away', async t => {
  const { watch, page, context } = await open(t, () => ({ state: 'code' }))
  await account(page)
  await see(page, en.code)
  const other = await context.newPage()
  await other.goto(watch.address())
  await see(other, en.taken)
  await picture(other, 'taken')
})

test('says when the code is no longer valid, and takes a new one in the same tab', async t => {
  const { watch, page } = await open(t, () => ({ state: 'done' }))
  await see(page, en.title)
  watch.status = 410
  await page.reload()
  await see(page, en.ended)
  watch.status = null
  await page.evaluate(hash => { location.hash = hash }, new URL(watch.address()).hash)
  await see(page, en.intro)
  await account(page)
  await see(page, en.done)
})

test('an address without a code explains itself', async t => {
  const { watch, page } = await open(t, () => ({ state: 'done' }))
  await page.goto('about:blank')
  await page.evaluate(() => 0)
  const fresh = await page.context().newPage()
  await fresh.goto(`${watch.base}/#nonsense`)
  await see(fresh, en.noCode)
  assert.equal(await fresh.locator('#form').isVisible(), false)
})

const offer = {
  state: 'browser', message: '', server: 'todo.example', sso: 'Authentik', url: 'https://todo.example/device?code=WDJB-MJHT', code: 'WDJB-MJHT', browser: true, password: true,
}
const plain = { state: 'account', message: '', server: 'todo.example', browser: true, password: true }
/** A watch that knows the ways. [rest] answers what is not about them; [ends] says how the browser sign-in ends. */
const knows = (first, rest = () => ({ state: 'done' }), ends = () => new Promise(() => {})) => values =>
  values.wait ? ends() : values.ways ? first : values.browser ? { ...offer, sso: first.sso ?? '' } : rest(values)
async function server(page) {
  await page.locator('#server').fill('todo.example')
  await page.locator('#go').click()
}
const shown = (page, id) => page.locator(`#${id}`).isVisible()

test('opens the page of the server with single sign-on and asks for the passphrase after it', async t => {
  let end
  const { watch, page, context } = await open(t, knows(offer, () => ({ state: 'done' }), () => new Promise(done => { end = done })), '', true)
  await see(page, en.whichServer)
  for (const id of ['email', 'password', 'token', 'switch']) assert.equal(await shown(page, id), false, id)
  await picture(page, 'server')
  await server(page)
  await see(page, 'WDJB-MJHT')
  await see(page, en.same)
  await picture(page, 'browser')
  const link = page.locator('#open')
  assert.equal(await link.textContent(), 'Sign in with Authentik')
  assert.equal(await link.getAttribute('href'), offer.url)
  await context.route('https://todo.example/**', route => route.fulfill({ body: 'the server' }))
  const [tab] = await Promise.all([context.waitForEvent('page'), link.click()])
  await tab.waitForLoadState()
  assert.equal(await tab.evaluate(() => opener), null)
  assert.ok(await shown(page, 'open'), 'this page stays for the passphrase')
  await tab.close()
  await see(page, en.confirm)
  end({ state: 'passphrase' })
  await see(page, en.unlockTitle)
  await page.locator('#passphrase').fill('correct horse')
  await page.locator('#go').click()
  await see(page, en.done)
  assert.deepEqual(watch.asked, [{ ways: true, server: 'todo.example' }, { wait: true }, { passphrase: 'correct horse' }])
})

test('asks again as long as the sign-in in the browser goes on, in German and dark', async t => {
  let asked = 0
  const { watch, page } = await open(t, knows(offer, undefined, () => new Promise(done => setTimeout(done, 1_000, ++asked < 3 ? offer : { state: 'limited', message: 'Vollzugriff nötig' }))), '.de', true)
  await see(page, de.whichServer)
  await server(page)
  await see(page, 'WDJB-MJHT')
  assert.equal(await page.locator('#open').textContent(), 'Mit Authentik anmelden')
  await picture(page, 'browser-de-dark')
  await see(page, 'Vollzugriff nötig')
  assert.equal(await shown(page, 'form'), false)
  assert.equal(watch.asked.length, 4)
})

test('takes another way while the sign-in in the browser is open', async t => {
  let next
  const { watch, page } = await open(t, knows(offer, undefined, () => new Promise(done => { next = done })), '', true)
  await server(page)
  await see(page, 'WDJB-MJHT')
  await page.locator('#switch').click()
  await see(page, en.othersWhy)
  await picture(page, 'others')
  assert.equal(await shown(page, 'byBrowser'), false)
  await page.locator('#switch').click()
  await see(page, 'WDJB-MJHT')
  await page.locator('#switch').click()
  await page.locator('#byToken').click()
  assert.equal(await shown(page, 'server'), false)
  await page.locator('#token').fill('otd_1')
  await page.locator('#go').click()
  await page.waitForTimeout(300)
  assert.equal(watch.asked.length, 2, 'one question at a time')
  next(offer)
  await see(page, en.done)
  assert.deepEqual(watch.asked.at(-1), { server: 'todo.example', token: 'otd_1' })
})

test('a sign-in that ended in the browser meanwhile goes before what was entered', async t => {
  let end
  const { watch, page } = await open(t, knows(offer, undefined, () => new Promise(done => { end = done })), '', true)
  await server(page)
  await page.locator('#switch').click()
  await page.locator('#byPassword').click()
  await page.locator('#email').fill('a@b.example')
  await page.locator('#password').fill('secret')
  await page.locator('#go').click()
  end({ state: 'done' })
  await see(page, en.done)
  assert.equal(watch.asked.length, 2)
})

test('asks for the password first without single sign-on', async t => {
  const { watch, page } = await open(t, knows(plain), '', true)
  await server(page)
  await see(page, en.intro)
  await picture(page, 'password')
  await page.locator('#switch').click()
  // Nobody has tried the server's page yet, so there is no talk of it not opening.
  assert.equal(await page.locator('#intro').textContent(), en.intro)
  await page.locator('#byBrowser').click()
  await see(page, en.same)
  assert.equal(await page.locator('#open').textContent(), en.inBrowser)
  await page.locator('#switch').click()
  await page.locator('#byPassword').click()
  assert.equal(await shown(page, 'server'), false)
  assert.ok(await shown(page, 'password'))
  assert.deepEqual(watch.asked, [{ ways: true, server: 'todo.example' }, { browser: true }, { wait: true }])
})

test('an address that is none is asked for again; an older server has no browser sign-in', async t => {
  let once = false
  const { watch, page } = await open(t, values => values.ways ? once ? { ...plain, browser: false } : (once = true, { state: 'error', message: 'No such server' }) : { state: 'done' }, '', true)
  await server(page)
  await see(page, 'No such server')
  await server(page)
  await see(page, en.intro)
  await page.locator('#switch').click()
  assert.equal(await shown(page, 'byBrowser'), false)
  await page.locator('#byPassword').click()
  await page.locator('#email').fill('a@b.example')
  await page.locator('#password').fill('secret')
  await page.locator('#go').click()
  await see(page, en.done)
  assert.deepEqual(watch.asked.at(-1), { server: 'todo.example', email: 'a@b.example', password: 'secret' })
})

test('a server with single sign-on only has tokens as the other way', async t => {
  const { page } = await open(t, knows({ ...offer, password: false }), '', true)
  await server(page)
  await page.locator('#switch').click()
  assert.equal(await shown(page, 'byPassword'), false)
  await page.locator('#byToken').click()
  assert.ok(await shown(page, 'token'))
})

test('goes on in the browser sign-in after the phone has loaded the page again, and stores no address', async t => {
  let end
  const { watch, page } = await open(t, knows(offer, undefined, () => new Promise(done => { end = done })), '', true)
  await server(page)
  await see(page, 'WDJB-MJHT')
  const stored = await page.evaluate(() => JSON.stringify({ ...sessionStorage }))
  for (const secret of ['todo.example', 'WDJB']) assert.ok(!stored.includes(secret), stored)
  await page.waitForTimeout(300)
  await page.reload()
  end(offer)
  await see(page, 'WDJB-MJHT')
  await page.locator('#switch').click()
  await page.locator('#byPassword').click()
  end(offer)
  await page.waitForTimeout(1_500)
  await page.reload()
  await see(page, 'WDJB-MJHT')
  assert.deepEqual(watch.asked.map(q => Object.keys(q)[0]), ['ways', 'wait', 'wait', 'ways', 'wait'])
})

test('never opens anything but a page on the web', async t => {
  const { page } = await open(t, knows({ ...offer, url: 'javascript:alert(1)' }), '', true)
  await server(page)
  await see(page, 'WDJB-MJHT')
  assert.equal(await page.locator('#open').getAttribute('href'), null)
})
