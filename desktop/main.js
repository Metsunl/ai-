'use strict';

/**
 * AI 简报桌面卡片 —— Electron 主进程入口。
 *
 * 说明：
 * - 渲染进程永远不直接访问网络或令牌；所有后端调用都经 preload → IPC → 本进程
 *   的 ApiClient（Node 原生 http，无 Origin 头）转发给本地 Java 服务；
 * - 本进程负责生成/持有令牌、启动和重启 Java 子进程、托盘与窗口生命周期。
 */

const fs = require('node:fs');
const path = require('node:path');
const {
  app,
  BrowserWindow,
  Tray,
  Menu,
  ipcMain,
  screen,
  shell,
  Notification,
  nativeImage,
} = require('electron');

const { ApiClient } = require('./lib/api-client');
const { BackendManager, DEFAULT_STARTUP_TIMEOUT_MS, isOfflineMode } = require('./lib/backend-manager');
const { getAutoStart, setAutoStart, isAutoStartSupported } = require('./lib/autostart');
const { PreferencesStore } = require('./lib/preferences');
const { CHANNELS, registerIpcHandlers } = require('./lib/ipc-handlers');
const { resolveRuntimePaths } = require('./lib/runtime-paths');

const APP_NAME = 'briefing-card';
const APP_USER_MODEL_ID = 'com.aibriefing.briefingcard';
const APP_TITLE = 'AI 简报';
const WINDOW_WIDTH = 420;
const WINDOW_HEIGHT = 680;
const WINDOW_MARGIN = 12;
const WINDOW_BLUR_TOGGLE_GUARD_MS = 250;
const DEFAULT_PORT = 18080;

const RENDERER_INDEX = path.join(__dirname, 'renderer', 'index.html');
const ASSETS_DIR = path.join(__dirname, 'assets');
const TRAY_ICON_PATH = path.join(ASSETS_DIR, 'tray.png');
const APP_ICON_PATH = path.join(ASSETS_DIR, 'icon.png');
const DEV_ROOT = path.join(__dirname, '..');

/** @type {BrowserWindow | null} */
let mainWindow = null;
/** @type {Tray | null} */
let tray = null;
/** @type {BackendManager | null} */
let backendManager = null;
/** @type {ApiClient | null} */
let apiClient = null;
let isQuitting = false;
let lastBlurHideAt = 0;
const activeNotifications = new Set();

// ---------------------------------------------------------------------------
// 配置
// ---------------------------------------------------------------------------

function envFlag(name) {
  const value = process.env[name];
  return value === '1' || value === 'true';
}

function parsePort(value) {
  if (typeof value !== 'string') return null;
  const trimmed = value.trim();
  if (!/^\d+$/.test(trimmed)) return null;
  const port = Number(trimmed);
  return Number.isInteger(port) && port >= 1 && port <= 65535 ? port : null;
}

function parsePositiveNumber(value, fallback) {
  const number = Number(value);
  return Number.isFinite(number) && number > 0 ? number : fallback;
}

/**
 * 运行时资源路径：开发期使用仓库内 server/target、data/fixtures、prompts 与 PATH 中的 java；
 * 打包期默认使用 process.resourcesPath 下的 bundled server/fixtures/prompts/JRE，显式环境变量优先。
 */
function getRuntimePaths() {
  return resolveRuntimePaths({
    isPackaged: app.isPackaged,
    resourcesPath: process.resourcesPath,
    devRoot: DEV_ROOT,
    env: process.env,
    existsSync: fs.existsSync,
  });
}

function resolveDataDir() {
  const override = process.env.BRIEFING_DATA_DIR;
  if (typeof override === 'string' && override.trim().length > 0) {
    return path.resolve(override.trim());
  }
  // app.getPath('appData') 在 Windows 上即 %APPDATA%（Roaming）。
  return path.join(app.getPath('appData'), APP_NAME);
}

/** 开发/冒烟时可用 BRIEFING_KEEP_OPEN=1 关闭“失焦隐藏”。 */
function keepOpenOnBlur() {
  return envFlag('BRIEFING_KEEP_OPEN') || envFlag('BRIEFING_SMOKE_TEST');
}

// ---------------------------------------------------------------------------
// 应用标识与数据目录（必须在 ready 之前设置）
// ---------------------------------------------------------------------------

app.setName(APP_NAME);
if (process.platform === 'win32') {
  app.setAppUserModelId(APP_USER_MODEL_ID);
}

const DATA_DIR = resolveDataDir();
try {
  fs.mkdirSync(DATA_DIR, { recursive: true });
} catch {
  /* 目录不可写时由后端/Electron 的后续错误暴露 */
}
app.setPath('userData', DATA_DIR);

