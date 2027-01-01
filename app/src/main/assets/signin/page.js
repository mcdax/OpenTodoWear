// The page the code on the watch opens: asks for the account and hands it to the watch, sealed (phone.js).
import { Conversation, PhoneError, ROUNDS, parseCode } from './phone.js'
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
let step = saved?.step ?? (code?.unlock ? 'passphrase' : code?.ways ? 'server' : 'account')
let withToken = false
/** What the watch has said about the server: how one can sign in there. An older watch (!code.ways) is asked right away. */
let offer
/** The watch's word on how the sign-in on the server's page ended, or null if that is no longer waited for. */
let waiting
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
  const parts = {
    name: offer && ['browser', 'account'].includes(step), browser: step === 'browser', others: step === 'others',
    account: step === 'server' || step === 'account', mfa: step === 'code', locked: step === 'passphrase',
    go: step !== 'browser' && step !== 'others',
  }
  for (const [id, on] of Object.entries(parts)) $(id).hidden = !on
  for (const e of document.querySelectorAll('.user')) e.hidden = step === 'server' || withToken
  for (const e of document.querySelectorAll('.token')) e.hidden = step === 'server' || !withToken
  for (const e of document.querySelectorAll('.server')) e.hidden = code.ways && step !== 'server'
  if (offer) {
    $('name').textContent = offer.server
    $('compare').textContent = offer.code ?? ''
    $('open').textContent = $('byBrowser').textContent = offer.sso ? texts.signInWith.replace('%s', () => offer.sso) : texts.inBrowser
    // The watch has checked the address; "javascript:" and the like never get here.
    if (/^https?:/.test(offer.url)) $('open').href = offer.url
    $('byBrowser').hidden = !offer.browser || !!offer.url
    $('byPassword').hidden = !offer.password
  }
  // The browser also checks fields nobody sees, and then does not send the form without saying why.
  for (const e of document.querySelectorAll('input')) e.disabled = !(e.required = !e.closest('[hidden]:not(form)'))
  $('title').textContent = document.title = step === 'passphrase' ? texts.unlockTitle : texts.title
  $('intro').textContent = {
    passphrase: texts.unlockIntro, server: texts.whichServer, browser: texts.own, others: offer?.url && texts.othersWhy,
  }[step] || texts.intro
  $('switch').hidden = step === 'code' || step === 'server' || !!code.unlock || !!offer && !offer.browser && !offer.password
  $('switch').textContent = step === 'others' ? texts.back : offer && step !== 'passphrase' ? texts.others : step === 'passphrase' ? texts.later : withToken ? texts.usePassword : texts.useToken
  $('go').textContent = step === 'passphrase' ? texts.unlock : step === 'server' ? texts.next : texts.signIn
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
    $('go').textContent = step === 'passphrase' ? texts.unlocking : step === 'account' || step === 'code' ? texts.signingIn : texts.asking
    const hint = (ms, text) => setTimeout(() => { $('hint').textContent = text }, ms)
    hints = [...(step === 'account' ? [hint(2_000, texts.confirm)] : []), hint(20_000, texts.keepOpen)]
  }
}

/** A question, unless the sign-in on the server's page has ended meanwhile: then that is the answer. */
const ask = async values => await waiting ?? conversation.ask(values)

/** [answer]: a promise of the watch's answer, or of null if there is nothing to wait for. */
async function follow(answer) {
  message()
  wait(true)
  let problem = ''
  try {
    const said = (await answer) ?? {}
    const { state, message: words } = said
    if (conversation.finished) return end(words || texts[state] || texts.error)
    if (state) {
      const before = step
      if (said.server) offer = said
      step = state !== 'error' ? state : step === 'server' ? 'server' : 'account'
      if (step === 'account' && code.ways && !offer) step = 'server'
      // A server can leave only one of them.
      if (step === 'account' && offer && !offer.password) withToken = true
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
  if (step === 'browser') waitForBrowser()
  expire()
}

/** Asks how the sign-in on the server's page ends, which can take a while. Everything on this page can be used meanwhile. */
function waitForBrowser() {
  waiting ??= (async () => {
    // The last rounds are for what comes after it.
    while (!over && step === 'browser' && conversation.round <= ROUNDS - 3) {
      try {
        const answer = await conversation.ask({ wait: true })
        if (answer.state !== 'browser') return answer
        message()
      } catch (e) {
        if (!(e instanceof PhoneError) || e.last) throw e
        message(texts[e.kind])
      }
    }
    return null
  })()
  const mine = waiting
  const ended = () => { if (waiting === mine) waiting = null }
  // Whatever was sent in the meantime gets this answer, see ask.
  mine.then(answer => { if (answer && !over && !$('fields').disabled) follow(mine) }, () => { if (!over && !$('fields').disabled) follow(mine) }).finally(ended)
}

function go(to) {
  step = to
  message()
  show()
  conversation.onChange()
  if (step === 'browser') waitForBrowser()
}

$('switch').onclick = () => {
  if (step === 'passphrase') return follow(conversation.ask({ skip: true }))
  if (offer) return go(step !== 'others' ? 'others' : offer.url ? 'browser' : 'account')
  withToken = !withToken
  message()
  show()
}
$('byBrowser').onclick = () => follow(ask({ browser: true }))
for (const [id, token] of [['byPassword', false], ['byToken', true]]) {
  $(id).onclick = () => {
    withToken = token
    go('account')
  }
}
$('open').onclick = () => { $('hint').textContent = texts.confirm }

$('form').onsubmit = event => {
  event.preventDefault()
  const value = id => $(id).value
  if (step === 'server') return follow(ask({ ways: true, server: value('server') }))
  const server = offer?.server ?? value('server')
  // The watch ends the sign-in on the server's page when another way is taken.
  if (offer && step === 'account') offer.url = ''
  follow(ask(
    step === 'code' ? { code: value('code') }
      : step === 'passphrase' ? { passphrase: value('passphrase') }
        : withToken ? { server, token: value('token') }
          : { server, email: value('email'), password: value('password') }))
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
  // What the server can do was not stored, but the watch still knows.
  const forgotten = !!code.ways && ['browser', 'others', 'account'].includes(step)
  if (conversation.asked || forgotten) follow((async () =>
    (conversation.asked ? await conversation.resume() : null) ?? (forgotten ? conversation.ask({ ways: true }) : null))())
  else conversation.resume().then(null, e => { if (e instanceof PhoneError && e.last && !conversation.asked) end(texts[e.kind]) })
}
