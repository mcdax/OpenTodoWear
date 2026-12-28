// Bundles AES-GCM of @noble/ciphers (MIT, audited) into the app's assets. Browsers offer crypto.subtle only on https
// pages, and in the Wi-Fi the page comes from the watch.
import { build } from 'esbuild'
import { fileURLToPath } from 'node:url'
import { readFileSync } from 'node:fs'

const license = readFileSync(new URL('node_modules/@noble/ciphers/LICENSE', import.meta.url), 'utf8').trim()
const { version } = JSON.parse(readFileSync(new URL('node_modules/@noble/ciphers/package.json', import.meta.url)))
await build({
  stdin: { contents: "export { gcm } from '@noble/ciphers/aes.js'", resolveDir: fileURLToPath(new URL('.', import.meta.url)) },
  bundle: true, format: 'esm', target: 'es2022', legalComments: 'none',
  banner: { js: `// Made by signin-page/build.mjs from @noble/ciphers ${version}. Do not edit.\n/*!\n${license}\n*/` },
  outfile: fileURLToPath(new URL('../app/src/main/assets/signin/gcm.js', import.meta.url)),
})