// 后端日志固定位置：<DATA_DIR>/logs/server.log（不向渲染进程暴露任意路径）。
const LOG_FILE_PATH = path.join(DATA_DIR, 'logs', 'server.log');
const LOG_EMPTY_HINT = '# briefing-card 本地后端日志为空（尚未产生输出）。\n';
const preferencesStore = new PreferencesStore(DATA_DIR);

/** 冒烟测试默认跳过首次偏好引导；需要验证引导时可显式开启。 */
function getPreferencesForRenderer() {
  const data = preferencesStore.read();
  if (envFlag('BRIEFING_SMOKE_TEST') && !envFlag('BRIEFING_SMOKE_PREFERENCES')) {
    return { ...data, onboarded: true };
  }
  return data;
}

// ---------------------------------------------------------------------------
// 窗口
// ---------------------------------------------------------------------------

function computeWindowPosition() {
  const display = screen.getPrimaryDisplay();
  const area = display.workArea || display.bounds;
  return {
    x: Math.round(area.x + area.width - WINDOW_WIDTH - WINDOW_MARGIN),
    y: Math.round(area.y + area.height - WINDOW_HEIGHT - WINDOW_MARGIN),
  };
}

function positionWindow() {
  if (!mainWindow || mainWindow.isDestroyed()) return;
  const { x, y } = computeWindowPosition();
  mainWindow.setPosition(x, y, false);
}

function sendToRenderer(channel, payload) {
  if (!mainWindow || mainWindow.isDestroyed()) return;
  const wc = mainWindow.webContents;
  if (!wc || wc.isDestroyed()) return;
  try {
    wc.send(channel, payload);
  } catch {
    /* 窗口正在销毁时忽略 */
  }
}

function showMainWindow() {
  if (!mainWindow || mainWindow.isDestroyed()) return;
  positionWindow();
  if (mainWindow.isMinimized()) mainWindow.restore();
  mainWindow.show();
  mainWindow.setAlwaysOnTop(true);
  mainWindow.focus();
}

function hideMainWindow() {
  if (!mainWindow || mainWindow.isDestroyed()) return;
  mainWindow.hide();
}

function createMainWindow() {
  const { x, y } = computeWindowPosition();
  mainWindow = new BrowserWindow({
    width: WINDOW_WIDTH,
    height: WINDOW_HEIGHT,
    x,
    y,
    frame: false,
    transparent: false,
    backgroundColor: '#F3F5F9',
    resizable: false,
    maximizable: false,
    minimizable: false,
    fullscreenable: false,
    alwaysOnTop: true,
    skipTaskbar: true,
    show: false,
    title: APP_TITLE,
    icon: fs.existsSync(APP_ICON_PATH) ? APP_ICON_PATH : undefined,
    roundedCorners: true,
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
      spellcheck: false,
      backgroundThrottling: false,
      webSecurity: true,
      devTools: !app.isPackaged || envFlag('BRIEFING_DEVTOOLS'),
    },
  });

  mainWindow.setAlwaysOnTop(true);
  mainWindow.setMenuBarVisibility(false);

  const wc = mainWindow.webContents;
  // 安全加固：禁止弹出新窗口、禁止页面自行导航/嵌入 webview。
  wc.setWindowOpenHandler(() => ({ action: 'deny' }));
  wc.on('will-navigate', (event) => {
    event.preventDefault();
  });
  wc.on('will-attach-webview', (event) => {
    event.preventDefault();
  });
  wc.on('render-process-gone', (_event, details) => {
    console.error('[desktop] renderer process gone:', details && details.reason);
  });

  mainWindow.once('ready-to-show', () => {
    if (!mainWindow || mainWindow.isDestroyed()) return;
    if (envFlag('BRIEFING_START_HIDDEN')) return;
    showMainWindow();
  });

  mainWindow.on('blur', () => {
    if (isQuitting || keepOpenOnBlur()) return;
    if (mainWindow && !mainWindow.isDestroyed() && mainWindow.isVisible()) {
      lastBlurHideAt = Date.now();
      mainWindow.hide();
    }
  });

  mainWindow.on('show', () => {
    sendToRenderer(CHANNELS.WINDOW_SHOWN_EVENT, { at: Date.now() });
  });

  mainWindow.on('close', (event) => {
    // 关闭按钮/Alt+F4 仅隐藏到托盘，真正退出由托盘“退出”或 app.quit 触发。
    if (!isQuitting) {
      event.preventDefault();
      mainWindow.hide();
    }
  });

  mainWindow.on('closed', () => {
    mainWindow = null;
  });

  mainWindow.loadFile(RENDERER_INDEX).catch((err) => {
    console.error('[desktop] failed to load renderer:', err && err.message);
  });

  return mainWindow;
}

