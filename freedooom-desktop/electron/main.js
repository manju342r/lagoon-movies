'use strict'
// Freedooom desktop shell. The v9 library page runs in the main window, the v9 engine (Java) does all resolving,
// ranking, sniffing and range fetching, and mpv plays. This file only routes events between the three.
const { app, BrowserWindow, Menu, ipcMain, nativeTheme, protocol, screen, shell, dialog } = require('electron')
const fs = require('fs')
const path = require('path')
const { Engine } = require('./engine')
const { Player } = require('./player')
const { Web } = require('./web')
const { Updater } = require('./updater')

const isWin = process.platform === 'win32'
const isMac = process.platform === 'darwin'
const devRoot = path.join(__dirname, '..')
const packaged = app.isPackaged
const resources = packaged ? process.resourcesPath : null
const uiDir = packaged ? path.join(resources, 'ui') : path.join(devRoot, 'ui')
const mpvDir = packaged ? path.join(resources, 'mpv') : path.join(devRoot, 'mpv')
const iconPath = packaged ? path.join(resources, 'icon.png') : path.join(devRoot, 'build-res', 'icon.png')

app.setName('Lagoon Movies')
if (isWin) app.setAppUserModelId('app.lagoon.desktop')
if (!app.requestSingleInstanceLock()) {
  app.quit()
  process.exit(0)
}

protocol.registerSchemesAsPrivileged([
  { scheme: 'fdapp', privileges: { standard: true, secure: true, supportFetchAPI: true, corsEnabled: true, stream: true } }
])
app.commandLine.appendSwitch('autoplay-policy', 'no-user-gesture-required')
const disabledFeatures = ['HardwareMediaKeyHandling', 'MediaSessionService']
if (process.platform === 'linux' && process.env.WAYLAND_DISPLAY) disabledFeatures.push('Vulkan')
app.commandLine.appendSwitch('disable-features', disabledFeatures.join(','))

// ------------------------------------------------------------------------------------------- logs and prefs

const userData = app.getPath('userData')
const logDir = path.join(userData, 'logs')
fs.mkdirSync(logDir, { recursive: true })
const logFile = path.join(logDir, 'lagoon.log')
try { if (fs.statSync(logFile).size > 4 * 1024 * 1024) fs.renameSync(logFile, logFile + '.1') } catch {}
const logStream = fs.createWriteStream(logFile, { flags: 'a' })
function log(line) {
  const text = `${new Date().toISOString()} ${line}`
  logStream.write(text + '\n')
  if (!packaged || process.env.FREEDOOOM_DEBUG) console.log(text)
}

const prefsFile = path.join(userData, 'desktop.json')
let prefsData = {}
try { prefsData = JSON.parse(fs.readFileSync(prefsFile, 'utf8')) } catch {}
let prefsTimer = null
let prefsWriting = false
let prefsDirty = false
const prefs = {
  get(key, fallback) { return key in prefsData ? prefsData[key] : fallback },
  set(key, value) {
    const prev = prefsData[key]
    if (prev === value) return
    if (prev && value && typeof prev === 'object' && typeof value === 'object' && JSON.stringify(prev) === JSON.stringify(value)) return
    prefsData[key] = value
    clearTimeout(prefsTimer)
    prefsTimer = setTimeout(flushPrefs, 400)
  }
}
async function flushPrefs() {
  if (prefsWriting) { prefsDirty = true; return }
  prefsWriting = true
  try {
    do {
      prefsDirty = false
      const payload = JSON.stringify(prefsData, null, 1)
      await fs.promises.writeFile(prefsFile + '.tmp', payload)
      await fs.promises.rename(prefsFile + '.tmp', prefsFile)
    } while (prefsDirty)
  } catch {} finally { prefsWriting = false }
}

