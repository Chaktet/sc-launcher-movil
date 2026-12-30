/* SC Launcher (Android) · UI logic. Java exposes window.SC (ScBridge.java); Java calls back window.scApp.*.
 * Opened outside the app (plain browser) it runs on sample data, so the layout can be checked side by side with
 * the approved mockups. Times shown to players are always relative («Empieza en 5 d 21 h»), never clock times. */
(function () {
  'use strict'
  const $ = (id) => document.getElementById(id)
  const enApp = typeof window.SC !== 'undefined'

  // ---- Bridge (sample data when outside the app) ----
  const muestra = {
    estado: { cuenta: { nombre: 'EntrenadorSC', tipo: 'offline', cabeza: '' }, versionApp: '0.1.0', perfilAuto: true, perfil: 'movil', ram: { auto: true, max: 3072, total: 6144 },
      renderers: [{ id: 'auto', nombre: 'Automático' }], renderer: 'auto', idioma: 12 },
    estadoJson: JSON.stringify({ regiones: [{ nombre: 'Kanto', online: true, jugadores: 24 }, { nombre: 'Kalos', online: true, jugadores: 28 }],
      eventos: [], fijos: [{ nombre: 'Community Day', region: 'Kanto y Kalos', inicio: Date.now() + 5 * 864e5 + 21 * 36e5 + 44 * 6e4, fin: Date.now() + 6 * 864e5 }] }),
    novedadesJson: JSON.stringify({ entradas: [{ fecha: '2026-10-26', titulo: 'Menús nuevos y el PokéNav', puntos: ['• Ejemplo de punto.'] }] })
  }
  const SC = enApp ? window.SC : {
    estado: () => JSON.stringify(muestra.estado),
    pedir: (id, url) => setTimeout(() => window.scApp.respuesta(id, true, /estado/.test(url) ? muestra.estadoJson : muestra.novedadesJson), 150),
    entrarNoPremium: (n) => { muestra.estado.cuenta = { nombre: n, tipo: 'offline' }; return '' },
    entrarMicrosoft: () => {}, cerrarSesion: () => { muestra.estado.cuenta = null },
    jugar: () => {}, reparar: () => {}, avanzado: () => {}, abrir: (u) => console.log('abrir', u),
    ajuste: (k, v) => {
      if (k === 'perfil') {
        muestra.estado.perfilAuto = v === 'auto'
        if (v !== 'auto') muestra.estado.perfil = v
      }
    }
  }
  const leerEstado = () => { try { return JSON.parse(SC.estado()) } catch (e) { return {} } }

  // Async GET through Java (only our own hosts are allowed there)
  const pendientes = new Map(); let sigId = 1
  function pedir(url) {
    return new Promise((ok, mal) => { const id = String(sigId++); pendientes.set(id, { ok, mal }); SC.pedir(id, url) })
  }

  // ---- Views ----
  function mostrar(vista) {
    for (const v of ['vCuenta', 'vNoPremium', 'vInicio']) $(v).hidden = v !== vista
    document.body.classList.toggle('home', vista === 'vInicio')
    window.dispatchEvent(new Event('sc-layout'))
  }
  function pestana(p) {
    document.querySelectorAll('.pestana').forEach((b) => {
      if (b.dataset.p === p) b.setAttribute('aria-current', 'page')
      else b.removeAttribute('aria-current')
    })
    for (const id of ['pJugar', 'pEventos', 'pNovedades', 'pAjustes', 'pGaleria', 'pAyuda']) {
      $(id).hidden = id.slice(1).toLowerCase() !== p
    }
    if (p === 'ajustes') { $('buscar').value = ''; filtrar() }
    if (p === 'novedades') { $('alertaNov').hidden = true; try { localStorage.setItem('scNovVista', ultimaNov) } catch (e) {} }
  }

  let estado = {}
  function pintarCuenta() {
    estado = leerEstado()
    const c = estado.cuenta
    if (!c) { mostrar('vCuenta'); $('btnCuentaVolver').hidden = true; return }
    $('cuentaNombre').textContent = c.nombre
    $('ajCuenta').textContent = c.nombre + (c.tipo === 'microsoft' ? ' · Premium' : ' · No Premium')
    // Same head service as the desktop launcher (minotar); offline names show the skin of that name, like in game
    $('avatarCabeza').onerror = () => { $('avatarCabeza').hidden = true }
    $('avatarCabeza').src = c.cabeza || ('https://minotar.net/helm/' + encodeURIComponent(c.uuid || c.nombre) + '/48')
    $('avatarCabeza').hidden = false
    $('verBadge').textContent = 'v' + (estado.versionApp || '')
    $('verApp').textContent = estado.versionApp || ''
    const instalado = estado.pack && estado.perfil === estado.perfilInstalado
    $('perfilDetalle').textContent = instalado
      ? 'Versión instalada · ' + estado.pack.split('-')[0]
      : 'Se aplica al pulsar JUGAR'
    pintarAjustes()
    mostrar('vInicio')
    syncHarbor()
  }

  // ---- Account ----
  $('btnMicrosoft').onclick = () => SC.entrarMicrosoft()
  $('btnNoPremium').onclick = () => { mostrar('vNoPremium'); $('npError').hidden = true; $('npNombre').value = ''; setTimeout(() => $('npNombre').focus(), 50) }
  $('npCancelar').onclick = () => { $('npNombre').blur(); estado.cuenta ? mostrar('vInicio') : mostrar('vCuenta') }
  function entrarNP() {
    const n = $('npNombre').value.trim()
    if (!/^[A-Za-z0-9_]{3,16}$/.test(n)) { $('npError').textContent = 'El nombre debe tener de 3 a 16 letras, números o guion bajo.'; $('npError').hidden = false; return }
    const err = SC.entrarNoPremium(n)
    if (err) { $('npError').textContent = err; $('npError').hidden = false; return }
    $('npNombre').blur(); pintarCuenta()
  }
  $('npNombre').oninput = () => {
    if (/^[A-Za-z0-9_]{3,16}$/.test($('npNombre').value.trim())) $('npError').hidden = true
  }
  $('npEntrar').onclick = entrarNP
  $('npNombre').addEventListener('keydown', (e) => { if (e.key === 'Enter') entrarNP() })
  $('cuentaFicha').onclick = () => { mostrar('vCuenta'); $('btnCuentaVolver').hidden = false }
  $('btnCuentaVolver').onclick = () => mostrar('vInicio')
  $('btnCerrarSesion').onclick = () => dialogo('Cerrar sesión', '¿Quieres cerrar la sesión de esta cuenta en el móvil?', 'Cancelar', 'Cerrar sesión',
    () => { SC.cerrarSesion(); pintarCuenta() })

  // ---- Tabs, links ----
  document.querySelectorAll('.pestana').forEach((b) => { b.onclick = () => pestana(b.dataset.p) })
  document.querySelectorAll('[data-url]').forEach((b) => { b.onclick = () => SC.abrir(b.dataset.url) })
  $('perfil').onclick = () => pestana('ajustes')
  $('tarjetaEvento').onclick = () => pestana('eventos')
  $('tarjetaNovedad').onclick = () => pestana('novedades')
  $('btnAvanzado').onclick = () => SC.avanzado()

  // ---- Play ----
  // Not enough memory for the chosen modpack: warned once per app start before playing (ScMemoria)
  let avisoMemoriaVisto = false
  const canLaunch = () => $('zonaProgreso').hidden && $('pCarga').hidden
  function acceptMemoryWarning() {
    if (!canLaunch()) return
    avisoMemoriaVisto = true
    launch()
  }
  function launch() {
    pendingLaunch = true
    syncHarbor()
    SC.jugar()
  }
  $('btnJugar').onclick = () => {
    if (!canLaunch()) return
    estado = leerEstado()
    const aviso = ((estado.ram || {}).pack || {}).aviso
    if (!aviso || avisoMemoriaVisto) return launch()
    dialogo('Poca memoria', aviso, 'Abrir Ajustes', 'Jugar igual', acceptMemoryWarning, () => pestana('ajustes'))
  }
  function repair() {
    if (canLaunch()) SC.reparar()
  }
  $('btnReparar').onclick = () => dialogo('Reparar archivos', 'Se comprobarán todos los archivos del juego y se volverán a descargar los que estén mal. Tus ajustes y controles no se tocan.',
    'Cancelar', 'Reparar', repair)
  $('btnReintentar').onclick = () => {
    if (!canLaunch()) return
    $('avisoError').hidden = true
    launch()
  }
  // Support zip (Felix 28-10): logs, crash reports and phone data in one file the player sends us through the
  // share menu (Discord ticket, WhatsApp); the app removes tokens before zipping (ScSoporte)
  function informeSoporte() {
    dialogo('Informe para soporte', 'Crearemos un archivo .zip con los registros del juego, los errores y los datos del móvil ' +
      '(modelo, memoria, versión). No incluye tu contraseña ni tu sesión.\nDespués elige dónde enviarlo: abre un ticket en Discord y adjúntalo.',
      'Cancelar', 'Crear informe', () => { if (SC.informeSoporte) SC.informeSoporte() })
  }
  $('btnSoporte').onclick = informeSoporte
  $('btnAyudaInforme').onclick = informeSoporte
  $('btnErrSoporte').onclick = informeSoporte
  $('btnCierreSoporte').onclick = informeSoporte
  $('btnAcerca').onclick = () => dialogo('Acerca de', $('ajAcerca').textContent.split(' · ').join('\n'), '', 'Entendido', null)

  // ---- Settings ----
  const normaliza = (s) => s.toLowerCase().normalize('NFD').replace(/[\u0300-\u036f]/g, '')
  const extraSearch = [
    ['minimapa', 'Minimapa'], ['mapas mundo', 'Mapa'], ['microfono voz chat', 'Voz'],
    ['emotes', 'Emotes'], ['botones controles', 'Botones'], ['idiomas', 'Idiomas']
  ]
  function filtrar() {
    const keys = normaliza($('buscar').value.trim()).split(/\s+/)
    const result = extraSearch.find(([tags]) => keys.some(key => key.length >= 3 && tags.split(' ').some(tag => tag.startsWith(key))))
    $('btnExtras').textContent = result ? result[1] + ' en Extras' : 'Extras'
    $('perfilAuto').closest('label').hidden = !!result
    $('ajustesRejilla').scrollTop = 0
    let count = 0
    document.querySelectorAll('#ajustesRejilla .ajCol').forEach((column) => {
      let visible = false
      column.querySelectorAll('[data-tags]').forEach((group) => {
        const tags = normaliza(group.dataset.tags + ' ' + group.textContent).replace(/\s+/g, ' ')
        group.hidden = !keys.every((key) => tags.includes(key))
        if (!group.hidden) visible = true
      })
      column.hidden = !visible
      column.scrollTop = 0
      if (visible) count++
    })
    $('sinAjustes').hidden = count > 0
    $('ajustesRejilla').hidden = !count
  }
  $('buscar').oninput = filtrar
  $('buscar').onkeydown = (event) => { if (event.key === 'Enter') $('buscar').blur() }
  function motionSetting() {
    const input = $('chkMovimiento')
    try {
      const value = localStorage.getItem('scMotion')
      input.checked = (value === null ? localStorage.getItem('winterMotion') : value) !== 'off'
      input.onchange = () => {
        try { localStorage.setItem('scMotion', input.checked ? 'on' : 'off') }
        catch (_) { input.checked = !input.checked; input.disabled = true }
        syncHarbor()
      }
    } catch (_) { input.disabled = true }
  }
  motionSetting()

  // The native host confirms visibility after page load, on resume and on power changes.
  // Watch only screen boundaries, never the progress text or the animation itself.
  const scene = document.querySelector('#vInicio .sc-world')
  let setHarbor
  try {
    if (scene && typeof window.scHarborMotion === 'function') setHarbor = window.scHarborMotion(scene)
  } catch (_) { /* The controls are independent of the decorative layer. */ }
  const reduced = window.matchMedia('(prefers-reduced-motion: reduce)')
  let foreground = !enApp, powerSaver = false, pendingLaunch = false
  function syncHarbor() {
    if (!setHarbor) return
    const enabled = foreground && !document.hidden && !pendingLaunch && !powerSaver &&
      !estado.graficaSoftware && estado.gpuDetectada !== false &&
      !reduced.matches && $('chkMovimiento').checked && !$('chkBateria').checked &&
      !$('vInicio').hidden && !$('pJugar').hidden && $('pCierre').hidden &&
      $('velo').hidden && $('avisoError').hidden && canLaunch() && !document.querySelector('.sc-opening')
    const full = estado.perfil === 'pro' && Number((estado.ram || {}).total) >= 7168 &&
      navigator.hardwareConcurrency >= 6
    try {
      setHarbor(enabled, !full)
    } catch (_) {
      setHarbor = null
      const layer = scene.querySelector('.scBreeze')
      if (layer) layer.remove()
    }
  }
  const screens = new MutationObserver(syncHarbor)
  for (const id of ['vInicio', 'pJugar', 'pCierre', 'velo', 'avisoError', 'pCarga', 'zonaProgreso']) {
    screens.observe($(id), { attributeFilter: ['hidden'] })
  }
  if (document.querySelector('.sc-opening')) screens.observe(document.body, { childList: true })
  reduced.addListener(syncHarbor)
  document.addEventListener('visibilitychange', syncHarbor)
  window.addEventListener('storage', (event) => {
    if (!event.key || event.key === 'scMotion' || event.key === 'winterMotion') {
      motionSetting()
      syncHarbor()
    }
  })

  function pintarAjustes() {
    const r = estado.ram || {}
    const s = $('ramSlider')
    s.max = String(Math.max(1024, Math.floor((r.total || 4096) * 0.75 / 256) * 256))
    s.value = String(r.max || 2048)
    $('ramAuto').checked = !!r.auto
    s.disabled = !!r.auto
    const pack = r.pack || {}
    const mem = Number(r.auto ? pack.usada : r.max)
    const mode = estado.perfilAuto ? 'Automático' : 'Manual'
    const gb = Number((mem / 1024).toFixed(2)).toLocaleString('es-ES')
    $('perfilModo').textContent = mode + (mem > 0 ? ' · ' + gb + ' GB de RAM' : '')
    $('ramValor').textContent = r.auto ? 'Automática' + (pack.usada ? ' (' + pack.usada + ' MB)' : '') : (s.value + ' MB')
    $('ramAviso').textContent = pack.aviso || ''; $('ramAviso').hidden = !pack.aviso
    const sel = $('selRender'); sel.innerHTML = ''
    for (const x of estado.renderers || []) { const o = document.createElement('option'); o.value = x.id; o.textContent = x.nombre; sel.appendChild(o) }
    sel.value = estado.renderer || ''
    $('selIdioma').value = String(estado.idioma || 12)
    $('perfilAuto').checked = !!estado.perfilAuto
    $('prioridad').hidden = !!estado.perfilAuto
    $('selPerfil').value = estado.perfil
    $('efecto').textContent = efectos[estado.perfil] || ''
    $('chkAvisos').checked = estado.avisos !== false
    $('chkBateria').checked = !!estado.bateria
    $('chkEventos').checked = estado.eventos !== false
  }
  $('ramSlider').oninput = () => { $('ramValor').textContent = $('ramSlider').value + ' MB' }
  $('ramSlider').onchange = () => { SC.ajuste('ram', $('ramSlider').value); estado = leerEstado(); pintarAjustes() }
  $('ramAuto').onchange = () => { SC.ajuste('ramAuto', $('ramAuto').checked ? '1' : '0'); estado = leerEstado(); pintarAjustes() }
  $('selRender').onchange = () => SC.ajuste('renderer', $('selRender').value)
  $('selIdioma').onchange = () => SC.ajuste('idioma', $('selIdioma').value)
  $('chkAvisos').onchange = () => SC.ajuste('avisos', $('chkAvisos').checked ? '1' : '0')
  $('chkBateria').onchange = () => {
    SC.ajuste('bateria', $('chkBateria').checked ? '1' : '0')
    $('chkBateria').checked = !!leerEstado().bateria
    syncHarbor()
  }
  $('chkEventos').onchange = () => SC.ajuste('eventos', $('chkEventos').checked ? '1' : '0')
  const efectos = {
    lite: 'Los Pokémon con aspectos especiales se muestran con su aspecto normal. Conservas los objetos y menús.',
    movil: 'Mantiene los aspectos especiales con texturas más ligeras.',
    pro: 'Incluye más mods y animaciones. Usa más memoria y puede tardar más en cargar.'
  }
  $('perfilAuto').onchange = () => {
    const auto = $('perfilAuto').checked
    // Lock the current effective choice, including any automatic fallback.
    SC.ajuste('perfil', auto ? 'auto' : leerEstado().perfil)
    pintarCuenta()
    if (!auto && !estado.perfilAuto) $('prioridad').scrollIntoView({ block: 'nearest' })
    if (auto && estado.perfilAuto) {
      dialogo('Ajuste automático', 'El juego se adapta a tu móvil. Si ya está instalado, se conservan sus funciones. Los cambios se aplican al pulsar JUGAR.', '', 'Entendido', null)
    }
  }
  $('selPerfil').onchange = () => {
    const v = $('selPerfil').value
    if (estado.perfilAuto || !efectos[v]) return
    SC.ajuste('perfil', v)
    pintarCuenta()
    if (estado.perfilAuto || v !== estado.perfil) return
    dialogo($('selPerfil').selectedOptions[0].textContent, efectos[v] +
      ' Conservas tus ajustes y controles. Es posible que se descarguen archivos al pulsar JUGAR. Te recomendamos usar wifi.', '', 'Entendido', null)
  }

  let perfilExtras = ''
  function pintarExtras() {
    const actual = leerEstado()
    if (actual.perfil !== perfilExtras || !actual.extras) {
      $('velo').hidden = true
      pintarCuenta()
      return
    }
    const extras = actual.extras
    for (const input of $('extras').querySelectorAll('input')) {
      const v = extras[input.dataset.extra]
      input.checked = v === true || v === 'base' || v === 'on'
      input.disabled = v === 'base'
      if (input.nextElementSibling) input.nextElementSibling.textContent = input.disabled ? 'Incluido' : ''
    }
    $('btnMicro').hidden = extras.mic || extras.voicechat === 'off'
    $('dialogo').classList.toggle('needsMic', !$('btnMicro').hidden)
    $('btnMicro').textContent = extras.micSettings ? 'Activar el micrófono en Ajustes de Android' : 'Permitir el uso del micrófono'
  }
  $('btnExtras').onclick = () => {
    perfilExtras = leerEstado().perfil
    dialogo('Extras', 'Al jugar se descargan los extras que marques. Ya se incluyen el español, el inglés y los idiomas de tu móvil.', '', 'Listo', null)
    $('dialogo').classList.add('conExtras')
    $('extras').hidden = false
    pintarExtras()
  }
  $('extras').onchange = (event) => {
    const input = event.target
    if (!input.dataset.extra || input.disabled) return
    SC.ajuste('extras', perfilExtras + '/' + input.dataset.extra + '/' + (input.checked ? '1' : '0'))
    pintarExtras()
  }
  $('btnMicro').onclick = () => SC.ajuste('extras', perfilExtras + '/mic/1')
  window.addEventListener('focus', () => { if (!$('velo').hidden && !$('extras').hidden) pintarExtras() })

  // ---- Dialog ----
  let confirmingGameAction = false
  let pendingUpdate = null
  function showPendingUpdate() {
    if (!pendingUpdate || !$('velo').hidden || !$('pCarga').hidden) return
    const prompt = pendingUpdate
    pendingUpdate = null
    dialogo(...prompt)
  }
  function dialogo(titulo, texto, no, si, alSi, alNo) {
    confirmingGameAction = alSi === repair || alSi === acceptMemoryWarning || alNo === acceptMemoryWarning
    $('dialogo').classList.remove('conExtras', 'needsMic')
    $('dialogo').scrollTop = 0
    $('extras').hidden = true
    $('dlgTitulo').textContent = titulo; $('dlgTexto').textContent = texto
    $('dlgNo').textContent = no; $('dlgSi').textContent = si
    $('dlgNo').hidden = !no
    $('velo').hidden = false
    $('dlgNo').onclick = () => { $('velo').hidden = true; if (alNo) alNo(); showPendingUpdate() }
    $('dlgSi').onclick = () => { $('velo').hidden = true; if (alSi) alSi(); showPendingUpdate() }
  }

  // ---- Server data (same files the desktop launcher reads) ----
  const HOST = 'https://descargas.servidorcobblemon.es/launcher/'
  function restante(ms) {
    if (ms <= 0) return 'Ya ha empezado'
    const d = Math.floor(ms / 864e5), h = Math.floor(ms % 864e5 / 36e5), m = Math.floor(ms % 36e5 / 6e4)
    return 'Empieza en ' + (d ? d + ' d ' : '') + (d || h ? h + ' h ' : '') + m + ' min'
  }
  let eventos = []
  function pintarEvento() {
    const ahora = Date.now()
    const prox = eventos.filter((e) => (e.fin || e.inicio) > ahora).sort((a, b) => a.inicio - b.inicio)[0]
    $('tarjetaNovedad').hidden = !!prox
    if (!prox) { $('tarjetaEvento').hidden = true; return }
    $('tarjetaEvento').hidden = false
    const enCurso = prox.inicio <= ahora
    $('evKicker').textContent = enCurso ? 'Evento en curso' : 'Próximo evento'
    $('evTitulo').textContent = prox.nombre || ''
    $('evCuenta').textContent = [prox.region, enCurso ? '' : restante(prox.inicio - ahora)].filter(Boolean).join(' · ')
  }
  async function cargarEstado() {
    try {
      const j = JSON.parse(await pedir(HOST + 'estado.json?t=' + Date.now()))
      const caja = $('listaRegiones'); caja.innerHTML = ''
      for (const r of j.regiones || []) {
        const fila = document.createElement('div'); fila.className = 'region' + (r.online ? '' : ' off')
        const n = document.createElement('b'); n.textContent = r.nombre
        const v = document.createElement('span')
        if (r.online) {
          v.textContent = String(r.jugadores)
          v.title = r.jugadores + ' jugadores'
        } else v.textContent = 'Reinicio'
        fila.append(n, v); caja.appendChild(fila)
      }
      if (!caja.children.length) caja.textContent = 'Sin datos de regiones'
      else if (j.regiones.every((r) => r.online)) {
        const status = document.createElement('small')
        status.textContent = 'en línea'
        caja.appendChild(status)
      }
      eventos = [...(j.eventos || []), ...(j.fijos || [])].filter((e) => e && e.inicio)
      // phone reminders 15 min before each event, and «open again» after a restart (ScRecordatorios)
      if (SC.programarEventos) SC.programarEventos(JSON.stringify(eventos.map((e) => ({ nombre: e.nombre, inicio: e.inicio, region: e.region || '' }))))
      const cerradas = (j.regiones || []).filter((r) => !r.online).map((r) => r.nombre)
      if (cerradas.length && SC.vigilarReinicio) SC.vigilarReinicio(cerradas.join(','))
      pintarEvento()
      const lista = $('listaEventos'); lista.innerHTML = ''
      const ahora = Date.now()
      for (const e of eventos.filter((x) => (x.fin || x.inicio) > ahora).sort((a, b) => a.inicio - b.inicio).slice(0, 20)) {
        const it = document.createElement('div'); it.className = 'item'
        const b = document.createElement('b'); b.textContent = e.nombre || ''
        const s = document.createElement('span'); s.textContent = (e.region ? e.region + ' · ' : '') + (e.inicio <= ahora ? 'En curso' : restante(e.inicio - ahora))
        const d = document.createElement('span'); d.textContent = e.descripcion || ''
        it.append(b, s, d); lista.appendChild(it)
      }
      if (!lista.children.length) lista.innerHTML = '<div class="item"><span>No hay eventos anunciados ahora mismo.</span></div>'
    } catch (e) {
      $('listaRegiones').textContent = 'Sin conexión'
      if (!$('listaEventos').children.length) $('listaEventos').textContent = 'No se han podido cargar los eventos.'
    }
  }
  let ultimaNov = ''
  async function cargarNovedades() {
    try {
      const j = JSON.parse(await pedir(HOST + 'novedades-menu.json?t=' + Date.now()))
      const ent = (j.entradas || []).slice(0, 30)
      if (ent[0]) { $('novTitulo').textContent = ent[0].titulo; ultimaNov = ent[0].fecha + ent[0].titulo }
      let vista = ''; try { vista = localStorage.getItem('scNovVista') || '' } catch (e) {}
      $('alertaNov').hidden = !ultimaNov || vista === ultimaNov
      const lista = $('listaNovedades'); lista.innerHTML = ''
      for (const n of ent) {
        const it = document.createElement('div'); it.className = 'item'
        const b = document.createElement('b'); b.textContent = n.titulo
        const ul = document.createElement('ul')
        for (const p of n.puntos || []) { if (!p) continue; const li = document.createElement('li'); li.textContent = p; ul.appendChild(li) }
        it.append(b, ul); lista.appendChild(it)
      }
      if (!ent.length) lista.textContent = 'No hay novedades por ahora.'
    } catch (e) {
      if (!$('listaNovedades').children.length) $('listaNovedades').textContent = 'No se han podido cargar las novedades.'
    }
  }

  // ---- Preparing the game (Codex design 27-10): our screen for the modpack and FCL's launch steps ----
  const PASOS_FCL = { 'launch.state.version': 1, 'launch.state.mods': 1, 'launch.state.java': 2, 'launch.state.dependencies': 3, 'launch.state.logging_in': 4, 'launch.state.waiting_launching': 5 }
  const carga = { paso: -1, desde: 0, pctDesde: 0, cuenta: '', cambio: 0, reintentar: false }
  // Retain the full native messages in the expanded view.
  function summaryText(id, full, short) {
    const el = $(id)
    el.dataset.full = full
    el.dataset.short = short
    el.textContent = $('pCarga').classList.contains('compact') ? short : full
  }
  function detalles(open) {
    $('pCarga').classList.toggle('compact', !open)
    for (const id of ['cargaTitulo', 'cargaCuenta', 'cargaVel']) {
      const el = $(id)
      el.textContent = (open ? el.dataset.full : el.dataset.short) || ''
    }
    $('btnDetalles').textContent = open ? 'Volver' : 'Ver detalles'
    $('btnDetalles').setAttribute('aria-expanded', String(open))
    document.body.classList.toggle('details', open)
    window.dispatchEvent(new Event('sc-layout'))
  }
  $('btnDetalles').onclick = () => detalles($('pCarga').classList.contains('compact'))
  function lockNavigation() {
    const busy = !canLaunch()
    if (busy && confirmingGameAction) $('velo').hidden = true
    $('zonaJugar').hidden = busy
    $('btnCierreJugar').querySelector('span').textContent = $('zonaProgreso').hidden ? 'Volver a jugar' : 'Actualizando…'
    document.querySelectorAll('#pestanas button, .top button, .note, #btnReparar, #btnJugar, #btnReintentar, #btnCierreJugar, #btnCierreSeguro')
      .forEach((b) => { b.disabled = busy })
  }
  function modoCarga(on) {
    document.body.classList.toggle('cargando', on)
    $('pCarga').hidden = !on
    lockNavigation()
    $('avisoError').hidden = true
    detalles(false)
    pestana('jugar')
    if (!on) carga.paso = -1
  }
  const tiempo = (s) => s >= 90 ? 'quedan unos ' + Math.round(s / 60) + ' min' : 'quedan unos ' + Math.max(5, Math.round(s / 5) * 5) + ' s'
  // o: { paso 0-5, titulo, etapa, pct (null = no reliable number), cuenta, bps, restante (s), descarga, cancelable }
  function pintaCarga(o) {
    if ($('pCarga').hidden) modoCarga(true)
    const ahora = Date.now()
    // a new stage or a new title inside it (pack steps → unpacking) starts the time estimate again
    if (o.paso !== carga.paso || o.titulo !== carga.titulo) { carga.paso = o.paso; carga.titulo = o.titulo; carga.desde = ahora; carga.pctDesde = o.pct || 0; carga.cambio = ahora }
    document.querySelectorAll('#listaPasos li').forEach((li, i) => { li.className = i < o.paso ? 'hecho' : (i === o.paso ? 'ahora' : '') })
    // stuck: nothing moved for a minute in a download step
    if (o.cuenta !== carga.cuenta || o.bps > 0) { carga.cuenta = o.cuenta; carga.cambio = ahora }
    const parada = !!o.descarga && ahora - carga.cambio > 60000
    const title = parada ? 'La descarga no avanza' : o.titulo || 'Preparando…'
    const short = title.replace(/^Descomprimiendo el modpack.*/, 'Descomprimiendo')
      .replace(/^(Comprobando|Descargando) archivos$/, '$1')
      .replace(/^Terminando la descarga .*/, 'Terminando la descarga')
      .replace(/^Se cortó la conexión · reintentando en (\d+ s).*/, 'Reintentando en $1')
      .replace(/^La conexión se cortó.*/, 'Reconectando…')
      .replace(/^Revisando los archivos .*/, 'Revisando archivos')
      .replace(/^Reinstalando el modpack.*/, 'Reinstalando el modpack')
    summaryText('cargaTitulo', title, short)
    $('cargaEtapa').textContent = o.etapa || ''
    const sinDato = !Number.isFinite(o.pct) || o.pct < 0
    const pct = sinDato ? null : Math.min(100, Math.round(o.pct))
    if (sinDato) $('cargaPista').removeAttribute('aria-valuenow')
    else $('cargaPista').setAttribute('aria-valuenow', String(pct))
    $('cargaPista').classList.toggle('sinDato', sinDato)
    $('cargaRelleno').style.width = sinDato ? '' : pct + '%'
    $('cargaPct').textContent = sinDato ? '' : pct + ' %'
    summaryText('cargaCuenta', o.cuenta || '', (o.cuenta || '').split(' · ')[0])
    // time left: given by Java (pace of this stage on this phone) or measured here from the percentage
    let restante = o.restante
    // (not from a count of steps: they take from milliseconds to minutes, «quedan unos 10 s» stuck for minutes, 27-10)
    if (restante == null && !sinDato && !o.sinRitmo && o.pct > carga.pctDesde + 2 && ahora - carga.desde > 8000) {
      restante = (100 - o.pct) * (ahora - carga.desde) / (o.pct - carga.pctDesde) / 1000
    }
    const mb = o.bps > 0 ? (o.bps / 1048576).toFixed(1).replace('.', ',') + ' MB/s' : ''
    const speed = parada ? '0 MB/s · sin estimación por ahora'
      : [mb, restante > 0 ? tiempo(restante) : ''].filter(Boolean).join(' · ') || (sinDato ? 'Un momento…' : o.sinRitmo ? '' : 'Calculando el tiempo restante')
    const eta = restante > 0 ? tiempo(restante).replace('quedan unos ', '≈ ') : ''
    summaryText('cargaVel', speed, [mb, eta].filter(Boolean).join(' · ') || (o.cuenta ? '' : speed))
    if (parada && $('cargaParada').hidden) detalles(true)
    $('btnDetalles').hidden = parada
    $('cargaParada').hidden = !parada
    $('cargaPaso').textContent = 'Paso ' + (o.paso + 1) + ' de 6'
    $('cargaRellenoTotal').style.width = Math.round(o.paso * 100 / 6) + '%'
    $('btnCargaCancelar').hidden = !o.cancelable
    $('btnCargaReintentar').hidden = !(o.cancelable && parada)
  }
  $('btnCargaCancelar').onclick = () => { $('btnCargaCancelar').textContent = 'Cancelando…'; $('btnCargaCancelar').disabled = true; SC.cancelarCarga && SC.cancelarCarga() }
  $('btnCargaReintentar').onclick = () => { carga.reintentar = true; SC.cancelarCarga && SC.cancelarCarga() }

  // ---- The game closed with an error (ScCierre): our screen instead of FCL's crash activity ----
  let cierre = null
  function muestraCierre(j) {
    cierre = j
    document.body.classList.add('cerrado')
    modoCarga(false)
    $('pJugar').hidden = true
    $('pCierre').hidden = false
    $('cierreTexto').textContent = j.texto || ''
    $('cierreDetalles').textContent = (j.detalles || '') + (j.codigo != null ? '\nCódigo de salida: ' + j.codigo : '')
    $('cierreDetalles').hidden = true
    $('btnCierreInforme').disabled = !!j.enviado; $('btnCierreInforme').textContent = j.enviado ? 'Informe enviado ✓' : 'Enviar informe'
    $('cierreInformeNota').textContent = j.enviado ? 'Nos ha llegado el aviso de forma anónima.' : 'El informe se envía de forma anónima.'
    // two closes in a row: offer the safe mode (basic graphics, minimum view distance)
    $('btnCierreSeguro').hidden = !(j.seguidos >= 2)
  }
  function cierraCierre() { document.body.classList.remove('cerrado'); $('pCierre').hidden = true; pestana('jugar'); window.dispatchEvent(new Event('sc-layout')) }
  function replay(safe) {
    if (!canLaunch() || $('pCierre').hidden) return
    if (safe && SC.modoSeguro) SC.modoSeguro()
    cierraCierre()
    $('btnJugar').click()
  }
  $('btnCierreJugar').onclick = () => replay(false)
  $('btnCierreInforme').onclick = () => {
    if (cierre && SC.enviarInformeCierre) SC.enviarInformeCierre(cierre.causa || 'otro', String(cierre.codigo))
    $('btnCierreInforme').disabled = true; $('btnCierreInforme').textContent = 'Informe enviado'
  }
  $('btnCierreDetalles').onclick = () => { $('cierreDetalles').hidden = !$('cierreDetalles').hidden }
  $('btnCierreSeguro').onclick = () => replay(true)

  // ---- Called from Java ----
  window.scApp = {
    respuesta(id, ok, texto) { const p = pendientes.get(String(id)); if (!p) return; pendientes.delete(String(id)); ok ? p.ok(texto) : p.mal(new Error(texto)) },
    refrescar() { pintarCuenta() },
    motionWindow(active, saving) {
      if (!active) pendingLaunch = false
      foreground = active
      powerSaver = saving
      syncHarbor()
    },
    // Progress of the modpack / game preparation (phase 3). pct < 0 = indeterminate.
    progreso(texto, pct, detalle, source) {
      // the app's own update keeps the small card; the modpack steps of JUGAR and «Reparar» use the loading screen
      if (source === 'apk') {
        if (!$('pCarga').hidden) return
        if ($('zonaProgreso').hidden) {
          $('zonaProgreso').hidden = false
          $('avisoError').hidden = true
          lockNavigation()
          if ($('pCierre').hidden) pestana('jugar')
        }
        $('progTexto').textContent = texto || ''
        $('progDetalle').textContent = detalle || ''
        const known = Number.isFinite(pct) && pct >= 0
        const value = known ? Math.min(100, Math.round(pct)) + '%' : ''
        $('progPista').classList.toggle('sinDato', !known)
        $('progRelleno').style.width = value
        $('progPct').textContent = value
        return
      }
      if (!$('zonaProgreso').hidden) return
      const t = (texto || '').replace(/…$/, '')
      const comprobando = /^Comprobando el modpack/.test(t)
      // unpacking runs on the phone itself: no download to stall, and its file count is what moves
      const local = /^(Descomprimiendo|Comprobando archivos)/.test(t)
      pintaCarga({ paso: comprobando ? 0 : 1, titulo: t, etapa: comprobando ? 'Modpack del servidor' : local ? 'Archivos del juego' : 'Mods y paquete de recursos',
        pct: pct < 0 ? null : pct, cuenta: detalle || '', bps: 0, descarga: !comprobando && !local, cancelable: !comprobando,
        sinRitmo: /pasos|últimos archivos/.test(detalle || '') })
    },
    listo(source) {
      pendingLaunch = false
      if (source === 'apk') {
        if ($('zonaProgreso').hidden) return
        $('zonaProgreso').hidden = true
        lockNavigation()
      } else {
        if ($('pCarga').hidden && !$('zonaProgreso').hidden) return
        modoCarga(false)
        pintarCuenta()
        // The pack may enqueue a repair result right after completion.
        if (pendingUpdate) requestAnimationFrame(showPendingUpdate)
      }
    },
    // FCL's launch steps (ScCarga): real stage, counts, speed and time left measured on this phone
    carga(j) {
      const paso = PASOS_FCL[j.etapa] != null ? PASOS_FCL[j.etapa] : 1
      const descarga = j.etapa === 'launch.state.dependencies'
      pintaCarga({ paso, titulo: j.titulo, etapa: descarga ? 'Recursos de Minecraft' : j.titulo,
        pct: j.total > 0 ? Math.min(100, j.hechos * 100 / j.total) : null,
        cuenta: j.total > 0 ? j.hechos.toLocaleString('es-ES') + ' de ' + j.total.toLocaleString('es-ES') + ' archivos' : '',
        bps: j.bps || 0, restante: j.restante, descarga, cancelable: true })
    },
    cierre(j) { pendingLaunch = false; muestraCierre(j) },
    // Cancelar / Reintentar of the pack steps: back to the home screen, or straight into a new try
    cancelado() { this.cargaFin(false) },
    cargaFin(ok) {
      $('btnCargaCancelar').textContent = 'Cancelar'; $('btnCargaCancelar').disabled = false
      const otraVez = carga.reintentar; carga.reintentar = false
      this.listo()
      pendingLaunch = (ok && foreground && !document.hidden) || otraVez
      syncHarbor()
      if (otraVez) setTimeout(() => $('btnJugar').click(), 300)
    },
    error(titulo, texto, source) {
      if (source === 'apk' ? !$('pCarga').hidden : !$('zonaProgreso').hidden) return
      this.listo(source)
      $('errTitulo').textContent = titulo
      $('errTexto').textContent = texto || ''
      $('avisoError').hidden = false
    },
    dialogo(titulo, texto, no, si, accion) {
      pendingLaunch = false
      const prompt = [titulo, texto, no, si, accion ? () => SC.accion(accion) : null]
      if (accion === 'actualizarApp' && !$('pCarga').hidden) pendingUpdate = prompt
      else dialogo(...prompt)
    },
    atras() { // Android back button: close dialog / go back inside our screens; returns true if handled
      if (!$('velo').hidden) { $('velo').hidden = true; showPendingUpdate(); return true }
      if (!$('vNoPremium').hidden) { $('npCancelar').click(); return true }
      if (!$('vCuenta').hidden && estado.cuenta) { mostrar('vInicio'); return true }
      if (!$('pCarga').hidden) {
        if (!$('btnDetalles').hidden) detalles(false)
        return true
      }
      if (!$('pCierre').hidden) { cierraCierre(); return true }
      if (!$('vInicio').hidden && $('pJugar').hidden) { pestana('jugar'); return true }
      return false
    }
  }

  pintarCuenta()
  cargarEstado(); cargarNovedades()
  // the game closed with an error last time: show what happened (once)
  let cierreAlEntrar = ''
  try { cierreAlEntrar = SC.cierrePendiente ? SC.cierrePendiente() : ''; if (cierreAlEntrar) muestraCierre(JSON.parse(cierreAlEntrar)) } catch (e) {}
  // the last game ran out of memory and Minecraft dropped our pack: say so (once per game; a crash screen already says it)
  try { const m = SC.packFallido ? SC.packFallido() : ''; if (m) pintarCuenta(); if (m && !cierreAlEntrar) dialogo('Texturas sin cargar', JSON.parse(m).texto, '', 'Entendido', null) } catch (e) {}
  // what the app corrected by itself since the last game (automatic repair, renderer, view distance, safe mode)
  function notaAuto() { try { const n = SC.notaAuto ? SC.notaAuto() : ''; if (n) { const i = n.indexOf('|'); dialogo(i > 0 ? n.slice(0, i) : 'Lo hemos arreglado solo', i > 0 ? n.slice(i + 1) : n, '', 'Entendido', null) } } catch (e) {} }
  notaAuto(); document.addEventListener('visibilitychange', () => { if (document.visibilityState === 'visible') notaAuto() })
  // a newer app on our website: checked at start, when coming back to the app and every 30 min (Wi-Fi: installs by itself)
  if (SC.buscarActualizacion) {
    let prefetchTimer
    const fondo = () => {
      SC.buscarActualizacion()
      clearTimeout(prefetchTimer)
      if (SC.prepararEnFondo) prefetchTimer = setTimeout(() => {
        if (document.visibilityState === 'visible' && $('pCarga').hidden) SC.prepararEnFondo()
      }, 20000)
    }
    fondo()
    document.addEventListener('visibilitychange', () => { if (document.visibilityState === 'visible') fondo() })
    setInterval(() => { if (document.visibilityState === 'visible') fondo() }, 30 * 60 * 1000)
  }
  setInterval(pintarEvento, 30000)
  setInterval(cargarEstado, 120000)
})()
