// SC UI check (CI emulator, debug APK): drives our WebView page through the DevTools protocol (adb-forwarded to
// localhost:9222), walks the screens with the real Java bridge and saves a screenshot of each one in evidence/.
// Fails on JS exceptions, console errors, or a screen that does not show what it should.
import { execFileSync } from 'node:child_process'
import { writeFileSync } from 'node:fs'

const pkg = process.argv[2]
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
// A failed screenshot (the emulator's GPU can die while the game renders) must not lose the rest of the report
const shot = (name) => {
  try {
    execFileSync('adb', ['shell', 'screencap', '-p', '/sdcard/ui.png'], { timeout: 30000 })
    execFileSync('adb', ['pull', '/sdcard/ui.png', `evidence/${name}.png`], { timeout: 30000 })
    console.log('screenshot', name)
  } catch (e) { console.log('screenshot', name, 'FAILED:', e.message.split('\n')[0]) }
}

let targets = []
for (let i = 0; i < 30 && !targets.find((t) => t.url.includes('sc_ui/index.html')); i++) {
  try { targets = await (await fetch('http://127.0.0.1:9222/json')).json() } catch { /* not up yet */ }
  await sleep(2000)
}
const page = targets.find((t) => t.url.includes('sc_ui/index.html'))
if (!page) { console.error('::error::our page (sc_ui/index.html) is not loaded in any WebView'); process.exit(1) }

const ws = new WebSocket(page.webSocketDebuggerUrl)
let id = 0
const pend = new Map()
const errores = []
ws.onmessage = (e) => {
  const m = JSON.parse(e.data)
  if (m.id && pend.has(m.id)) { pend.get(m.id)(m); pend.delete(m.id) }
  if (m.method === 'Runtime.exceptionThrown') errores.push('exception: ' + JSON.stringify(m.params.exceptionDetails).slice(0, 400))
  if (m.method === 'Runtime.consoleAPICalled' && m.params.type === 'error') errores.push('console.error: ' + JSON.stringify(m.params.args).slice(0, 400))
}
await new Promise((r, j) => { ws.onopen = r; ws.onerror = j })
const call = (method, params = {}) => new Promise((r) => { const i = ++id; pend.set(i, r); ws.send(JSON.stringify({ id: i, method, params })) })
const ev = async (expr) => {
  const r = await call('Runtime.evaluate', { expression: expr, returnByValue: true, awaitPromise: true })
  if (r.result?.exceptionDetails) throw new Error('JS: ' + JSON.stringify(r.result.exceptionDetails).slice(0, 300))
  return r.result?.result?.value
}
await call('Runtime.enable')

const PACK_PRUEBA = process.env.SC_PACK_PRUEBA || ''
const stagedFamily = /^https:\/\/descargas\.servidorcobblemon\.es\/movil\/prueba-ci-adapt-[0-9a-f]{24}\/sc-pack\.json$/.test(PACK_PRUEBA)
const packManifest = suffix => (stagedFamily ? PACK_PRUEBA.slice(0, -5) :
  'https://descargas.servidorcobblemon.es/movil/sc-pack') + suffix + '.json'