function mpvBinary() {
  if (process.env.FREEDOOOM_MPV) return process.env.FREEDOOOM_MPV
  if (packaged) {
    if (isWin) return path.join(mpvDir, 'Lagoon Player.exe')
    if (isMac) return path.join(mpvDir, 'mpv.app', 'Contents', 'MacOS', 'mpv')
    return path.join(mpvDir, 'mpv')
  }
  if (isWin) return path.join(devRoot, 'vendor', 'mpv-win', 'mpv.exe')
  if (isMac) {
    const vendored = path.join(devRoot, 'vendor', 'mpv-mac', 'mpv.app', 'Contents', 'MacOS', 'mpv')
    if (fs.existsSync(vendored)) return vendored
  }
  return 'mpv'
}

// ------------------------------------------------------------------------------------------------- state

let library = null
let engine = null
let player = null
let web = null
let updater = null
let libraryWanted = true      // engine's view: library page visible?
let hideTimer = null
let quitting = false
let resolverState = null      // last resolver event while shown, re-routed when surfaces change

function libraryBounds() {
  if (library && !library.isDestroyed()) {
    const b = library.getNormalBounds ? library.getNormalBounds() : library.getBounds()
    return { x: b.x, y: b.y, width: b.width, height: b.height }
  }
  const area = screen.getPrimaryDisplay().workArea
  return { x: area.x + 40, y: area.y + 40, width: Math.min(1440, area.width - 80), height: Math.min(880, area.height - 80) }
}

function sendLibrary(ev) {
  if (library && !library.isDestroyed()) library.webContents.send('fd-event', ev)
}

function playerShowing() {
  return !!(player && player.active && player.windowShown)
}

function libraryShowing() {
  return !!(library && !library.isDestroyed() && library.isVisible() && !library.isMinimized())
}

function showLibrary() {
  clearTimeout(hideTimer)
  if (!library || library.isDestroyed()) return
  if (!library.isVisible()) library.show()
  if (library.isMinimized()) library.restore()
  library.focus()
  library.webContents.focus()
}

function hideLibraryWhenCovered(waitFor) {
  clearTimeout(hideTimer)
  const hide = () => {
    if (libraryWanted || !library || library.isDestroyed()) return
    // Keep the library up while a dialog or the resolver is still on it.
    if (resolverState && !playerShowing()) return
    library.hide()
  }
  if (waitFor === 'now') hide()
  else hideTimer = setTimeout(hide, 2600)
}

// ----------------------------------------------------------------------------------------- engine events

function onEngineEvent(ev) {
  switch (ev.event) {
    case 'library':
      libraryWanted = !!ev.visible
      if (ev.visible) {
        player?.hide()
        showLibrary()
        sendLibrary({ event: 'library', visible: true })
      } else {
        sendLibrary({ event: 'library', visible: false })
        hideLibraryWhenCovered()
      }
      break
    case 'resolver':
      resolverState = ev.show ? { ...resolverState, ...ev } : null
      routeResolver()
      break
    case 'dialog':
      if (!ev.close) {
        // Dialogs live in the library window; bring it up over a hidden player or website.
        if (!libraryShowing()) showLibrary()
        library?.setAlwaysOnTop(!libraryWanted, 'floating')
      } else {
        library?.setAlwaysOnTop(false)
        if (!libraryWanted && (playerShowing() || web?.siteVisible)) hideLibraryWhenCovered('now')
      }
      sendLibrary(ev)
      break
    case 'toast':
      if (libraryShowing() && libraryWanted) sendLibrary(ev)
      else if (player?.active && player.windowShown) player.notice(player.session, ev.text, 3500)
      else if (!web?.toast(ev.text)) sendLibrary(ev)
      break
    case 'js':
      if (library && !library.isDestroyed()) library.webContents.executeJavaScript(ev.code, false).catch(err => log('js failed: ' + err.message))
      break
    case 'site':
      onSiteEvent(ev)
      break
    case 'probe':
      if (ev.action === 'open') web.openProbe(ev)
      else web.closeProbe(ev)
      break
    case 'play': {
      const geometry = libraryBounds()
      if (resolverState) player.loading({}) // the library overlay stays until the video window is up
      player.play(ev, geometry).catch(err => {
        log('play failed: ' + err.message)
        engine.cmd({ cmd: 'player.error', session: ev.session, reason: 'mpv: ' + err.message })
      })
      break
    }
    case 'mpv':
      if (player.session === ev.session) player.command(ev.args)
      break
    case 'osc':
      player.osc(ev.session, ev.state)
      break
    case 'notice':
      player.notice(ev.session, ev.text, ev.ms)
      break
    case 'stop':
      player.stopSession(ev.session)
      break
    default:
      log('unhandled engine event ' + ev.event)
  }
}