function onTrayClick() {
  if (!mainWindow || mainWindow.isDestroyed()) return;
  // 非开发模式下，点击托盘会让窗口先失焦隐藏；此时这次点击应视为“切换到隐藏”。
  const justHiddenByBlur = Date.now() - lastBlurHideAt < WINDOW_BLUR_TOGGLE_GUARD_MS;
  if (mainWindow.isVisible()) {
    hideMainWindow();
    return;
  }
  if (justHiddenByBlur) {
    lastBlurHideAt = 0;
    return;
  }
  showMainWindow();
}

function getAutoStartContext() {
  return {
    isPackaged: app.isPackaged,
    platform: process.platform,
    execPath: process.execPath,
    appPath: app.getAppPath(),
  };
}

function showAutoStartError(message) {
  try {
    showReadyNotification({ title: APP_TITLE, body: message });
  } catch {
    /* ignore */
  }
}

function buildTrayMenu() {
  const context = getAutoStartContext();
  const supported = isAutoStartSupported(context.platform);
  return Menu.buildFromTemplate([
    { label: '显示卡片', click: () => showMainWindow() },
    { type: 'separator' },
    {
      label: '开机自启动',
      type: 'checkbox',
      checked: supported ? getAutoStart(app, context) : false,
      enabled: supported,
      click: (menuItem) => {
        const result = setAutoStart(app, context, menuItem.checked);
        if (!result.ok) {
          menuItem.checked = !menuItem.checked;
          console.error('[desktop] autostart setting failed:', result.error);
          showAutoStartError(result.error);
        }
        refreshTrayMenu();
      },
    },
    { type: 'separator' },
    { label: '退出', click: () => quitApplication() },
  ]);
}

function refreshTrayMenu() {
  if (!tray) return;
  tray.setContextMenu(buildTrayMenu());
}

function createTray() {
  let image = nativeImage.createFromPath(TRAY_ICON_PATH);
  if (image.isEmpty()) image = nativeImage.createFromPath(APP_ICON_PATH);
  if (image.isEmpty()) {
    console.error('[desktop] tray icon missing:', TRAY_ICON_PATH);
    return;
  }
  try {
    tray = new Tray(image);
  } catch (err) {
    console.error('[desktop] failed to create tray:', err && err.message);
    return;
  }
  tray.setToolTip(`${APP_TITLE} · ${APP_NAME}`);
  refreshTrayMenu();
  tray.on('click', onTrayClick);
  tray.on('double-click', () => showMainWindow());
}

function quitApplication() {
  isQuitting = true;
  app.quit();
}

// ---------------------------------------------------------------------------
// 后端与 IPC
// ---------------------------------------------------------------------------

function buildBackendOptions() {
  const external = envFlag('BRIEFING_EXTERNAL_SERVER');
  const port = parsePort(process.env.BRIEFING_PORT) || DEFAULT_PORT;
  const runtime = getRuntimePaths();
  return {
    port,
    external,
    externalToken: external ? process.env.BRIEFING_LOCAL_TOKEN || null : null,
    dataDir: DATA_DIR,
    fixturesDir: runtime.fixturesDir,
    serverJar: runtime.serverJar,
    // 显式 BRIEFING_LLM_PROMPT_PATH > 打包内置 prompts > 开发期 prompts；由 BackendManager 传给 Java 子进程。
    promptPath: runtime.promptPath,
    // 默认离线（true，使用离线 fixture）；仅显式 BRIEFING_OFFLINE=false 时启用在线采集。
    offline: isOfflineMode(process.env.BRIEFING_OFFLINE),
    javaPath: runtime.javaPath,
    cwd: runtime.cwd,
    startupTimeoutMs: parsePositiveNumber(
      process.env.BRIEFING_STARTUP_TIMEOUT_MS,
      DEFAULT_STARTUP_TIMEOUT_MS,
    ),
  };
}

function setupBackend() {
  backendManager = new BackendManager(buildBackendOptions());
  // ApiClient 每次请求时动态读取端口与令牌，这样重试/重启后自动生效。
  apiClient = new ApiClient({
    getPort: () => backendManager.getPort(),
    getToken: () => backendManager.getToken(),
  });
  backendManager.on('status', (status) => {
    sendToRenderer(CHANNELS.BACKEND_STATUS_EVENT, status);
  });
}