const visible = (sel) => ev(`(() => { const e = document.querySelector(${JSON.stringify(sel)}); return !!e && !e.closest('[hidden]') && e.getBoundingClientRect().height > 0 })()`)
const adb = (...a) => execFileSync('adb', ['shell', ...a]).toString().trim()
// JVMActivity shares the launcher process. Measure the app, its JVM service and WebView
// renderers separately. Renderer totals are device-wide on this isolated test emulator.
const ramSamples = []
function sampleRam(stage) {
  const sample = { stage, at: Date.now(), processes: [] }
  try {
    const shell = (...a) => execFileSync('adb', ['shell', ...a], { timeout: 10000, encoding: 'utf8' })
    const records = shell('dumpsys', 'activity', 'processes', pkg)
    const pids = new Map()
    for (const [, pid, name] of records.matchAll(/ProcessRecord\{\w+ (\d+):([^/ ]+)\//g)) {
      if (name === pkg || name === pkg + ':jvm') pids.set(pid, name === pkg ? 'app' : 'jvm')
    }
    for (const line of shell('ps', '-A', '-o', 'PID,ARGS').split('\n')) {
      const found = line.match(/^\s*(\d+)\s+(\S+)/)
      if (!found) continue
      const [, pid, name] = found
      if (name.includes('webview') && name.includes('sandboxed_process')) pids.set(pid, 'renderer')
    }
    for (const [pid, role] of pids) {
      // API 34 WebView renderers can crash inside the dumpMemInfo binder call.
      // Query kernel counters from system_server without calling the target.
      const summary = shell('dumpsys', 'meminfo', '--local', '-s', pid)
      const amount = label => Number(summary.match(new RegExp(label + ':\\s*(\\d+)'))?.[1] || 0)
      sample.processes.push({ role, pssKiB: amount('TOTAL PSS'), rssKiB: amount('TOTAL RSS'),
        nativeKiB: amount('Native Heap'), javaKiB: amount('Java Heap'), graphicsKiB: amount('Graphics') })
    }
  } catch { sample.incomplete = true }
  ramSamples.push(sample)
  writeFileSync('evidence/sc-ram.json', JSON.stringify(ramSamples, null, 2))
  console.log('SC RAM', JSON.stringify(sample))
}
const play = async () => {
  await ev(`document.getElementById('btnJugar').click()`)
  if (await visible('#velo') && await ev(`document.getElementById('dlgTitulo').textContent === 'Poca memoria'`)) {
    const consent = await ev(`['dlgSi','dlgNo'].find(id => document.getElementById(id).textContent === 'Jugar igual')`)
    if (!consent) throw new Error('Missing memory warning choice')
    await ev(`document.getElementById('${consent}').click()`)
  }
}

if (process.argv.includes('--revoked')) {
  const state = JSON.parse(await ev('SC.estado()'))
  const ok = state.perfil === 'lite' && !state.extras.mic && state.extras.voicechat === 'on' &&
    state.extras.touch && state.bateria
  const note = (ok ? 'OK' : 'FAIL') + ' Android revoked the microphone, choices survived reopening'
  writeFileSync('evidence/microphone-revoked.txt', note + '\n')
  console.log(note)
  if (ok && stagedFamily) {
    // A new process must read the same signed screen set without a second full scan.
    const root = adb('find', '/sdcard/SCLauncher', '-maxdepth', '4', '-type', 'd', '-name', "'SC Cobblemon'").split('\n')[0]
    if (root !== '/sdcard/SCLauncher/.minecraft/versions/SC Cobblemon') throw new Error('Missing installed instance')
    // Inspect only the managed paths in the throwaway test instance. The second game
    // process may have repaired the file by the time its log reaches the runner.
    const readConfig = expression => execFileSync('adb', ['exec-out',
      `cd '${root}/config' && ${expression}`], { maxBuffer: 16 * 1024 * 1024, timeout: 120000 })
    const state = JSON.parse(readConfig('cat sc-menus-cliente/estado.json'))
    const stamp = () => readConfig('cat sc-menus-cliente/rapido.txt 2>/dev/null || true').toString().trim()
    const beforeStamp = stamp()
    const hashes = readConfig('cd fancymenu && find . -type f -print0 | xargs -0 sha256sum')
    const actual = new Map(hashes.toString().split(/\r?\n/).flatMap(row => {
      const m = row.match(/^([a-fA-F0-9]{64})\s+[*]?[.][/](.+)$/)
      return m ? [[m[2], m[1].toLowerCase()]] : []
    }))
    const mismatches = state.managed.filter(path => actual.get(path) !== state.cache[path]?.[2])
    writeFileSync('evidence/menus-before-reopen.json', JSON.stringify({
      version: state.version, serial: state.serial, managed: state.managed.length,
      stamp: beforeStamp, cached: Object.keys(state.cache).length, deviceTime: adb('date', '+%s'),
      found: actual.size, changed: mismatches.slice(0, 40).map(path => ({
        path, expected: state.cache[path], actual: actual.get(path) ?? null
      }))
    }, null, 2))
    if (mismatches.includes('custom_gui_screens.txt')) {
      writeFileSync('evidence/custom_gui_screens.txt', readConfig('cat fancymenu/custom_gui_screens.txt'))
    }
    const latest = "'" + root + "/logs/latest.log'"
    const modified = () => adb('sh', '-c', `"stat -c %Y ${latest} 2>/dev/null || true"`)
    const before = modified()
    adb('run-as', pkg, 'touch', 'files/sc-ci-touch-preview')
    await ev("SC.debug('debug_no_server','1');SC.debug('debug_no_launch','0')")
    await play()
    let line = ''
    for (let i = 0; i < 48; i++) {
      await sleep(5000)
      const current = modified()
      if (!current || current === before) continue
      line = adb('sh', '-c', `"grep -F 'SC Menus] screens v' ${latest} 2>/dev/null | tail -1 || true"`)
      if (line) break
    }
    let reused = false
    if (line) {
      const next = JSON.parse(readConfig('cat sc-menus-cliente/estado.json'))
      const touched = state.managed.filter(path => state.cache[path]?.[1] !== next.cache[path]?.[1])
      const nextStamp = stamp()
      reused = beforeStamp !== '' && nextStamp === beforeStamp && mismatches.length === 0 &&
        touched.length === 0 && state.version === next.version && state.serial === next.serial &&
        state.managed.length > 0 && state.managed.length === next.managed.length
      writeFileSync('evidence/menus-after-reopen.json', JSON.stringify({
        version: next.version, serial: next.serial, managed: next.managed.length, cached: Object.keys(next.cache).length,
        stamp: nextStamp, deviceTime: adb('date', '+%s'), modified: touched.length, reused,
        examples: touched.slice(0, 40).map(path => ({
          path, before: state.cache[path], after: next.cache[path]
        }))
      }, null, 2))
    }
    const fast = reused && /screens v\d+ up to date \(quick check: \d+ sampled, \d+ directories, .*\d+ files listed, checked in /.test(line)
    const result = (fast ? 'OK' : 'FAIL') + ' second start after microphone revocation: ' + (line || 'no new sync result')
    writeFileSync('evidence/menus-warm.txt', result + '\n')
    console.log(result)
    // Keep the controls evidence even if the separate sync assertion fails.
    // Show the in-game control layer on the real FCL views, without joining a server.
    let preview = false
    for (let tries = 0; tries < 48; tries++) {
      const events = execFileSync('adb', ['logcat', '-d', '-s', 'SC-controls:I']).toString()
      if (events.includes('CI in-game controls preview')) { preview = true; break }
      await sleep(3000)
    }
    if (!preview) throw new Error('No offline controls preview after the second start')
    await sleep(800)
    shot('ui-10-controles')
    execFileSync('adb', ['shell', 'uiautomator', 'dump', '/sdcard/sc-touch.xml'], { timeout: 20000 })
    const xml = adb('cat', '/sdcard/sc-touch.xml')
    const boxes = []
    for (const node of xml.match(/<node [^>]+>/g) || []) {
      const text = node.match(/\btext="([^"]+)"/)?.[1]
      const bounds = node.match(/\bbounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/)
      if (!text || !bounds || !node.includes('package="' + pkg + '"')) continue
      const [x, y, right, bottom] = bounds.slice(1).map(Number)
      boxes.push({ text, x, y, right, bottom, enabled: node.includes('enabled="true"') })
    }
    writeFileSync('evidence/controls.json', JSON.stringify(boxes, null, 2))
    const labels = ['Voz', 'Hablar', 'Emotes', 'Mini', 'Mapa', 'Chat', 'Teclado', 'Menú',
      'Saltar', 'Agachar', 'Atacar', 'Usar', 'Inventario', 'Soltar', 'Lanzar']
    const targets = labels.map(label => {
      const found = boxes.filter(t => t.text === label && t.enabled && t.x < t.right && t.y < t.bottom)
      if (found.length !== 1) throw new Error('Missing or duplicated control: ' + label)
      return found[0]
    })
    for (const [i, a] of targets.entries()) for (const b of targets.slice(i + 1)) {
      if (a.x < b.right && b.x < a.right && a.y < b.bottom && b.y < a.bottom)
        throw new Error('Overlapping targets: ' + a.text + ' / ' + b.text)
    }
    console.log('OK   Five shortcuts and ten basic controls visible with no overlapping targets')
    if (!fast) process.exit(1)
  }
  ws.close()
  process.exit(ok ? 0 : 1)
}

const informe = []
// The report is written after every check, so a later crash or hang never hides what already passed or failed
const comprueba = (cond, msg) => {
  informe.push((cond ? 'OK   ' : 'FAIL ') + msg)
  if (!cond) process.exitCode = 1
  console.log((cond ? 'OK   ' : 'FAIL ') + msg)
  writeFileSync('evidence/ui-check.txt', informe.join('\n') + '\n')
}

await sleep(3000)
comprueba(await visible('#vCuenta'), 'first start without account shows «¿Cómo quieres entrar?»')
shot('ui-1-cuenta')

// ---- Phase 4: «Cuenta Microsoft» opens Microsoft's sign-in page in our window (nobody signs in here) ----
const evalEn = (target, expr) => new Promise((res, rej) => {
  const s = new WebSocket(target.webSocketDebuggerUrl)
  s.onerror = rej
  s.onopen = () => s.send(JSON.stringify({ id: 1, method: 'Runtime.evaluate', params: { expression: expr, returnByValue: true } }))
  s.onmessage = (e) => { const m = JSON.parse(e.data); if (m.id === 1) { s.close(); res(m.result?.result?.value) } }
})
// The emulator's software GPU freezes on Microsoft's real page, so a light local page plays Microsoft's part here
// (it redirects to nativeclient with the state it got); sc-smoke.sh checks the real authorize URL from the runner.
const buscaVentana = async (patron, segundos) => {
  for (let s = 0; s < segundos; s += 2) {
    await sleep(2000)
    try {
      const ts = await (await fetch('http://127.0.0.1:9222/json')).json()
      const t = ts.find((x) => patron.test(x.url))
      if (t) return t
    } catch { /* not up yet */ }
  }
  return null
}
const adbVive = (que) => {
  try { execFileSync('adb', ['shell', 'true'], { timeout: 30000 }); return true } catch (e) {
    comprueba(false, `the emulator still answers after ${que} (adb: ${e.message.split('\n')[0]})`)
    process.exit(1)
  }
}
// a) cancel: the window opens and back closes it without saving anything
await ev(`SC.debug('debug_ms_authorize_url', 'http://10.0.2.2:8000/fake-authorize.html?hold=1')`)
await ev(`document.getElementById('btnMicrosoft').click()`)
let ventana = await buscaVentana(/fake-authorize\.html/, 30)
shot('ui-1b-microsoft')
adbVive('opening the Microsoft window')
const params = ventana ? JSON.parse(await evalEn(ventana, 'JSON.stringify(window.scCi || {})')) : {}
comprueba(!!ventana, '«Cuenta Microsoft» opens the sign-in window')
comprueba(params.client === 'b02d1916-762f-4732-ad9e-f10fc0a71fe9' && params.redirect === 'https://login.microsoftonline.com/common/oauth2/nativeclient' &&
  params.method === 'S256' && (params.challenge || '').length >= 43 && (params.state || '').length >= 20,
  `it asks with our client ID, the nativeclient redirect, PKCE S256 and a state (${JSON.stringify(params).slice(0, 200)})`)
execFileSync('adb', ['shell', 'input', 'keyevent', 'KEYCODE_BACK'], { timeout: 30000 })
await sleep(2500)
comprueba(await visible('#vCuenta') && !(await visible('#velo')), 'back closes the Microsoft window and returns to «¿Cómo quieres entrar?» with no error')
// b) the redirect with this attempt's code is caught and the code is exchanged with Microsoft (a fake code, so
//    Microsoft answers with an error: that answer proves the exchange reached Microsoft with our client)
await ev(`SC.debug('debug_ms_authorize_url', 'http://10.0.2.2:8000/fake-authorize.html')`)
execFileSync('adb', ['logcat', '-c'])
await ev(`document.getElementById('btnMicrosoft').click()`)
let errMs = ''
for (let s = 0; s < 60 && !errMs; s += 2) {
  await sleep(2000)
  if (await visible('#velo') && (await ev(`document.getElementById('dlgTitulo').textContent`)) === 'No se pudo entrar con Microsoft') {
    errMs = await ev(`document.getElementById('dlgTexto').textContent`)
  }
}
const logMs = execFileSync('adb', ['logcat', '-d'], { maxBuffer: 256 * 1024 * 1024 }).toString().split('\n')
  .flatMap(line => line.match(/AADSTS\d+|invalid_grant|invalid_request/g) || []).join(' ')
await sleep(1200)
shot('ui-1c-microsoft-respuesta')
comprueba(errMs.startsWith('Vuelve a iniciar sesión') && !/AADSTS|Trace ID|Correlation ID|invalid_/i.test(errMs),
  'Microsoft recovery explains the next step in Spanish without provider diagnostics')
comprueba(/AADSTS\d+|invalid_grant|invalid_request/.test(logMs),
  'the code from the redirect is exchanged with Microsoft and the fake code is refused')
comprueba(!/AADSTS50011|AADSTS700016|AADSTS7000218/.test(errMs + logMs), 'Microsoft accepts our client ID and redirect (no AADSTS50011 / 700016 / 7000218)')
await ev(`document.getElementById('dlgSi').click()`)
await ev(`SC.debug('debug_ms_authorize_url', '')`)

await ev(`document.getElementById('btnNoPremium').click()`)
await sleep(800)
comprueba(await visible('#npNombre'), 'No Premium shows the name field')
shot('ui-2-no-premium')
const sceneReady = await ev(`(() => {
  const v = document.getElementById('vNoPremium')
  return !v.hidden && !document.getElementById('npEntrar').disabled &&
    !document.querySelector('#cab #lente') && document.querySelectorAll('img[src*="valle."]').length === 0
})()`)
comprueba(sceneReady, 'the account flow uses the new port shell')
const cpuDrawing = await ev("JSON.parse(SC.estado()).graficaSoftware")
comprueba(typeof cpuDrawing === 'boolean', 'graphics policy available before switching views')
console.log('Renderer uses software drawing:', cpuDrawing)
await ev(`(() => { const i = document.getElementById('npNombre'); i.value = 'PruebaCI'; document.getElementById('npEntrar').click() })()`)
await sleep(6000) // estado.json + novedades from the real server
comprueba(await visible('#vInicio'), 'after entering the name the main screen is shown')
comprueba((await ev(`document.getElementById('cuentaNombre').textContent`)) === 'PruebaCI', 'header shows the account name (account created in FCL)')
const regiones = await ev(`document.querySelectorAll('#listaRegiones .region').length`)
comprueba(regiones >= 1, `regions online loaded from estado.json (${regiones})`)
const novedad = await ev(`document.getElementById('novTitulo').textContent`)
comprueba(novedad && novedad !== 'Novedades del servidor', `latest news title loaded: «${novedad}»`)
comprueba(await visible('#btnJugar') && await visible('#vInicio .sc-world'), 'port and play are visible together')
if (cpuDrawing) {
  comprueba(!(await visible('#vInicio .scBreeze')), 'CPU rendering keeps the port static')
}
shot('ui-3-inicio')

await ev(`document.querySelector('[data-p=ajustes]').click()`)
await sleep(800)
const renders = await ev(`document.querySelectorAll('#selRender option').length`)
comprueba(renders >= 1, `settings list the renderers (${renders})`)
comprueba((await ev(`document.getElementById('ajCuenta').textContent`)).startsWith('PruebaCI'), 'settings show the account')
shot('ui-4-ajustes')
const filterSettings = async query => ev(`(() => {
  const field = document.getElementById('buscar')
  field.value = ${JSON.stringify(query)}
  field.dispatchEvent(new Event('input', { bubbles: true }))
})()`)
await filterSettings('MÁPA')
comprueba(await visible('#btnExtras') && !(await visible('#selRender')), 'settings search filters options without accents')
comprueba(await ev("document.getElementById('btnExtras').textContent === 'Mapa en Extras'"), 'the search result names the map and where to find it')
await sleep(1800)
shot('ui-4-buscar')
await ev("document.getElementById('btnExtras').click()")
comprueba(await visible('#extras [data-extra="xaeroworldmap"]'), 'the search result opens the map option')
await ev("document.getElementById('dlgSi').click()")
await filterSettings('zz-no-such-option')
comprueba(await visible('#sinAjustes') && !(await visible('#btnExtras')), 'empty search explains how to recover')
await filterSettings('')
comprueba(await visible('#selRender') && await visible('#btnExtras'), 'clearing search restores settings')
comprueba(await visible('#perfilAuto') && await ev("document.getElementById('btnExtras').textContent === 'Extras'"), 'clearing search restores automatic mode and the original label')

// ---- Phase 3: JUGAR installs the real server modpack, then a newly published pack is applied by itself ----

const nativeHash = name => adb('run-as', pkg, 'sha256sum', 'app_runtime/' + name).split(' ')[0]
for (const [label, paths] of [
  ['LWJGL', ['3.3.3', '3.4.1'].map(v => 'lwjgl/' + v + '/natives/x86_64/libshaderc.so')],
  ['JNA', ['5.17.0', '5.18.0'].map(v => 'jna/' + v + '/libjnidispatch.so')]
]) {
  const [a, b] = paths.map(nativeHash)
  comprueba(/^[a-f0-9]{64}$/.test(a) && a === b, label + ' duplicate binaries restored under both runtime versions')
}
const packDe = async () => JSON.parse(await ev('SC.estado()')).pack
// how long each slow step of the pack install took on this emulator (ScPack logs steps over 2 s), then cleared
const pasosLentos = (cuando) => {
  const l = execFileSync('adb', ['logcat', '-d'], { maxBuffer: 256 * 1024 * 1024 }).toString().split('\n').map((x) => (x.match(/SC pack: step (.*)/) || [])[1]).filter(Boolean)
  informe.push('INFO ' + cuando + ': ' + (l.join(', ') || 'no step over 2 s logged'))
  execFileSync('adb', ['logcat', '-c'])
}
const liveVersion = async (profile) => {
  const suffix = { movil: '', lite: '-lite', pro: '-pro' }[profile]
  const url = profile === 'movil' && PACK_PRUEBA ? PACK_PRUEBA
    : packManifest(suffix) + '?t=' + Date.now()
  const response = await fetch(url, { signal: AbortSignal.timeout(20000) })
  if (!response.ok) throw new Error('Cannot verify the ' + profile + ' manifest: HTTP ' + response.status)
  return (await response.json()).version
}
const esperaPack = async (version, minutos, nombre, profile = null) => {
  let visto = false
  let observed
  for (let s = 0; s < minutos * 60; s += 5) {
    // The version marker precedes key fixes and UI completion. Do not race the next switch.
    // The launcher updater owns #zonaProgreso. Pack installs use #pCarga and
    // can still hold the settings lock after the version marker is written.
    const loading = await visible('#pCarga')
    const state = await profileState()
    if (!loading && !await visible('#avisoError') && (!profile || state.perfilInstalado === profile)) {
      if (state.pack === version) return true
      // A real release can arrive during a long sequence. Accept only the
      // independently fetched current version of the requested family.
      if (profile && state.pack && state.pack !== observed) {
        observed = state.pack
        if (observed === await liveVersion(profile)) {
          informe.push('INFO ' + profile + ' refreshed during test: ' + version + ' -> ' + observed)
          return true
        }
      }
    }
    if (!visto && loading) { visto = true; await sleep(8000); shot(nombre) }
    if (await visible('#avisoError')) {
      informe.push('     error card: ' + await ev(`document.getElementById('errTitulo').textContent + ' · ' + document.getElementById('errTexto').textContent`))
      return false
    }
    await sleep(5000)
  }
  const state = await profileState()
  informe.push('INFO timed out waiting for ' + version + ', installed ' + state.pack + ', selected ' + state.perfil)
  shot(nombre + '-timeout')
  return false
}
await ev(`SC.debug('debug_no_launch', '1')`)
await ev(`document.querySelector('[data-p=jugar]').click()`)
await sleep(500)

const elige = async (perfil) => {
  await ev(`document.querySelector('[data-p=ajustes]').click()`)
  const auto = perfil === 'auto'
  const previous = await profileState()
  await ev(`(() => {
    const toggle = document.getElementById('perfilAuto')
    if (toggle.checked !== ${auto}) toggle.click()
  })()`)
  if (!auto) {
    if (previous.perfilAuto) {
      const locked = await profileState()
      comprueba(!locked.perfilAuto && locked.perfil === previous.perfil &&
        await ev("document.getElementById('selPerfil').value") === previous.perfil,
      'switching off automatic tuning preserves the current effective priority')
    }
    await ev(`(() => {
      const s = document.getElementById('selPerfil')
      if (s.closest('[hidden]')) throw new Error('Manual priority is still hidden')
      s.value = '${perfil}'
      s.dispatchEvent(new Event('change'))
    })()`)
  }
  await sleep(1500)
  const chosen = await profileState()
  const consistent = await ev(`document.getElementById('perfilAuto').checked === ${auto} &&
    document.getElementById('prioridad').hidden === ${auto}`)
  if (!consistent || (auto ? !chosen.perfilAuto : chosen.perfilAuto || chosen.perfil !== perfil)) {
    shot('profile-' + perfil + '-mismatch')
    throw new Error('Profile change not accepted: ' + perfil + ' got ' + chosen.perfil)
  }
  await ev(`document.getElementById('dlgSi').click()`)
  await ev(`document.querySelector('[data-p=jugar]').click()`)
  await sleep(500)
}
const profileState = async () => JSON.parse(await ev('SC.estado()'))
const initial = await profileState()
comprueba(initial.gpuDetectada, 'EGL reports the Android renderer')
comprueba(initial.bateria === false, 'battery cap is off on a new account')
await ev("document.getElementById('chkBateria').click()")
comprueba((await profileState()).bateria, 'battery cap opt-in')
await ev("document.getElementById('chkBateria').click()")
comprueba(!(await profileState()).bateria, 'battery cap opt-out')
comprueba(initial.perfilAuto && ['lite', 'movil', 'pro'].includes(initial.perfil), 'automatic profile on first start')
const modeVisible = (auto) => ev(`document.getElementById('perfilNombre').textContent === 'Rendimiento' &&
  document.getElementById('perfilAuto').checked === ${auto} &&
  document.getElementById('prioridad').hidden === ${auto} &&
  document.getElementById('perfilModo').textContent.startsWith(${JSON.stringify(auto ? 'Automático' : 'Manual')}) &&
  !/\\b(?:super\\s*)?(?:lite|pro)\\b/i.test(document.getElementById('selPerfil').textContent)`)
comprueba(await modeVisible(true), 'automatic mode hides the priority control at startup')
await elige('lite')
comprueba(await modeVisible(false), 'manual mode exposes goals without pack names')
comprueba(!(await profileState()).perfilAuto && (await profileState()).perfil === 'lite', 'manual SuperLite survives refresh')
const extraKeys = ['voicechat', 'emotecraft', 'xaerominimap', 'xaeroworldmap']
const extrasOf = async () => (await profileState()).extras
const off = await extrasOf()
comprueba(extraKeys.every(k => off[k] === 'off') && !off.touch && !off.languages, 'SuperLite downloads no extras by default')
await ev(`document.querySelector('[data-p=ajustes]').click();document.getElementById('btnExtras').click()`)
// On the software renderer the previous tab can remain on screen after a DOM update.
await sleep(2400)
comprueba(await visible('#extras') && await visible('#dlgSi'), 'extras are visible before changing the selection')
shot('ui-4-extras')
for (const id of [...extraKeys, 'touch', 'languages']) {
  await ev(`document.querySelector('[data-extra="${id}"]').click()`)
}
const enabled = await extrasOf()
comprueba(extraKeys.every(k => enabled[k] === 'on') && enabled.touch && enabled.languages && enabled.mic === off.mic,
  'touch and all extras opt in without changing microphone permissions')
await ev(`document.getElementById('dlgSi').click();SC.ajuste('extras','pro/voicechat/0');SC.ajuste('extras','lite/other/1')`)
comprueba((await extrasOf()).voicechat === 'on' && !('other' in await extrasOf()), 'reject a stale profile and unlisted mods')
await elige('pro')
const proExtras = await extrasOf()
comprueba(proExtras.languages, 'all game languages stay enabled when changing profiles')
comprueba(extraKeys.every(k => proExtras[k] === 'base'), 'PRO uses its own mods, never duplicate downloads')
await elige('lite')
const back = await extrasOf()
comprueba(extraKeys.every(k => back[k] === 'on'), 'returning to SuperLite preserves its extras')
for (const id of [...extraKeys, 'touch', 'languages']) await ev(`SC.ajuste('extras','lite/${id}/0')`)
await elige('auto')
comprueba((await profileState()).perfilAuto && (await profileState()).perfil === initial.perfil, 'automatic device choice restored')
await elige('movil')
comprueba(!(await profileState()).perfilAuto && (await profileState()).perfil === 'movil', 'manual Lite before installation')
const lightExtras = await extrasOf()
comprueba(lightExtras.voicechat === 'base' && lightExtras.emotecraft === 'base' &&
  lightExtras.xaerominimap === 'off' && lightExtras.xaeroworldmap === 'off' && !lightExtras.touch && !lightExtras.languages,
  'Lite keeps voice and emotes with neither map enabled')
// SC_PACK_PRUEBA (workflow input pack_prueba): a not yet published mobile modpack manifest, installed instead of the
// live one so a new pack is tried here before players get it (12-11: sc-menus-cliente 1.8.2 + sc-memoria-cliente 1.7.0)
sampleRam('before-install')
const real = await (await fetch(PACK_PRUEBA || packManifest(''))).json()
if (PACK_PRUEBA) {
  informe.push(`INFO test modpack ${real.version}`)
  await ev(`SC.debug('debug_manifest_url', ${JSON.stringify(PACK_PRUEBA)})`)
}
await play()
const t0 = Date.now()
comprueba(await esperaPack(real.version, 15, 'ui-5-instalando'), `JUGAR installs the server modpack ${real.version} (${Math.round((Date.now() - t0) / 1000)} s)`)
pasosLentos('install steps')
// The global speed timer keeps ticking once a second after the install completes.
// A leaked listener used to reopen the loading page at 99% even after a successful update.
await sleep(2200)
comprueba(!await visible('#pCarga') && await visible('#btnJugar'), 'the play screen stays open after two idle speed samples')
sampleRam('after-install')
shot('ui-6-instalado')
const run = adb('find', '/sdcard/SCLauncher', '-maxdepth', '4', '-type', 'd', '-name', "'SC Cobblemon'").split('\n')[0]
comprueba(run.length > 0, `instance folder exists: ${run}`)
const mods = run ? adb('ls', `'${run}/mods'`).split('\n').filter((x) => x.endsWith('.jar')) : []
comprueba(mods.some((m) => m.startsWith('Cobblemon-fabric-')), `instance has the mods (${mods.length} jars, Cobblemon included)`)
comprueba(run && adb('ls', `'${run}/resourcepacks'`).includes('SC-Pack-Movil.zip'), 'instance has the mobile resource pack')
comprueba((await ev(`document.getElementById('perfilDetalle').textContent`)) === 'Versión instalada · ' + real.version.split('-')[0], 'home card shows the installed modpack version')

// Inspect the real Mojang index and the object cache, not the progress label.
const translationAudit = (phase, expected) => {
  const base = '/sdcard/SCLauncher/.minecraft/assets'
  const index = JSON.parse(adb('cat', base + '/indexes/17.json')).objects
  const installed = new Set(adb('find', base + '/objects', '-type', 'f').split(/\r?\n/))
  const names = Object.keys(index).filter(name => /^minecraft\/lang\/[a-z0-9_]+\.json$/.test(name))
  const missing = names.filter(name => {
    const h = index[name].hash
    return !installed.has(base + '/objects/' + h.slice(0, 2) + '/' + h)
  })
  const bytes = missing.reduce((n, name) => n + index[name].size, 0)
  const present = lang => names.includes('minecraft/lang/' + lang + '.json') && !missing.includes('minecraft/lang/' + lang + '.json')
  const mandatory = names.filter(name => /^minecraft\/lang\/(es|en)_/.test(name))
  const ok = mandatory.length >= 2 && mandatory.every(name => !missing.includes(name)) &&
    (expected === 'all' ? !missing.length : (missing.length > 50 && (expected === 'selected' ? present('de_de') : !present('de_de'))))
  writeFileSync('evidence/translations-' + phase + '.json', JSON.stringify({
    total: names.length, skipped: missing.length, bytes, included: names.filter(name => !missing.includes(name))
  }, null, 2))
  comprueba(ok, phase + ' languages (' + expected + '): ' + missing.length + ' of ' + names.length + ' skipped, ' + bytes + ' bytes')
}
translationAudit('initial', 'automatic')

// A fresh Móvil install ships its own emotes even when optional extras are off.
const emotesOnDisk = () => adb('sh', '-c', `"cd '${run}/emotes/sc' && sha256sum *"`).split(/\r?\n/).sort()
const initialEmotes = stagedFamily ? emotesOnDisk() : null
if (initialEmotes) comprueba(initialEmotes.length > 0 && initialEmotes.some(row => row.endsWith('.emotecraft')),
  'the fresh Android installation extracted the bundled emote catalog')

// player data must survive an update
adb('sh', '-c', `"echo sc_ci_option:1 >> '${run}/options.txt'"`)
// and a first install cut short (no modpack.cfg, a leftover jar) must be installed again, not fail (seen 27-10)
adb('sh', '-c', `"rm -f '${run}/modpack.cfg'; echo x > '${run}/mods/resto-ci.jar'"`)
const ci = JSON.parse(execFileSync('cat', ['packci/sc-pack.json']).toString())
await ev(`SC.debug('debug_manifest_url', 'http://10.0.2.2:8000/sc-pack.json')`)
await play()
const t1 = Date.now()
comprueba(await esperaPack(ci.version, 15, 'ui-7-actualizando'), `a newly published pack (${ci.version}) is applied on JUGAR (${Math.round((Date.now() - t1) / 1000)} s)`)
pasosLentos('update without modpack.cfg, steps')
comprueba(adb('cat', `'${run}/config/sc-ci-marker.txt'`).includes(ci.version), 'the new pack files are in the instance')
comprueba(adb('cat', `'${run}/options.txt'`).includes('sc_ci_option:1'), "the player's options.txt survived the update")
const mods2 = adb('ls', `'${run}/mods'`).split('\n').filter((x) => x.endsWith('.jar'))
comprueba(mods2.length === mods.length, `mods still complete after the update (${mods2.length})`)
comprueba(!mods2.includes('resto-ci.jar') && adb('sh', '-c', `"test -f '${run}/modpack.cfg' && echo si"`) === 'si',
  'an instance without modpack.cfg (install cut short) is installed again cleanly')
const oldBackup = adb('cat', `'${run}'/sc-backup-mods-*/resto-ci.jar`)
const claimed = adb('run-as', pkg, 'grep', '-c', 'installed-sc-managed-', 'shared_prefs/sc.xml')
const recovered = adb('ls', `'${run}'/sc-backup-mods-*/`).split(/\r?\n/).filter(name => name.endsWith('.jar'))
comprueba(oldBackup === 'x' && claimed === '1' && recovered.length === 1 && recovered[0] === 'resto-ci.jar',
  'lost cfg keeps the unlisted jar in backup and reuses the managed files')
// a normal update (cfg present now) must not copy the instance to .minecraft/backup (FCL's update task did, 27-10)
const beforeCfg = adb('stat', '-c', '%Y', `'${run}/modpack.cfg'`)
const damaged = mods2.find(name => /^sc-memoria-cliente-[a-zA-Z0-9.+_-]+\.jar$/.test(name))
if (!damaged) throw new Error('No SC mod for the recovery check')
const modDigest = () => adb('sha256sum', `'${run}/mods/${damaged}'`).split(' ')[0]
const beforeMod = modDigest()
adb('sh', '-c', `"echo damaged > '${run}/mods/${damaged}'"`)
const ci2 = { version: ci.version + '-2' }
await ev(`(() => {
  const detail = document.getElementById('cargaCuenta')
  const samples = window.scCiProgress = new Set()
  window.scCiObserver = new MutationObserver(() => samples.add(detail.textContent))
  window.scCiObserver.observe(detail, { childList: true, subtree: true, characterData: true })
})()`)
execFileSync('sh', ['-c', `sed -i 's/"version": *"[^"]*"/"version":"${ci2.version}"/' packci/sc-pack.json`])
await play()
const t2 = Date.now()
comprueba(await esperaPack(ci2.version, 15, 'ui-7b-actualizando'), `a second update is applied (${Math.round((Date.now() - t2) / 1000)} s)`)
const labels = await ev('window.scCiObserver.disconnect(); Array.from(window.scCiProgress)')
comprueba(labels.includes('Texturas del juego') && labels.includes('Mods del juego') && !labels.some(l => /\.zip|\.jar/i.test(l)),
  'file verification names mods and textures without internal file names')
comprueba(beforeCfg === adb('stat', '-c', '%Y', `'${run}/modpack.cfg'`) && beforeMod === modDigest(),
  'same archive skips reinstallation and still repairs a damaged SC mod byte for byte')
pasosLentos('update with an unchanged pack, steps')
comprueba(!adb('sh', '-c', `"ls '${run}/../../backup' 2>/dev/null || true"`).includes('SC Cobblemon-'), 'updates leave no copy of the instance in .minecraft/backup')
await ev(`SC.debug('debug_manifest_url', ${JSON.stringify(PACK_PRUEBA)})`)

// repair: a broken mod is detected by its hash and downloaded again
const victima = mods.find((m) => m.startsWith('Cobblemon-fabric-'))
adb('sh', '-c', `"echo roto > '${run}/mods/${victima}'"`)
await ev(`document.getElementById('velo').hidden = true`)
await ev(`SC.reparar()`)
let reparado = false
for (let s = 0; s < 600 && !reparado; s += 5) {
  await sleep(5000)
  reparado = await visible('#velo') && (await ev(`document.getElementById('dlgTitulo').textContent`)) === 'Reparar archivos'
  if (!reparado && await visible('#avisoError')) { informe.push('     error card: ' + await ev(`document.getElementById('errTitulo').textContent + ' · ' + document.getElementById('errTexto').textContent`)); break }
}
const tam = Number(adb('stat', '-c', '%s', `'${run}/mods/${victima}'`))
comprueba(reparado && tam > 1_000_000, `«Reparar archivos» restores a broken mod (${victima}: ${tam} bytes)`)
shot('ui-8-reparado')
await ev(`document.getElementById('dlgSi').click()`)

// quickPlay: the instance points at the server
await sleep(3000)
comprueba(adb('cat', `'${run}/fclversion.cfg'`).includes('mc.servidorcobblemon.es'), 'instance settings (fclversion.cfg) carry the server address for quickPlay')

const scLog = () => adb('logcat', '-d', '-s', 'SC:I')
// This comparison uses the same default artwork as the 0.1.33 low-memory run.
const customArt = false
comprueba(!scLog().includes('Advanced artwork'), 'advanced backgrounds stay undecoded behind the launcher')
if (customArt) {
  // This fresh emulator has no player files. Use the APK's own harbor as a custom wallpaper.
  const harbor = execFileSync('unzip', ['-p', 'packci/app-ci.apk', 'assets/sc_ui/img/puerto.webp'])
  adb('run-as', pkg, 'mkdir', '-p', 'files/background')
  execFileSync('adb', ['shell', '-T', 'run-as', pkg, 'tee', 'files/background/lt.png', 'files/background/dk.png'],
    { input: harbor, stdio: ['pipe', 'ignore', 'pipe'] })
}
adb('run-as', pkg, 'touch', 'files/sc-ci-refresh-advanced')
adb('dumpsys', 'gfxinfo', pkg, 'reset')
await ev(`SC.avanzado()`)
await sleep(1500)
const nativeScreen = scLog()
comprueba(nativeScreen.includes('Advanced refresh during decode') &&
  (nativeScreen.match(/Advanced requesting artwork/g) || []).length === 1,
  'speed and alpha changes preserve the pending decode')
const loadedArt = nativeScreen.match(/Advanced artwork custom=\w+ bytes=\d+/g) || []
const readyArt = nativeScreen.match(/Advanced shown success=true ms=(\d+)/)
comprueba(loadedArt.length === 1 && loadedArt[0].includes('custom=' + customArt) && Boolean(readyArt),
  `advanced screen uses one selected background: ${loadedArt.join(', ')} in ${readyArt?.[1]} ms`)
writeFileSync('evidence/advanced-gfx.txt', adb('dumpsys', 'gfxinfo', pkg).split('\n')
  .filter(l => /Janky frames|frames rendered|percentile|Slow UI thread|Missed Vsync/i.test(l)).join('\n') + '\n')
shot('ui-6-avanzado-fcl')
execFileSync('adb', ['shell', 'input', 'keyevent', 'KEYCODE_BACK'])
await sleep(1500)
comprueba(await ev(`document.visibilityState === 'visible' && !document.getElementById('vInicio').hidden`), 'back from FCL home brings our screens back')
shot('ui-7-vuelta')

const openings = () => [...scLog().matchAll(/Advanced shown success=true ms=(\d+) dark=(true|false) opening=true/g)]
const originalDark = openings().at(-1)?.[2] === 'true'
const night = async dark => {
  adb('cmd', 'uimode', 'night', dark ? 'yes' : 'no')
  await sleep(1800)
}
const backToLauncher = async () => {
  adb('input', 'keyevent', 'KEYCODE_BACK')
  await sleep(1200)
  return ev(`document.visibilityState === 'visible' && !document.getElementById('vInicio').hidden`)
}
await ev(`SC.avanzado()`)
await sleep(1200)
comprueba(await backToLauncher() && openings().length === 2, 'same background opens and closes twice')
// Force a different bitmap. Cancel after queuing the decode but before the main thread
// can apply it. The launcher must remain visible and the next request must succeed.
await night(!originalDark)
adb('run-as', pkg, 'touch', 'files/sc-ci-cancel-advanced')
await ev(`SC.avanzado()`)
await sleep(1000)
comprueba(scLog().includes('Advanced test cancellation requested') && openings().length === 2 &&
  await ev(`document.visibilityState === 'visible'`), 'cancelled native screen stays hidden')
await ev(`SC.avanzado()`)
await sleep(1600)
comprueba(openings().length === 3 && openings().at(-1)[2] === String(!originalDark), 'reopen after cancelled decode')
// The system mode command can return before the app receives its configuration.
// Match a new, timestamped native completion. Keep the 1800 ms drawing budget
// independent of the bounded time needed to deliver the command and read logcat.
function newThemeResult(prior, log, dark) {
  const fresh = log.split('\n').filter(line => !prior.has(line))
  const requested = fresh.findLastIndex(line => line.includes('Advanced requesting artwork'))
  if (requested < 0) return null
  for (const line of fresh.slice(requested + 1)) {
    const m = line.match(/Advanced shown success=(true|false) ms=(\d+) dark=(true|false) opening=false/)
    if (m && m[3] === String(dark)) return { success: m[1] === 'true', ms: Number(m[2]) }
  }
  return null
}
for (const dark of [originalDark, !originalDark, originalDark]) {
  adb('dumpsys', 'gfxinfo', pkg, 'reset')
  const prior = new Set(scLog().split('\n'))
  const deadline = Date.now() + 5000
  await night(dark)
  let result = null
  while (!result && Date.now() < deadline) {
    result = newThemeResult(prior, scLog(), dark)
    if (!result) await sleep(250)
  }
  const resumed = adb('dumpsys', 'activity', 'activities').split('\n').some(l => /ResumedActivity.*MainActivity/.test(l))
  const mode = adb('cmd', 'uimode', 'night').trim().split(/\s+/).at(-1)
  comprueba(result?.success && result.ms <= 1800 && resumed && mode === (dark ? 'yes' : 'no'),
    `native theme dark=${dark} in ${result?.ms ?? 'missing'} ms (foreground=${resumed}, mode=${mode})`)
  writeFileSync(`evidence/advanced-${dark ? 'dark' : 'light'}-gfx.txt`, adb('dumpsys', 'gfxinfo', pkg).split('\n')
    .filter(l => /Janky frames|frames rendered|percentile|Slow UI thread|Missed Vsync/i.test(l)).join('\n') + '\n')
}
const decodeRecords = scLog().match(/Advanced artwork custom=\w+ bytes=\d+ ui=\w+/g) || []
comprueba(decodeRecords.length >= 2 && decodeRecords.every(s => s.includes('custom=' + customArt) && s.includes('ui=false')),
  'both native wallpapers decoded off the main thread')
const checkTheme = async (action, ms) => {
  adb('run-as', pkg, 'touch', 'files/sc-ci-theme')
  await ev(`SC.debug('debug_theme_check', '${action}')`)
  await sleep(ms)
}
await checkTheme('settings', 2200)
const beforePalette = scLog().split('Advanced requesting artwork').length
await checkTheme('palette', 2500)
const paletteLog = scLog()
comprueba(paletteLog.includes('Advanced palette applied THEME_COLOR_DARK_FETCH') &&
  paletteLog.includes('Advanced palette applied THEME_COLOR2_DARK_FETCH') &&
  paletteLog.split('Advanced requesting artwork').length === beforePalette,
  'both palette fields apply independently without reloading the background')
await checkTheme('home', 1500)
comprueba(await backToLauncher(), 'launcher resumes after theme changes')
await checkTheme('controller', 3000)
const editor = adb('dumpsys', 'activity', 'activities').split('\n').some(l => /ResumedActivity.*ControllerActivity/.test(l))
comprueba(editor && scLog().includes('Controller background ready'), 'controller editor displays the active background')
if (editor) comprueba(await backToLauncher(), 'launcher returns from controller editor')

// ---- Phase 5: a newer app on our website is offered, downloaded, checked and handed to Android's installer ----
await ev(`SC.debug('debug_app_manifest_url', 'http://10.0.2.2:8000/sc-app.json')`)
await ev(`SC.buscarActualizacion()`)
// Since 0.1.6 the update downloads and installs by itself on Wi-Fi (the emulator's network is unmetered) and only
// asks first on mobile data, or when a modpack check is running («Nueva versión de la app», since 0.1.20 the compulsory
// «Actualiza la app» → «Actualizar»; the old title alone made the run of 29-10 fail): either way the installer must open.
let dialogo = false
let instalador = ''
for (let s = 0; s < 240 && !instalador; s += 3) {
  await sleep(3000)
  if (!dialogo && await visible('#velo') && ['Nueva versión de la app', 'Actualiza la app'].includes(await ev(`document.getElementById('dlgTitulo').textContent`))) {
    dialogo = true
    shot('ui-8b-app-nueva')
    await ev(`document.getElementById('dlgSi').click()`)
  }
  const top = execFileSync('adb', ['shell', 'dumpsys', 'activity', 'activities']).toString().split('\n').filter((l) => /ResumedActivity/.test(l)).join(' ')
  instalador = /packageinstaller/i.test(top) ? top.trim().slice(0, 160) : ''
  if (!instalador && await visible('#avisoError')) { informe.push('     error card: ' + await ev(`document.getElementById('errTitulo').textContent + ' · ' + document.getElementById('errTexto').textContent`)); break }
}
comprueba(!!instalador, `a newer app on the website is downloaded, checked and handed to Android's installer (${dialogo ? 'after «Actualizar»' : 'by itself on Wi-Fi'}: ${instalador || 'not opened'})`)
// The activity can be resumed while the last launcher frame is still on screen.
if (instalador) {
  for (let i = 0; i < 12; i++) {
    await sleep(250)
    if (/mCurrentFocus[^\n]*packageinstaller/i.test(adb('dumpsys', 'window', 'displays'))) break
  }
  await sleep(2000)
}
shot('ui-8c-instalador')
if (instalador) { execFileSync('adb', ['shell', 'input', 'keyevent', 'KEYCODE_BACK']); await sleep(2500) }
await ev(`SC.debug('debug_app_manifest_url', '')`)

comprueba(errores.length === 0, `no JS errors (${errores.length})`)

// Real launch: the game process starts with quickPlay to our server. The emulator has no real GPU, so reaching the
// server is only reported (it is checked on real phones in phase 6); the launch itself must happen.
// Quick test on every version; the long one (this phase + the game watched 20 min) by hand or on Sundays (SC_PRUEBA)
const COMPLETA = process.env.SC_PRUEBA === 'completa'
const EXTRAS = process.env.SC_PRUEBA === 'extras'
informe.push('INFO ' + `emulator test: ${process.env.SC_PRUEBA}`)
if (COMPLETA) {
// ---- Phase 6: the two phone modpacks. PRO is installed over the light one, the light one back (PRO's mods must go),
// and the game below runs PRO, which tells which of its mods start on Android. ----
const PRO = packManifest('-pro')
const pro = await (await fetch(PRO + '?t=' + Date.now())).json()
const listaMods = () => adb('ls', `'${run}/mods'`).split('\n').filter((x) => x.endsWith('.jar'))
await ev(`SC.debug('debug_no_launch', '1')`)
await ev(`SC.debug('debug_manifest_pro_url', '${PRO}')`)
await ev(`document.querySelector('[data-p=ajustes]').click()`)
await sleep(800)
shot('ui-10-ajustes-modpack')
await elige('pro')
comprueba((await ev(`document.getElementById('perfilDetalle').textContent`)) === 'Se aplica al pulsar JUGAR', 'a pending graphics change explains when it takes effect')
const t3 = Date.now()
await play()
comprueba(await esperaPack(pro.version, 25, 'ui-10-instalando-pro', 'pro'), `JUGAR installs Móvil PRO ${pro.version} (${Math.round((Date.now() - t3) / 1000)} s)`)
const modsPro = listaMods()
comprueba(modsPro.length > mods.length && modsPro.some((m) => m.startsWith('entity_model_features')) && !modsPro.some((m) => /^(Ixeris|iris-fabric|BorderlessFullscreen)/.test(m)),
  `PRO has its mods without the desktop-only ones (${modsPro.length} jars)`)
comprueba(adb('cat', `'${run}/options.txt'`).includes('sc_ci_option:1'), "the player's options.txt survived the switch to PRO")
// the keys the PRO pack sets for its own mods reach a player who comes from Móvil (Felix 12-11: Xaero's map stayed on M,
// the key of the «Pokémon» touch button, and opened instead of the Pokémon menu)
const teclaMapa = async () => {
  for (let i = 0; i < 15; i++) {
    const l = adb('sh', '-c', `"grep '^key_gui.xaero_open_map:' '${run}/options.txt' || true"`).trim()
    if (l === 'key_gui.xaero_open_map:key.keyboard.n') return l
    await sleep(1000)
  }
  return adb('sh', '-c', `"grep '^key_gui.xaero_open_map:' '${run}/options.txt' || true"`).trim()
}
comprueba((await teclaMapa()) === 'key_gui.xaero_open_map:key.keyboard.n', "PRO's map key (N) reached the player's options.txt")
// PRO keeps the PC SC-Pack.zip whole (Felix 27-10, movil_pro.js), not the phone pack
const packsPro = adb('grep', 'resourcePacks', `'${run}/options.txt'`)
comprueba(/file\/SC-Pack\.zip/.test(packsPro) && !/file\/SC-Pack-Movil\.zip/.test(packsPro), 'PRO uses the PC resource pack (SC-Pack.zip)')
comprueba((await ev(`document.getElementById('perfilDetalle').textContent`)) === 'Versión instalada · ' + pro.version.split('-')[0], 'home card shows the installed version after a switch')
await elige('movil')
const t4 = Date.now()
await play()
comprueba(await esperaPack(real.version, 20, 'ui-10-vuelta-movil', 'movil'), `back to the light modpack ${real.version} (${Math.round((Date.now() - t4) / 1000)} s)`)
const modsVuelta = listaMods()
comprueba(modsVuelta.length === mods.length && !modsVuelta.some((m) => m.startsWith('entity_model_features')), `PRO's mods are gone after switching back (${modsVuelta.length} jars)`)
comprueba(adb('cat', `'${run}/options.txt'`).includes('sc_ci_option:1'), "the player's options.txt survived the switch back")
// a PRO player from before the fix has the map written on M: it moves to N before the game
adb('sh', '-c', `"sed -i 's/^key_gui.xaero_open_map:.*/key_gui.xaero_open_map:key.keyboard.m/' '${run}/options.txt'"`)
comprueba(adb('cat', `'${run}/options.txt'`).includes('key_gui.xaero_open_map:key.keyboard.m'), 'test set-up: map key written on M')
await elige('pro')
await play()
comprueba(await esperaPack(pro.version, 20, 'ui-10-pro-otra-vez', 'pro'), 'PRO again, for the game check')
comprueba((await teclaMapa()) === 'key_gui.xaero_open_map:key.keyboard.n', 'a map key left on M (same as «Pokémon») moves to N')
}

// Only the isolated debug emulator moves the old catalog aside to simulate a
// fresh Lite opt-in. Verify the actual installed files after the game starts.
let stagedEmotes = null
if (EXTRAS) {
  const sentinel = run + '/mods/sc-ci-personal.jar.disabled'
  const clean = () => adb('cat', `'${run}/options.txt'`).includes('sc_ci_option:1') &&
    adb('cat', `'${run}/sc-ci-personal.txt'`) === 'untouched' && adb('cat', `'${sentinel}'`) === 'untouched'
  adb('sh', '-c', `"echo untouched > '${run}/sc-ci-personal.txt'; echo untouched > '${sentinel}'"`)

  const interrupt = async target => {
    await play()
    // Observe the rendered WebView itself. A cached extraction can cross the
    // cancellation window between two remote debugger round trips.
    const sample = await ev(`new Promise(resolve => {
      const byId = id => document.getElementById(id)
      const panel = byId('pCarga')
      const cancel = byId('btnCargaCancelar')
      const positions = []
      const start = Date.now()
      const observer = new MutationObserver(inspect)
      const timer = setInterval(inspect, 500)
      function finish(result) {
        observer.disconnect()
        clearInterval(timer)
        resolve({ ...result, positions })
      }
      function inspect() {
        const elapsed = Date.now() - start
        if ((!byId('avisoError').hidden && byId('avisoError').offsetWidth) ||
            elapsed > 600000 || (elapsed > 6250 && panel.hidden)) return finish({ pct: 0 })
        if (panel.hidden || cancel.disabled || cancel.hidden ||
            !byId('cargaTitulo').textContent.startsWith('Descomprimiendo')) return
        const pct = parseInt(byId('cargaPct').textContent, 10)
        if (!Number.isFinite(pct)) return
        if (positions[positions.length - 1] !== pct && positions.length < 120) positions.push(pct)
        if (pct < 25 || pct >= 95) return
        const bar = getComputedStyle(byId('cargaPista'))
        const inner = parseFloat(bar.width) - parseFloat(bar.paddingLeft) - parseFloat(bar.paddingRight)
        const shown = parseFloat(getComputedStyle(byId('cargaRelleno')).width) * 100 / inner
        finish({ pct, shown })
        cancel.click()
      }
      observer.observe(panel, { subtree: true, childList: true, characterData: true, attributes: true })
      inspect()
    })`)
    const at = sample.pct
    informe.push('INFO extraction percentages before cancellation on ' + target + ': ' + sample.positions.join(','))
    if (at > 0) {
      comprueba(Number.isFinite(sample.shown) && Math.abs(sample.shown - at) < 0.15,
        'extraction bar matches its label on ' + target + ' (' + sample.shown + '% vs ' + at + '%)')
    }
    let cancelled = false
    if (at > 0) {
      shot('extras-during-fcl-' + target)
      for (let n = 0; n < 100; n++) {
        await sleep(1000)
        if (!await visible('#pCarga')) {
          cancelled = (await packDe()) === '' && !await visible('#avisoError')
          break
        }
      }
    }
    const pending = adb('run-as', pkg, 'ls', 'files').split(/\s+/).filter(name => /^sc-managed-[0-9a-f]{64}$/.test(name))
    comprueba(cancelled && clean() && pending.length === 1,
      'cancel during extraction of ' + target + ' keeps options, player files and recovery inventory (' + at + '%)')
    if (!cancelled) throw new Error('Did not interrupt the extraction of ' + target)
  }
  // A genuine PRO manifest and two kinds of PRO-only mods exercise both FCL cleanup passes.
  // Keep fixtures in the disposable staged-family emulator, away from normal releases.
  const cfgCopy = run + '/sc-ci-valid-pro.cfg'
  const currentCfg = run + '/modpack.cfg'
  const collisions = [
    'resourcepacks/SC-Pack.zip',
    'mods/BetterThirdPerson-Fabric-1.21-1.9.0.jar',
    'mods/sc-lockserver-1.1.0.jar'
  ]
  let capturedPro = false
  const collisionBytesIntact = () => collisions.every(name =>
    adb('cat', "'" + run + '/' + name + "'") === 'sc-ci-original')
  const verifySet = target => {
    const cfg = JSON.parse(execFileSync('adb', ['shell', 'cat', "'" + run + "/modpack.cfg'"],
      { maxBuffer: 32 * 1024 * 1024, timeout: 30000 }).toString())
    const expected = new Set([...cfg.manifest.files.filter(f => f.env?.client !== 'unsupported'), ...cfg.overrides]
      .map(f => f.path).filter(path => /^mods\/[^/]+\.jar$|^resourcepacks\/[^/]+\.zip$/i.test(path)))
    const actual = new Set(['mods', 'resourcepacks'].flatMap(dir =>
      adb('ls', '-1', "'" + run + '/' + dir + "'").split(/\r?\n/).map(name => dir + '/' + name)
        .filter(path => /^mods\/[^/]+\.jar$|^resourcepacks\/[^/]+\.zip$/i.test(path))))
    if (stagedFamily && target === 'pro' && !capturedPro) {
      if (run !== '/sdcard/SCLauncher/.minecraft/versions/SC Cobblemon' ||
          !collisions.slice(0, 2).every(name => cfg.manifest.files.some(f => f.path === name)) ||
          !cfg.overrides.some(f => f.path === collisions[2])) throw new Error('Unexpected collision fixtures')
      adb('cp', "'" + currentCfg + "'", "'" + cfgCopy + "'")
      capturedPro = true
    }
    const extra = [...actual].filter(p => !expected.has(p))
    const missing = [...expected].filter(p => !actual.has(p))
    const pending = adb('run-as', pkg, 'ls', 'files').split(/\s+/).some(name => name.startsWith('sc-managed-'))
    comprueba(expected.size > 0 && !pending && !extra.length && !missing.length,
      target + ' matches the exact managed mod and pack set (' + actual.size +
        ' files, extra=' + extra.join(',') + ', missing=' + missing.join(',') + ')')
  }
  await elige('lite')
  for (const id of [...extraKeys, 'touch', 'languages']) await ev(`SC.ajuste('extras','lite/${id}/1')`)
  await interrupt('lite')
  let from = 'movil'
  for (const target of ['lite', 'pro', 'movil', 'pro', 'lite', 'movil', 'lite']) {
    const collisionTest = stagedFamily && from === 'lite' && target === 'movil'
    if (from === 'lite' && target === 'movil') {
      // After the second cancellation, select a different destination.
      if (collisionTest) {
        if (!capturedPro) throw new Error('Missing prior PRO configuration')
        for (const name of collisions) {
          const path = "'" + run + '/' + name + "'"
          adb('test', '!', '-e', path, '&&', 'printf', 'sc-ci-original', '>', path)
        }
        if (!collisionBytesIntact()) throw new Error('Failed to prepare player files')
      }
      await elige('pro')
      await interrupt('pro')
      if (collisionTest) {
        comprueba(collisionBytesIntact(), 'PRO cancellation restored all three personal files immediately')
        // Force the valid intermediate cfg race regardless of which extraction task won.
        adb('cp', "'" + cfgCopy + "'", "'" + currentCfg + "'")
      }
    }
    await elige(target)
    await play()
    const ready = await esperaPack(await liveVersion(target), 18, 'extras-' + from + '-' + target, target)
    const state = await profileState()
    const modsHere = adb('ls', `'${run}/mods'`).split('\n')
    const duplicates = modsHere.filter(m => /^(voicechat-|emotecraft-|xaero)/i.test(m))
    const expected = target === 'lite' ? 0 : target === 'movil' ? 2 : 4
    comprueba(ready && state.perfilInstalado === target && clean() && duplicates.length === expected,
      `transition ${from} -> ${target} preserves files, bundled count ${duplicates.length}/${expected}`)
    if (!ready) throw new Error('transition failed at ' + target)
    if (collisionTest) {
      const intact = collisionBytesIntact()
      comprueba(intact, 'manifest and override cleanup preserved all three personal files on retry')
      if (!intact) throw new Error('A personal file was replaced')
      // Only move the fixtures out of the active folders after checking their bytes.
      for (const [i, name] of collisions.entries()) {
        adb('mv', "'" + run + '/' + name + "'", "'" + run + '/sc-ci-preserved-' + i + "'")
      }
    }
    verifySet(target)
    from = target
  }
  const privateNames = () => adb('run-as', pkg, 'ls', 'files').split(/\s+/)
  if (stagedFamily || privateNames().includes('sc-emotes.json')) {
    if (run !== '/sdcard/SCLauncher/.minecraft/versions/SC Cobblemon') throw new Error('Unexpected emulator instance')
    stagedEmotes = emotesOnDisk()
    if (initialEmotes) comprueba(stagedEmotes.length === initialEmotes.length &&
      stagedEmotes.every((row, i) => row === initialEmotes[i]), 'all bundled emotes survived the profile changes')
    const valid = stagedEmotes.length >= 2 && stagedEmotes.every(row => /^[a-f0-9]{64}\s+[A-Za-z0-9][A-Za-z0-9_. -]*\.(emotecraft|png)$/.test(row))
    if (!valid || !privateNames().includes('sc-emotes.json')) throw new Error('Missing emote catalog or index')
    adb('mv', `'${run}/emotes/sc'`, `'${run}/sc-ci-previous-emotes'`)
    comprueba(!privateNames().includes('sc-emotes-ready'), 'Lite keeps the bundled catalog without a premature download')
  }
  await ev("SC.ajuste('bateria','1')")
  const chosen = await extrasOf()
  comprueba(extraKeys.every(id => chosen[id] === 'on') && chosen.touch && chosen.languages, 'all SuperLite preferences survived six transitions')
  // No grant is requested simply because voice chat is enabled.
  comprueba(chosen.mic === false && off.mic === false, 'the microphone stays off during setup')
  const permission = 'android.permission.RECORD_AUDIO'
  if (!chosen.mic) {
    adb('pm', 'set-permission-flags', pkg, permission, 'user-set', 'user-fixed')
    await ev("SC.ajuste('extras','lite/mic/1')")
    await sleep(800)
    comprueba((await extrasOf()).micSettings, 'permanent denial offers Android settings')
    await ev("SC.ajuste('extras','lite/mic/1')")
    await sleep(1800)
    const foreground = adb('dumpsys', 'activity', 'activities').split('\n').filter(l => /ResumedActivity/.test(l)).join(' ')
    comprueba(/com\.android\.settings/.test(foreground), 'microphone settings link opens Android app permissions')
    adb('input', 'keyevent', 'KEYCODE_BACK')
    await sleep(1800)
    adb('pm', 'clear-permission-flags', pkg, permission, 'user-set', 'user-fixed')
    adb('pm', 'grant', pkg, permission)
    comprueba((await extrasOf()).mic, 'grant is reflected in Android settings')
  }
}
await ev(`SC.debug('debug_no_launch', '0')`)
// The game stops at its title screen: the menus are checked there, and the CI test account never joins the real server
await ev(`SC.debug('debug_no_server', '1')`)
if (COMPLETA) {
  // Simulate a player using a third language, on the isolated emulator with the full language option off.
  const opts = '/sdcard/SCLauncher/.minecraft/versions/SC Cobblemon/options.txt'
  adb('sh', '-c', `"sed -i '/^lang:/d' '${opts}' && echo lang:de_de >> '${opts}'"`)
  comprueba(adb('cat', `'${opts}'`).split(/\r?\n/).includes('lang:de_de'), 'test selected German in the game')
}
const priorScan = new Set(scLog().split('\n'))
const hasCobblemon = adb('ls', `'${run}/mods'`).split('\n').some(name => /^Cobblemon-fabric-.*\.jar$/i.test(name))
sampleRam('before-play')
await play()
let jvm = false
for (let s = 0; s < 120 && !jvm; s += 5) {
  await sleep(5000)
  jvm = /JVMActivity/.test(execFileSync('adb', ['shell', 'dumpsys', 'activity', 'activities']).toString().split('\n').filter((l) => /ResumedActivity/.test(l)).join(' '))
}
comprueba(jvm, 'JUGAR starts the game (JVMActivity in front)')
const tJuego = Date.now()
const launcherReleased = () => scLog().includes('Game active, launcher page released')
const releasedAtLaunch = launcherReleased()
sampleRam('start-game')
comprueba(hasCobblemon && scLog().split('\n').some(line => !priorScan.has(line) &&
  line.includes('Fabric descriptor read directly')), 'Cobblemon Fabric descriptor read directly during this launch')
const logcat = () => execFileSync('adb', ['logcat', '-d'], { maxBuffer: 256 * 1024 * 1024 }).toString()
if (EXTRAS) comprueba(/SC-performance.*Battery limit requested: true/.test(logcat()), 'battery cap reaches the launch arguments')
const leeLog = () => adb('sh', '-c', `"tail -c 200000 '${run}/logs/latest.log' 2>/dev/null"`)
await sleep(60000)
let caida = logcat().match(/Incompatible mods found|Mod discovery failed|Error analyzing \[[^\]]*\]|OpenJDK exited with code : \d+/g)
comprueba(!caida, `the game is still running 60 s after JUGAR (Fabric found the mods)${caida ? ': ' + [...new Set(caida)].join(' · ') : ''}`)
const startupSample = () => adb('sh', '-c', `"grep -h 'SC arranque:' /sdcard/SCLauncher/log/fcl.log* 2>/dev/null || true"`)
const firstStartSample = startupSample()
comprueba(releasedAtLaunch || launcherReleased(), 'launcher page released after the game opens')
sampleRam('game-60s')
translationAudit('game', EXTRAS ? 'all' : COMPLETA ? 'selected' : 'automatic')
// With a test modpack: its client mods did their start-up work (sc-memoria-cliente 1.7.0 starts Showdown off the main
// thread; sc-menus-cliente 1.8.2 ends a clean screens pass and leaves the quick-check stamp for the next start)
if (PACK_PRUEBA && !caida) {
  // Other SC Menus messages can arrive before and after the result. Only a completed sync counts.
  const completeSync = /SC Menus\] screens v\d+ (?:up to date|installed) \(/
  let l = ''
  for (let s = 0; s < 300; s += 15) {
    l = adb('sh', '-c', `"grep -E 'SC Memoria. Showdown|SC Menus. ' '${run}/logs/latest.log' 2>/dev/null || true"`)
    if (/SC Memoria\] Showdown\w* (active|off)/.test(l) && completeSync.test(l)) break
    await sleep(15000)
  }
  writeFileSync('evidence/mods-prueba.txt', l + '\n')
  const sd = (l.match(/.*SC Memoria\] Showdown.*/) || ['no line'])[0]
  comprueba(/SC Memoria\] Showdown\w* active/.test(sd), `sc-memoria-cliente starts Showdown off the main thread (${sd.slice(-160)})`)
  const menus = l.split('\n').find(line => completeSync.test(line)) || 'no line'
  comprueba(completeSync.test(menus), `sc-menus-cliente synced the screens (${menus.slice(-200)})`)
  const sello = adb('sh', '-c', `"cat '${run}/config/sc-menus-cliente/rapido.txt' 2>/dev/null || true"`)
  comprueba(sello.length > 0, `the clean pass left the quick-check stamp for the next start (rapido.txt: ${sello.slice(0, 80) || 'missing'})`)
}
// Loading on a phone-sized screen: a screenshot every minute shows when the title screen is ready and how it looks
const tiempos = []
const minutos = COMPLETA ? 20 : EXTRAS ? 5 : 0
for (let m = 1; m <= minutos && !caida; m++) {
  if (m === 5 || m === 10 || m === 20) sampleRam('game-' + m + 'min')
  shot(`ui-9-juego-${String(m).padStart(2, '0')}min`)
  const l = leeLog()
  tiempos.push(`${m} min: ${l.split('\n').filter(Boolean).length} lines, last: ${(l.trim().split('\n').pop() || '').slice(0, 160)}`)
  writeFileSync('evidence/juego-tiempos.txt', tiempos.join('\n') + '\n')
  if (m < minutos) await sleep(60000)
  caida = logcat().match(/OpenJDK exited with code : \d+|Incompatible mods found|Mod discovery failed|Mixin apply failed|crashed!/g)
}
// The screen digest is often ready after the 60 s process check. Keep the first
// sample and validate a complete SC-47 snapshot after the actual loading window.
// The quick run has no observation window, so give its screen sync a bounded wait.
{
  let lineas = firstStartSample
  for (let attempt = 0; !caida; attempt++) {
    const current = startupSample()
    if (current) lineas = current
    const last = lineas.trim().split('\n').filter(l => l.includes('c=SC-47')).at(-1) || ''
    if ((/[?&]s=\d+(&|$)/.test(last) && /[?&]l=\d+(&|$)/.test(last) && /SC arranque: fotograma /.test(lineas)) ||
        EXTRAS || COMPLETA || attempt >= 30) break
    await sleep(5000)
  }
  writeFileSync('evidence/arranque-sc47.txt', lineas + '\n')
  const phases = lineas.trim().split('\n').filter(l => l.includes('c=SC-47')).map(l => l.replace(/.*SC arranque: /, '').trim())
  const ultima = phases.at(-1) || ''
  const frame = phases.find(l => l.startsWith('fotograma '))
  comprueba(Boolean(frame), 'the game reached its first frame before the background recovery test')
  if (frame && !caida) {
    await sleep(2000) // allow the 250 ms native loading screen fade to finish
    sampleRam('game-after-frame')
  }
  const frameTime = frame && new URLSearchParams(frame.slice('fotograma '.length)).get('d')
  const seconds = Number(frameTime)
  const step = seconds < 60 ? 5 : seconds < 300 ? 20 : 60
  const validFrame = !frame || (/^\d+$/.test(frameTime) && seconds <= 900 && seconds % step === 0)
  const tiene = (k, re) => new RegExp('[?&]' + k + '=' + re + '(&|$)').test('?' + ultima.replace(/^[a-z]+ /, ''))
  comprueba(tiene('c', 'SC-47') && tiene('l', '\\d+') && tiene('s', '\\d+') && tiene('k', '(\\d+|x)') && validFrame && tiene('d', frame ? frameTime : 'x') && tiene('n', '\\d')
    && tiene('f', '[01]') && tiene('t', '\\d+') && tiene('g', '[a-z]+'), `SC-47 carries the start phases (${ultima.slice(0, 220) || 'no «SC arranque:» line in fcl.log'})`)
}
if (COMPLETA) comprueba(!caida, `Móvil PRO keeps running on Android while it loads (no mod crashed)${caida ? ': ' + [...new Set(caida)].join(' · ') : ''}`)
// Read one snapshot for all assertions. Android grep and separate calls can lose a long
// reload line or disagree with the log attached to the test. Keep the complete game log.
const logJuego = execFileSync('adb', ['shell', 'cat', "'" + run + "/logs/latest.log'"],
  { maxBuffer: 32 * 1024 * 1024, timeout: 30000 }).toString()