function routeResolver() {
  const ev = resolverState
  if (!ev) {
    sendLibrary({ event: 'resolver', show: false })
    player?.loading({})
    return
  }
  if (!libraryWanted && player?.windowShown) {
    sendLibrary({ event: 'resolver', show: false })
    player.loading({ title: ev.title || '', status: ev.status || '', detail: ev.detail || '', hint: ev.hint || '' })
    return
  }
  if (!libraryShowing()) showLibrary()
  sendLibrary(ev)
}

function onSiteEvent(ev) {
  if (ev.action === 'open') {
    web.openSite(ev, libraryBounds())
    const entry = web.site
    entry.win.once('show', () => { if (!libraryWanted) hideLibraryWhenCovered('now') })
    entry.win.on('closed', () => { if (!libraryWanted && !player?.active) showLibrary() })
    return
  }
  if (ev.action === 'show' && web.site) {
    web.siteAction(ev)
    if (!libraryWanted) hideLibraryWhenCovered('now')
    return
  }
  web.siteAction(ev)
}

// ----------------------------------------------------------------------------------------- player events

function wirePlayer() {
  player.on('tick', tick => engine.cmd(tick))
  player.on('error', (session, reason) => engine.cmd({ cmd: 'player.error', session, reason: String(reason) }))
  player.on('closed', session => {
    engine.cmd({ cmd: 'player.closed', session })
    showLibrary()
  })
  player.on('window-shown', () => {
    if (!libraryWanted) {
      if (resolverState) routeResolver()
      hideLibraryWhenCovered('now')
    }
  })
  player.on('script', (session, args) => {
    const [name, a, b] = args
    switch (name) {
      case 'fd-back':
        engine.cmd({ cmd: 'back' })
        break
      case 'fd-ok':
        engine.cmd({ cmd: 'ok' })
        break
      case 'fd-control':
        engine.cmd({ cmd: 'player.control', session: Number(a) || session, value: String(b || '') })
        break
      case 'fd-next-now':
        engine.cmd({ cmd: 'player.control', session, value: 'next-now' })
        break
      case 'fd-next-cancel':
        engine.cmd({ cmd: 'player.control', session, value: 'next-cancel' })
        break
      default:
        break
    }
  })
}

// ----------------------------------------------------------------------------------------- library window

function mimeFor(file) {
  const ext = path.extname(file).toLowerCase()
  return ({
    '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
    '.json': 'application/json; charset=utf-8', '.jpg': 'image/jpeg', '.jpeg': 'image/jpeg', '.png': 'image/png',
    '.svg': 'image/svg+xml', '.woff2': 'font/woff2', '.ttf': 'font/ttf', '.ico': 'image/x-icon', '.webp': 'image/webp'
  })[ext] || 'application/octet-stream'
}

function buildStaticFileIndex(rootDir) {
  const index = new Map()
  const walk = (dir, prefix) => {
    let entries
    try { entries = fs.readdirSync(dir, { withFileTypes: true }) } catch { return }
    for (const ent of entries) {
      const rel = prefix ? prefix + '/' + ent.name : ent.name
      const full = path.join(dir, ent.name)
      if (ent.isDirectory()) walk(full, rel)
      else if (ent.isFile()) index.set(rel, full)
    }
  }
  walk(rootDir, '')
  return index
}

