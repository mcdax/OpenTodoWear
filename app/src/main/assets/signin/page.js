// The page the code on the watch opens: asks for the account and hands it to the watch, sealed (phone.js).
import { Conversation, PhoneError, parseCode } from './phone.js'
import { languages } from './texts.js'

const $ = id => document.getElementById(id)
const STORE = 'opentodowear'

/** Survives a reload, which phones do on their own when the page was in the background. Never what was entered. */
const store = {
  read() {
    try { return JSON.parse(sessionStorage.getItem(STORE)) } catch { return null }
  },
  write(value) {
    try { sessionStorage.setItem(STORE, JSON.stringify(value)) } catch { /* then a reload needs the code again */ }
  },
  clear() {
    try { sessionStorage.removeItem(STORE) } catch { /* nothing was stored */ }
  },
}

const visible = () => new Promise(done => {
  if (!document.hidden) return done()
  document.addEventListener('visibilitychange', function shown() {
    if (document.hidden) return
    document.removeEventListener('visibilitychange', shown)
    done()
  })
})

const stored = store.read()
const fragment = location.hash || stored?.fragment || ''
const expired = Date.now() >= stored?.until
const saved = expired || location.hash && location.hash !== stored?.fragment ? null : stored
if (!saved) store.clear()
/** Only an old code is left. A code that was just scanned is asked for, whatever was stored. */
const late = expired && !location.hash
// Not into the history, a bookmark or a shared address: it holds the key.
history.replaceState(null, '', location.pathname)
// A new code scanned into this tab only changes what comes after "#".
addEventListener('hashchange', () => location.reload())

const code = parseCode(fragment)
const texts = languages[code?.language] ?? languages.en
let step = saved?.step ?? (code?.unlock ? 'passphrase' : 'account')
let withToken = false
let hints = []
let over = false

const conversation = code && !late && new Conversation(code, {
  saved, visible, onChange: () => Date.now() < conversation.until && store.write({ fragment, step, ...conversation.state }),
})

function message(text) {
  $('message').textContent = text || ''
  $('message').hidden = !text
}

function show() {
  const parts = { account: step === 'account', mfa: step === 'code', locked: step === 'passphrase' }
  for (const [id, on] of Object.entries(parts)) $(id).hidden = !on
  for (const e of document.querySelectorAll('.user')) e.hidden = withToken
  for (const e of document.querySelectorAll('.token')) e.hidden = !withToken
  // The browser also checks fields nobody sees, and then does not send the form without saying why.
  for (const e of document.querySelectorAll('input')) e.disabled = !(e.required = !e.closest('[hidden]:not(form)'))
  $('title').textContent = document.title = step === 'passphrase' ? texts.unlockTitle : texts.title
  $('intro').textContent = step === 'passphrase' ? texts.unlockIntro : texts.intro
  $('switch').hidden = step === 'code' || !!code.unlock
  $('switch').textContent = step === 'passphrase' ? texts.later : withToken ? texts.usePassword : texts.useToken
  $('go').textContent = step === 'passphrase' ? texts.unlock : texts.signIn
  $('form').hidden = false
}

/** The last thing the page says. */
function end(text) {
  over = true
  store.clear()
  $('form').hidden = true
  $('form').reset()
  $('intro').textContent = text
}

/** Nothing that was entered stays on a page that is left open. */
function expire() {
  if (over || Date.now() < conversation.until) return
  // While an answer is awaited, that is where it is said how it ended.
  if (!$('fields').disabled) return end(texts.expired)
  store.clear()
  $('form').reset()
}

function wait(on) {
  $('fields').disabled = on
  hints.forEach(clearTimeout)
  $('hint').textContent = ''
  if (on) {
    $('go').textContent = step === 'passphrase' ? texts.unlocking : texts.signingIn
    const hint = (ms, text) => setTimeout(() => { $('hint').textContent = text }, ms)
    hints = [...(step === 'account' ? [hint(2_000, texts.confirm)] : []), hint(20_000, texts.keepOpen)]
  }
}

/** [answer]: a promise of the watch's answer, or of null if there is nothing to wait for. */
async function follow(answer) {
  message()
  wait(true)
  let problem = ''
  try {
    const { state, message: words } = (await answer) ?? {}
    if (conversation.finished) return end(texts[state])
    if (state) {
      const before = step
      step = state === 'error' ? 'account' : state
      problem = words || (state === 'error' ? texts.error : '')
      if (step === 'code') $('code').value = ''
      // Done with it. An error in the same step keeps what was entered, to correct it.
      if (step !== before) for (const id of ['password', 'token', 'code', 'passphrase']) $(id).value = ''
      conversation.onChange()
    }
  } catch (e) {
    if (!(e instanceof PhoneError)) throw e
    if (e.last) return end(texts[e.kind])
    problem = texts[e.kind]
  } finally {
    wait(false)
  }
  show()
  message(problem)
  if (step !== 'account') $(step).focus()
  expire()
}

$('switch').onclick = () => {
  if (step === 'passphrase') return follow(conversation.ask({ skip: true }))
  withToken = !withToken
  message()
  show()
}

$('form').onsubmit = event => {
  event.preventDefault()
  const value = id => $(id).value
  follow(conversation.ask(
    step === 'code' ? { code: value('code') }
      : step === 'passphrase' ? { passphrase: value('passphrase') }
        : withToken ? { server: value('server'), token: value('token') }
          : { server: value('server'), email: value('email'), password: value('password') }))
}

document.documentElement.lang = languages[code?.language] ? { zh: 'zh-Hans', zht: 'zh-Hant' }[code.language] ?? code.language : 'en'
for (const e of document.querySelectorAll('[data-text]')) e.textContent = texts[e.dataset.text]
$('server').placeholder = texts.serverExample
if (!code) {
  $('title').textContent = document.title = texts.title
  end(texts.noCode)
} else if (late) {
  $('title').textContent = document.title = code.unlock ? texts.unlockTitle : texts.title
  end(texts.expired)
} else {
  conversation.onChange()
  show()
  setTimeout(expire, conversation.until - Date.now())
  // Timers stand still while the phone sleeps.
  for (const [target, event] of [[document, 'visibilitychange'], [window, 'pageshow']]) target.addEventListener(event, expire)
  // The form can be filled in meanwhile, unless an answer is on its way.
  if (conversation.asked) follow(conversation.resume())
  else conversation.resume().then(null, e => { if (e instanceof PhoneError && e.last && !conversation.asked) end(texts[e.kind]) })
}