function showReadyNotification(note) {
  if (!Notification.isSupported()) return false;
  try {
    const notification = new Notification({
      title: note.title,
      body: note.body,
      icon: fs.existsSync(APP_ICON_PATH) ? APP_ICON_PATH : undefined,
    });
    activeNotifications.add(notification);
    let releaseTimer = null;
    const release = () => {
      if (releaseTimer) {
        clearTimeout(releaseTimer);
        releaseTimer = null;
      }
      activeNotifications.delete(notification);
    };
    notification.on('click', () => {
      showMainWindow();
      release();
    });
    notification.on('close', release);
    notification.on('failed', release);
    // 兜底：部分 Windows 环境下通知被系统静默丢弃时可能不触发 close，定时释放引用。
    releaseTimer = setTimeout(release, 60000);
    if (typeof releaseTimer.unref === 'function') releaseTimer.unref();
    notification.show();
    return true;
  } catch (err) {
    console.error('[desktop] notification failed:', err && err.message);
    return false;
  }
}

function ensureServerLogFile() {
  fs.mkdirSync(path.dirname(LOG_FILE_PATH), { recursive: true });
  if (!fs.existsSync(LOG_FILE_PATH)) {
    // 追加模式创建：并发调用/已有内容都不会被覆盖，提示文案不含任何敏感信息。
    fs.writeFileSync(LOG_FILE_PATH, LOG_EMPTY_HINT, { encoding: 'utf8', flag: 'a' });
  }
  return LOG_FILE_PATH;
}

/**
 * 打开固定的后端日志文件（<DATA_DIR>/logs/server.log）。
 * 失败时抛错，由 IPC handler 归一化为 LOG_OPEN_FAILED。
 * BRIEFING_SMOKE_TEST=1 时只确保文件存在，不拉起外部编辑器，避免自动化测试弹窗。
 */
async function openServerLog() {
  const logPath = ensureServerLogFile();
  if (envFlag('BRIEFING_SMOKE_TEST')) return true;
  const errorMessage = await shell.openPath(logPath);
  if (typeof errorMessage === 'string' && errorMessage.length > 0) {
    throw new Error('无法打开日志文件');
  }
  return true;
}

function setupIpc() {
  registerIpcHandlers(ipcMain, {
    api: apiClient,
    backend: backendManager,
    openExternal: (url) => shell.openExternal(url),
    showWindow: showMainWindow,
    hideWindow: hideMainWindow,
    notify: (note) => Promise.resolve(showReadyNotification(note)),
    openLogs: () => openServerLog(),
    getPreferences: () => getPreferencesForRenderer(),
    savePreferences: (input) => preferencesStore.save(input),
    recordNewsClick: (input) => preferencesStore.recordClick(input),
    isTrusted: (event) =>
      Boolean(mainWindow && !mainWindow.isDestroyed() && event && event.sender === mainWindow.webContents),
  });
}

// ---------------------------------------------------------------------------
// 应用生命周期
// ---------------------------------------------------------------------------

async function onReady() {
  setupBackend();
  setupIpc();
  createMainWindow();
  if (!envFlag('BRIEFING_NO_TRAY')) createTray();

  backendManager.start().catch((err) => {
    console.error('[desktop] backend start failed:', err && err.message);
  });

  if (envFlag('BRIEFING_SMOKE_TEST')) {
    try {
      require('./test/smoke-hook.cjs').attach({
        app,
        getWindow: () => mainWindow,
        getBackendStatus: () => (backendManager ? backendManager.status : null),
        getRuntimeInfo: () => ({ ...getRuntimePaths(), dataDir: DATA_DIR, logFilePath: LOG_FILE_PATH }),
        getLastLaunchInfo: () =>
          backendManager && typeof backendManager.getLastLaunchInfo === 'function'
            ? backendManager.getLastLaunchInfo()
            : null,
        quit: async (code) => {
          // 先结束 Java 子进程再退出，避免冒烟测试留下孤儿进程。
          isQuitting = true;
          try {
            if (backendManager) await backendManager.stop();
          } catch {
            /* ignore */
          }
          app.exit(code);
        },
      });
    } catch (err) {
      console.error('[desktop] smoke hook failed to attach:', err);
      app.exit(1);
    }
  }
}

const gotSingleInstanceLock = app.requestSingleInstanceLock();

if (!gotSingleInstanceLock) {
  app.quit();
} else {
  app.on('second-instance', () => {
    showMainWindow();
  });

  app.whenReady().then(onReady).catch((err) => {
    console.error('[desktop] startup failed:', err);
    app.quit();
  });

  app.on('before-quit', () => {
    isQuitting = true;
    if (backendManager) {
      backendManager.stop().catch(() => {});
    }
    activeNotifications.clear();
  });

  app.on('will-quit', () => {
    if (tray) {
      try {
        tray.destroy();
      } catch {
        /* ignore */
      }
      tray = null;
    }
  });

  // 托盘常驻应用：窗口隐藏/关闭不退出；退出由托盘菜单或显式 app.quit 触发。
  app.on('window-all-closed', () => {});

  app.on('activate', () => {
    showMainWindow();
  });
}