function registerLibraryProtocol() {
  const staticIndex = buildStaticFileIndex(uiDir)
  protocol.handle('fdapp', async request => {
    const url = new URL(request.url)
    if (url.host !== 'library') return new Response(null, { status: 403 })
    let rel = decodeURIComponent(url.pathname).replace(/^\/+/, '')
    if (!rel) rel = 'index.html'
    if (rel === 'update/status') {
      return new Response(JSON.stringify(updater ? updater.status() : {}), {
        headers: { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store' }
      })
    }
    if (rel === 'update/check') {
      const force = url.searchParams.get('force') === '1'
      if (updater) updater.check(force)
      return new Response(JSON.stringify(updater ? updater.status() : {}), {
        headers: { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store' }
      })
    }
    if (rel === 'update/install') {
      if (updater) updater.install()
      return new Response(JSON.stringify(updater ? updater.status() : {}), {
        headers: { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store' }
      })
    }
    const file = staticIndex.get(rel)
    if (file) {
      const body = await fs.promises.readFile(file)
      const immutable = rel.startsWith('art/') || rel.startsWith('fonts/') || rel.endsWith('.woff2')
      return new Response(body, {
        headers: {
          'content-type': mimeFor(file),
          'cache-control': immutable ? 'public, max-age=31536000, immutable' : 'no-cache'
        }
      })
    }
    const res = await engine.lib(url.pathname.replace(/^\/+/, '') + url.search)
    return new Response(res.status === 204 ? null : res.body, {
      status: res.status || 200, headers: { 'content-type': res.type, 'cache-control': 'no-store' }
    })
  })
  // The library navigates to freedooom://… for every action (as on Android); swallow and forward them.
  protocol.handle('freedooom', request => {
    forwardNav(request.url)
    return new Response(null, { status: 204 })
  })
}

let lastNav = { url: '', at: 0 }
function forwardNav(url) {
  const now = Date.now()
  if (lastNav.url === url && now - lastNav.at < 300) return
  lastNav = { url, at: now }
  if (url.startsWith('freedooom://exit')) {
    // Desktop: Esc on Home never closes the app; it only leaves full screen.
    if (library?.isFullScreen()) library.setFullScreen(false)
    return
  }
  engine.cmd({ cmd: 'nav', url })
}

function createLibrary() {
  const saved = prefs.get('libraryBounds', null)
  const area = screen.getPrimaryDisplay().workArea
  const opts = {
    width: saved?.width || Math.min(1480, area.width - 60),
    height: saved?.height || Math.min(900, area.height - 60),
    x: saved?.x, y: saved?.y,
    minWidth: 900, minHeight: 560,
    show: false,
    backgroundColor: '#000000',
    title: 'Lagoon Movies',
    icon: iconPath,
    autoHideMenuBar: true,
    webPreferences: {
      preload: path.join(__dirname, 'preload-library.js'),
      contextIsolation: true,
      sandbox: true,
      spellcheck: false,
      backgroundThrottling: false
    }
  }
  library = new BrowserWindow(opts)
  library.setMenuBarVisibility(false)
  if (saved?.maximized) library.maximize()
  library.once('ready-to-show', () => { library.show(); library.focus() })

  const wc = library.webContents
  wc.on('will-navigate', (event, url) => {
    if (url.startsWith('freedooom:')) {
      event.preventDefault()
      forwardNav(url)
    } else if (url !== 'fdapp://library/index.html') {
      event.preventDefault()
      if (/^https?:/i.test(url)) shell.openExternal(url)
    }
  })
  wc.setWindowOpenHandler(({ url }) => {
    if (/^https?:/i.test(url)) shell.openExternal(url)
    return { action: 'deny' }
  })
  wc.on('render-process-gone', (_e, details) => {
    log('library renderer gone: ' + details.reason)
    if (!quitting) setTimeout(() => wc.reload(), 500)
  })
  wc.on('console-message', ({ level, message, lineNumber, sourceId }) => {
    if (level === 'error' || level === 'warning') log(`library console: ${message} (${sourceId}:${lineNumber})`)
  })
  const saveBounds = () => {
    if (library.isDestroyed() || library.isFullScreen()) return
    const b = library.getNormalBounds()
    prefs.set('libraryBounds', { ...b, maximized: library.isMaximized() })
  }
  library.on('resize', saveBounds)
  library.on('move', saveBounds)
  library.on('close', () => { quitting = true })
  library.on('closed', () => {
    library = null
    app.quit()
  })
  library.loadURL('fdapp://library/index.html')
}

ipcMain.on('fd-cmd', (_e, body) => {
  if (_e.sender !== library?.webContents || _e.senderFrame !== _e.sender.mainFrame) return
  if (['dialog', 'ok', 'back'].includes(body?.cmd)) engine.cmd(body)
})
ipcMain.on('fd-window', (e, action) => {
  const win = BrowserWindow.fromWebContents(e.sender)
  if (!win) return
  if (action === 'fullscreen') win.setFullScreen(!win.isFullScreen())
  else if (action === 'leave-fullscreen' && win.isFullScreen()) win.setFullScreen(false)
  else if (action === 'minimize') win.minimize()
})
ipcMain.handle('fd-info', () => ({ platform: process.platform, version: app.getVersion() }))
ipcMain.on('fd-site-script', e => { e.returnValue = web ? web.scriptFor(e.sender.id) : '' })

// ------------------------------------------------------------------------------------------------- start

function fatal(message) {
  if (quitting) return
  quitting = true
  log('fatal: ' + message)
  dialog.showErrorBox('Lagoon Movies could not start', `${message}\n\nLog file: ${logFile}`)
  app.quit()
}

app.on('second-instance', () => showLibrary())
app.on('activate', () => showLibrary())
app.on('window-all-closed', () => app.quit())
app.on('before-quit', () => {
  quitting = true
  try { player?.quit() } catch {}
  try { web?.closeAll() } catch {}
  try { engine?.stop() } catch {}
})

app.whenReady().then(() => {
  if (isMac) {
    Menu.setApplicationMenu(Menu.buildFromTemplate([
      { role: 'appMenu' },
      { role: 'editMenu' },
      { role: 'windowMenu' }
    ]))
  } else {
    Menu.setApplicationMenu(null)
  }
  nativeTheme.themeSource = 'dark'
  log(`Lagoon ${app.getVersion()} starting (${process.platform}, packaged=${packaged})`)
  const dataDir = path.join(userData, 'data')
  fs.mkdirSync(dataDir, { recursive: true })
  engine = new Engine({ resources, devRoot, dataDir, uiDir, log })
  engine.on('event', ev => {
    try { onEngineEvent(ev) } catch (err) { log('event error: ' + (err.stack || err)) }
  })
  engine.on('fatal', err => fatal('The playback engine stopped: ' + err.message))
  engine.start()

  player = new Player({
    mpvPath: mpvBinary(), scriptPath: path.join(mpvDir, 'freedooom.lua'), fontsDir: path.join(uiDir, 'fonts'), prefs, log
  })
  wirePlayer()
  web = new Web({
    engine, preload: path.join(__dirname, 'preload-site.js'), siteScriptPath: path.join(uiDir, 'site.js'),
    icon: iconPath, log, uiDir
  })
  updater = new Updater({
    currentVersion: app.getVersion(),
    log,
    onState: state => {
      if (library && !library.isDestroyed()) {
        library.webContents.executeJavaScript(`window.onUpdateState&&onUpdateState(${JSON.stringify(state)})`).catch(() => {})
      }
    },
    quitApp: () => { quitting = true; app.quit() }
  })
  registerLibraryProtocol()
  createLibrary()
  setTimeout(() => updater.check(false), 3500)
  // Warm mpv up in the background so the first Play starts instantly.
  setTimeout(() => player.ensure(libraryBounds()).catch(err => log('mpv warm-up failed: ' + err.message)), 1500)
})