writeFileSync('evidence/juego-latest.log', logJuego + '\n')
const lc = logcat()
if (EXTRAS) {
  if (stagedEmotes) {
    const installed = emotesOnDisk()
    const same = installed.length === stagedEmotes.length && installed.every((row, i) => row === stagedEmotes[i])
    const ready = adb('run-as', pkg, 'ls', 'files').split(/\s+/).includes('sc-emotes-ready')
    comprueba(ready && same, 'Lite opt-in restores all emote hashes (' + installed.length + ' files)')
  }
  const loaded = logJuego
  for (const id of extraKeys) {
    const matches = loaded.match(new RegExp('^\\s*- ' + id + ' ', 'mg')) || []
    comprueba(matches.length === 1, `Fabric loaded exactly one ${id} on SuperLite`)
  }
  comprueba(/SC-controls.*Loaded 5 extra shortcuts/.test(lc), 'all five default layout shortcuts configured')
  const reload = /Reloading ResourceManager: [^\r\n]*file\/SC-Pack-Movil\.zip(?:,|\r?$)/m.test(loaded)
  const errors = loaded.match(/Caught error loading resourcepacks|OutOfMemoryError|SC-91: SC-Pack is not active/g)
  const done = /Minecraft resource reload: FINISHED/.test(loaded)
  comprueba(!caida && reload && done && !errors, 'SuperLite with extras loads its resource pack' +
    (caida || !reload || !done || errors ? ' ' + JSON.stringify({ caida, reload, done, errors }) : ''))
}
informe.push('INFO ' + `game heap: ${(lc.match(/-Xmx\d+[mMgG]/) || ['not found'])[0]}`)
// The heap is enough for our pack: Minecraft reached the reload with SC-Pack and did not drop it (OutOfMemoryError → SC-91)
if (COMPLETA) {
  const claves = logJuego
  const recarga = /Reloading ResourceManager: .*file\/SC-Pack/.test(claves)
  const perdido = claves.match(/Caught error loading resourcepacks|OutOfMemoryError|SC-91: SC-Pack is not active[^\n]*/g)
  comprueba(recarga && !perdido, `the server pack loads in game (no out-of-memory resource reload)${perdido ? ': ' + [...new Set(perdido)].join(' · ') : recarga ? '' : ': the reload with SC-Pack was not reached'}`)
}
writeFileSync('evidence/juego-ventana.txt', (lc.match(/.*(--width|--height|windowScale|Window size|setScaleFactor|\d{3,4}x\d{3,4}).*/g) || []).filter((l) => /tungsten|fcl|Bridge|JVM|width/i.test(l)).slice(0, 60).join('\n') + '\n')
comprueba(!/Failed to load view group|Failed to generate default controller/.test(lc), 'the touch layout with the server keys loads without errors')
informe.push('INFO ' + `game watched for ${Math.round((Date.now() - tJuego) / 60000)} min after it started (see juego-tiempos.txt)`)
// Coming back after Android killed the app in background (helper report 01-12: black screen, nothing works). HOME,
// SIGKILL the process as the low-memory killer does, open the app again: the task restores JVMActivity in a fresh
// process with no game, and it must hand over to the launcher (ScVuelta), not stay black.
try {
  const sh = (...a) => execFileSync('adb', ['shell', ...a]).toString().trim()
  sh('input', 'keyevent', 'KEYCODE_HOME')
  await sleep(4000)
  comprueba(!scLog().includes('Game launcher page restored'), 'backgrounding the game does not rebuild the launcher')
  // the game renames its process (logcat shows «cobblemon.movil»), so pidof finds nothing: ask ActivityManager
  const pidDe = () => (sh('dumpsys', 'activity', 'processes', pkg).match(new RegExp('ProcessRecord\\{\\w+ (\\d+):' + pkg.replace(/\./g, '\\.') + '/')) || [])[1] || ''
  const pid = pidDe()
  if (!pid) throw new Error('no app process found after HOME')
  execFileSync('adb', ['logcat', '-c'])
  sh('run-as', pkg, 'kill', '-9', pid)
  await sleep(3000)
  const muerto = pidDe() !== pid
  sh('monkey', '-p', pkg, '-c', 'android.intent.category.LAUNCHER', '1')
  let delante = ''
  for (let s = 0; s < 30 && !/MainActivity/.test(delante); s += 2) {
    await sleep(2000)
    delante = sh('dumpsys', 'activity', 'activities').split('\n').filter((l) => /ResumedActivity/.test(l)).join(' ')
  }
  const lv = execFileSync('adb', ['logcat', '-d'], { maxBuffer: 64 * 1024 * 1024 }).toString()
  writeFileSync('evidence/vuelta-tras-matar.txt', `pid ${pid} killed: ${muerto}\nresumed: ${delante}\n\n` + lv.split('\n').filter((l) => /SC: JVMActivity|FATAL|AndroidRuntime|ResumedActivity/.test(l)).slice(0, 80).join('\n') + '\n')
  comprueba(muerto && /MainActivity/.test(delante) && /SC: JVMActivity recreated without a game/.test(lv) && !/FATAL EXCEPTION/.test(lv),
    `back from another app after Android killed the game: the launcher opens with the note, no black screen${muerto ? '' : ' (the process did not die)'}`)
} catch (e) {
  comprueba(false, 'back from another app after Android killed the game: ' + e.message.split('\n')[0])
}
const texto = informe.join('\n') + (errores.length ? '\n\n' + errores.join('\n') : '')
writeFileSync('evidence/ui-check.txt', texto + '\n')
console.log(texto)
ws.close()
