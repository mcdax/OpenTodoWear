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

async function open(t, answer, extra = '') {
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
  await page.goto(watch.address(extra))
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
