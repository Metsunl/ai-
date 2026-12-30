import test from 'node:test';
import assert from 'node:assert/strict';
import vm from 'node:vm';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const { CHANNELS } = require('../lib/ipc-handlers.js');

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const DESKTOP_DIR = path.resolve(__dirname, '..');
const PRELOAD_PATH = path.join(DESKTOP_DIR, 'preload.js');
const preloadSource = fs.readFileSync(PRELOAD_PATH, 'utf8');

const EXPECTED_API_KEYS = [
  'createTodo',
  'deleteTodo',
  'getBackendStatus',
  'getJob',
  'getLatestBriefing',
  'getPreferences',
  'hideWindow',
  'listTodos',
  'notifyReady',
  'onBackendStatus',
  'onWindowShown',
  'openExternal',
  'openLogs',
  'recordNewsClick',
  'refresh',
  'retryBackend',
  'savePreferences',
  'updateTodo',
];

function loadPreload() {
  const invokes = [];
  const listeners = new Map();
  const ipcRenderer = {
    invoke: (...args) => {
      invokes.push(args);
      return Promise.resolve({ ok: true, data: args });
    },
    on: (channel, listener) => {
      const list = listeners.get(channel) || [];
      list.push(listener);
      listeners.set(channel, list);
    },
    removeListener: (channel, listener) => {
      const list = listeners.get(channel) || [];
      listeners.set(
        channel,
        list.filter((item) => item !== listener),
      );
    },
    send: () => {
      throw new Error('preload 不应调用 ipcRenderer.send');
    },
    sendSync: () => {
      throw new Error('preload 不应调用 ipcRenderer.sendSync');
    },
  };
  let exposed = null;
  const contextBridge = {
    exposeInMainWorld: (name, api) => {
      exposed = { name, api };
    },
  };
  const sandbox = {
    require: (name) => {
      if (name !== 'electron') throw new Error(`preload 不应加载模块：${name}`);
      return { contextBridge, ipcRenderer };
    },
    console,
  };
  vm.runInNewContext(preloadSource, sandbox, { filename: PRELOAD_PATH });
  return { exposed, invokes, listeners, ipcRenderer };
}

test('preload: 只向 window 暴露 briefing，键集合有限且不含敏感能力', () => {
  const { exposed, ipcRenderer } = loadPreload();
  assert.ok(exposed, '应调用 contextBridge.exposeInMainWorld');
  assert.equal(exposed.name, 'briefing');

  const api = exposed.api;
  assert.deepEqual(Object.keys(api).sort(), EXPECTED_API_KEYS);
  assert.equal(Object.isFrozen(api), true);

  for (const key of Object.keys(api)) {
    assert.equal(typeof api[key], 'function', `${key} 应为函数`);
    assert.equal(/token|ipc|http|path|secret|require|process|electron|send/i.test(key), false, `键名 ${key} 不应泄露能力`);
  }

  // 不暴露令牌、环境变量或原始的 ipcRenderer / require / process
  assert.equal(api.ipcRenderer, undefined);
  assert.equal(api.require, undefined);
  assert.equal(api.process, undefined);
  assert.equal(api.token, undefined);
  assert.equal(api.getToken, undefined);
  assert.equal(api.send, undefined);
  assert.equal(api.invoke, undefined);
  assert.equal(Object.values(api).includes(ipcRenderer), false);
  assert.equal(Object.values(api).includes(ipcRenderer.invoke), false);
  assert.equal(JSON.stringify(Object.keys(api)).includes('token'), false);
});

test('preload: 每个业务方法映射到固定 IPC 通道与参数', async () => {
  const { exposed, invokes } = loadPreload();
  const api = exposed.api;
  const cases = [
    ['getLatestBriefing', [], [CHANNELS.LATEST]],
    ['refresh', [], [CHANNELS.GENERATE]],
    ['getJob', [42], [CHANNELS.JOB, 42]],
    ['listTodos', [], [CHANNELS.TODOS_LIST]],
    ['createTodo', [{ text: '写周报' }], [CHANNELS.TODOS_CREATE, { text: '写周报' }]],
    ['updateTodo', [7, { done: true }], [CHANNELS.TODOS_UPDATE, 7, { done: true }]],
    ['deleteTodo', [7], [CHANNELS.TODOS_DELETE, 7]],
    ['openExternal', ['https://example.com'], [CHANNELS.OPEN_EXTERNAL, 'https://example.com']],
    ['notifyReady', [{ headline: '标题' }], [CHANNELS.NOTIFY_READY, { headline: '标题' }]],
    ['getBackendStatus', [], [CHANNELS.BACKEND_STATUS]],
    ['retryBackend', [], [CHANNELS.RETRY_BACKEND]],
    ['openLogs', [], [CHANNELS.OPEN_LOGS]],
    ['hideWindow', [], [CHANNELS.HIDE_WINDOW]],
    ['getPreferences', [], [CHANNELS.PREFERENCES_GET]],
    ['savePreferences', [{ topics: ['ai'] }], [CHANNELS.PREFERENCES_SET, { topics: ['ai'] }]],
    ['recordNewsClick', [{ title: '标题' }], [CHANNELS.RECORD_NEWS_CLICK, { title: '标题' }]],
  ];
  const seenChannels = new Set();
  for (const [method, args, expected] of cases) {
    const result = await api[method](...args);
    assert.deepEqual(invokes.at(-1), expected, `${method} 的调用参数`);
    assert.deepEqual(result, { ok: true, data: expected });
    seenChannels.add(expected[0]);
  }
  // 覆盖全部调用型通道
  const invokeChannels = Object.values(CHANNELS).filter(
    (channel) => channel !== CHANNELS.BACKEND_STATUS_EVENT && channel !== CHANNELS.WINDOW_SHOWN_EVENT,
  );
  assert.deepEqual([...seenChannels].sort(), [...invokeChannels].sort());
});

test('preload: 状态订阅只监听固定事件、支持取消且回调异常不冒泡', () => {
  const { exposed, listeners } = loadPreload();
  const api = exposed.api;

  const received = [];
  const unsubscribe = api.onBackendStatus((payload) => received.push(payload));
  assert.equal(typeof unsubscribe, 'function');
  assert.equal(listeners.get(CHANNELS.BACKEND_STATUS_EVENT).length, 1);

  const listener = listeners.get(CHANNELS.BACKEND_STATUS_EVENT)[0];
  listener({}, { state: 'ready', message: 'ok', seq: 2 });
  assert.deepEqual(received, [{ state: 'ready', message: 'ok', seq: 2 }]);
  unsubscribe();
  assert.equal(listeners.get(CHANNELS.BACKEND_STATUS_EVENT).length, 0);

  // 非函数回调不注册
  const noop = api.onBackendStatus('not-a-function');
  assert.equal(typeof noop, 'function');
  assert.equal((listeners.get(CHANNELS.BACKEND_STATUS_EVENT) || []).length, 0);

  // 回调抛错不应影响主进程推送
  api.onBackendStatus(() => {
    throw new Error('renderer callback boom');
  });
  const throwingListener = listeners.get(CHANNELS.BACKEND_STATUS_EVENT)[0];
  assert.doesNotThrow(() => throwingListener({}, { state: 'failed' }));

  // onWindowShown 监听 app:shown
  const shownEvents = [];
  const offShown = api.onWindowShown((payload) => shownEvents.push(payload));
  assert.equal(listeners.get(CHANNELS.WINDOW_SHOWN_EVENT).length, 1);
  listeners.get(CHANNELS.WINDOW_SHOWN_EVENT)[0]({}, { at: 123 });
  assert.deepEqual(shownEvents, [{ at: 123 }]);
  offShown();
  assert.equal(listeners.get(CHANNELS.WINDOW_SHOWN_EVENT).length, 0);
});

test('preload: 源码不读取令牌/环境变量、不直接联网、不使用 send/sendSync', () => {
  assert.equal(/BRIEFING_LOCAL_TOKEN|process\.env|process\.argv|process\.cwd/.test(preloadSource), false);
  assert.equal(/\bfetch\s*\(|XMLHttpRequest|WebSocket|node:http|require\(['"]http['"]\)/.test(preloadSource), false);
  assert.equal(/\.sendSync\s*\(|ipcRenderer\.send\s*\(/.test(preloadSource), false);
  assert.equal(/exposeInMainWorld\s*\(\s*['"](?!briefing['"])/.test(preloadSource), false);

  // 源码里出现的 invoke/subscribe 通道均在主进程 CHANNELS 白名单内
  const usedInvoke = [...preloadSource.matchAll(/\binvoke\('([^']+)'/g)].map((m) => m[1]);
  const usedSubscribe = [...preloadSource.matchAll(/\bsubscribe\('([^']+)'/g)].map((m) => m[1]);
  const allowedInvoke = new Set(Object.values(CHANNELS));
  for (const channel of [...usedInvoke, ...usedSubscribe]) {
    assert.equal(allowedInvoke.has(channel), true, `preload 使用了未定义通道 ${channel}`);
  }
  assert.ok(usedSubscribe.includes(CHANNELS.BACKEND_STATUS_EVENT));
  assert.ok(usedSubscribe.includes(CHANNELS.WINDOW_SHOWN_EVENT));
});

test('main.js: 安全与启动配置符合要求（静态检查）', () => {
  const mainSource = fs.readFileSync(path.join(DESKTOP_DIR, 'main.js'), 'utf8');
  const expectPattern = (pattern, label) => {
    assert.ok(pattern.test(mainSource), `main.js 缺少配置：${label}`);
  };
  expectPattern(/const APP_NAME = 'briefing-card'/, 'app 名称 briefing-card');
  expectPattern(/app\.setName\(APP_NAME\)/, 'app.setName');
  expectPattern(/app\.setAppUserModelId\(/, 'AppUserModelId');
  expectPattern(/BRIEFING_DATA_DIR/, '数据目录覆盖');
  expectPattern(/BRIEFING_EXTERNAL_SERVER/, '外部服务模式');
  expectPattern(/BRIEFING_LOCAL_TOKEN/, '外部服务令牌');
  expectPattern(/resolveRuntimePaths\(/, '运行时路径解析（开发/打包）');
  expectPattern(/isPackaged:\s*app\.isPackaged/, '使用 app.isPackaged 区分开发/打包');
  expectPattern(/resourcesPath:\s*process\.resourcesPath/, '打包资源根 process.resourcesPath');
  expectPattern(/fixturesDir:\s*runtime\.fixturesDir/, 'fixtures 使用运行时路径');
  expectPattern(/serverJar:\s*runtime\.serverJar/, 'serverJar 使用运行时路径');
  expectPattern(/promptPath:\s*runtime\.promptPath\b/, 'promptPath 传给 BackendManager');
  expectPattern(/javaPath:\s*runtime\.javaPath/, 'javaPath 使用运行时路径');
  expectPattern(/cwd:\s*runtime\.cwd/, 'cwd 使用运行时路径');
  expectPattern(/getRuntimeInfo:/, 'smoke hook 读取运行时路径信息');
  expectPattern(/getLastLaunchInfo:/, 'smoke hook 读取最近启动诊断');
  expectPattern(/isOfflineMode/, '离线模式解析（默认 true，仅 BRIEFING_OFFLINE=false 启用在线）');
  expectPattern(
    /offline:\s*isOfflineMode\(process\.env\.BRIEFING_OFFLINE\)/,
    '读取 BRIEFING_OFFLINE 环境变量',
  );
  expectPattern(/contextIsolation:\s*true/, 'contextIsolation');
  expectPattern(/nodeIntegration:\s*false/, 'nodeIntegration');
  expectPattern(/sandbox:\s*true/, 'sandbox');
  expectPattern(/setWindowOpenHandler\(\(\)\s*=>\s*\(\{\s*action:\s*'deny'\s*\}\)\)/, '禁止新窗口');
  expectPattern(/skipTaskbar:\s*true/, 'skipTaskbar');
  expectPattern(/alwaysOnTop:\s*true/, 'alwaysOnTop');
  expectPattern(/frame:\s*false/, '无边框');
  expectPattern(/const WINDOW_WIDTH = 420/, '窗口宽度');
  expectPattern(/const WINDOW_HEIGHT = 680/, '窗口高度');
  expectPattern(/label: '显示卡片'/, '托盘菜单-显示卡片');
  expectPattern(/label: '开机自启动'/, '托盘菜单-开机自启动');
  expectPattern(/label: '退出'/, '托盘菜单-退出');
  expectPattern(/getAutoStart\(/, '托盘菜单-读取开机自启动状态');
  expectPattern(/setAutoStart\(/, '托盘菜单-设置开机自启动状态');
  expectPattern(/TRAY_ICON_PATH/, '托盘图标路径引用');
  expectPattern(/const LOG_FILE_PATH = path\.join\(DATA_DIR, 'logs', 'server\.log'\)/, '固定日志文件路径');
  expectPattern(/function ensureServerLogFile\(\)/, '确保日志文件存在');
  expectPattern(/shell\.openPath\(logPath\)/, '用 shell.openPath 打开日志');
  expectPattern(/if \(envFlag\('BRIEFING_SMOKE_TEST'\)\) return true;/, '冒烟时不拉起外部编辑器');
  expectPattern(/openLogs: \(\) => openServerLog\(\)/, 'IPC 注入 openLogs');
  expectPattern(/getPreferences: \(\) => getPreferencesForRenderer\(\)/, 'IPC 注入内容偏好读取');
  expectPattern(/savePreferences: \(input\) => preferencesStore\.save\(input\)/, 'IPC 注入内容偏好保存');
  expectPattern(/recordNewsClick: \(input\) => preferencesStore\.recordClick\(input\)/, 'IPC 注入新闻点击记录');

  // 主进程不得把令牌写进日志/状态
  assert.equal(/console\.(log|error|warn)\([^)]*token/i.test(mainSource), false);

  const runtimePathsSource = fs.readFileSync(path.join(DESKTOP_DIR, 'lib', 'runtime-paths.js'), 'utf8');
  for (const [pattern, label] of [
    [/BRIEFING_SERVER_JAR/, 'BRIEFING_SERVER_JAR 覆盖'],
    [/BRIEFING_FIXTURES_DIR/, 'BRIEFING_FIXTURES_DIR 覆盖'],
    [/BRIEFING_LLM_PROMPT_PATH/, 'BRIEFING_LLM_PROMPT_PATH 覆盖'],
    [/BRIEFING_JAVA/, 'BRIEFING_JAVA 覆盖'],
    [/'server', SERVER_JAR_NAME/, 'bundled server jar 路径'],
    [/'data', 'fixtures'/, 'bundled fixtures 路径'],
    [/'prompts', 'morning\.txt'/, 'bundled prompt 路径'],
    [/'jre', 'bin', 'java\.exe'/, 'bundled JRE 路径'],
    [/briefing-server-0\.1\.0\.jar/, 'jar 文件名'],
  ]) {
    assert.ok(pattern.test(runtimePathsSource), `runtime-paths.js 缺少配置：${label}`);
  }

  const backendSource = fs.readFileSync(path.join(DESKTOP_DIR, 'lib', 'backend-manager.js'), 'utf8');
  for (const name of [
    'BRIEFING_LOCAL_TOKEN',
    'BRIEFING_DATA_DIR',
    'BRIEFING_FIXTURES_DIR',
    'BRIEFING_PORT',
    'BRIEFING_OFFLINE',
    'BRIEFING_LLM_PROMPT_PATH',
  ]) {
    assert.ok(backendSource.includes(`${name}:`) || backendSource.includes(name), `backend-manager 应处理环境变量 ${name}`);
  }
  // backend-manager 对 offline=false 必须向子进程传 'false'，默认传 'true'
  assert.ok(
    backendSource.includes("BRIEFING_OFFLINE: this.offline ? 'true' : 'false'"),
    'backend-manager 应按 offline 选项传 BRIEFING_OFFLINE=true/false',
  );
  assert.ok(
    backendSource.includes('const promptPath = this.promptPath || null;'),
    'backend-manager 应只使用已解析的 promptPath 选项作为 BRIEFING_LLM_PROMPT_PATH',
  );
  assert.equal(
    /process\.env\.BRIEFING_LLM_PROMPT_PATH/.test(backendSource),
    false,
    'backend-manager 不应直接读取原始 BRIEFING_LLM_PROMPT_PATH 环境变量（避免相对路径按子进程 cwd 解析）',
  );
  assert.ok(
    runtimePathsSource.includes('explicitPrompt'),
    'runtime-paths.js 应统一负责显式 BRIEFING_LLM_PROMPT_PATH 优先级与 path.resolve',
  );
  // LLM API key 仅由 Java 后端从继承的环境读取；桌面端主进程/preload 不直接读取或打印
  const preloadSource = fs.readFileSync(path.join(DESKTOP_DIR, 'preload.js'), 'utf8');
  for (const [source, label] of [
    [mainSource, 'main.js'],
    [backendSource, 'backend-manager.js'],
    [preloadSource, 'preload.js'],
  ]) {
    assert.equal(source.includes('BRIEFING_LLM_API_KEY'), false, `${label} 不应直接读取 BRIEFING_LLM_API_KEY`);
    assert.equal(source.includes('DEEPSEEK_API_KEY'), false, `${label} 不应直接读取 DEEPSEEK_API_KEY`);
  }
});

test('渲染进程: 不使用 innerHTML 等危险注入方式，HTML 无内联脚本/事件', () => {
  const appSource = fs.readFileSync(path.join(DESKTOP_DIR, 'renderer', 'app.js'), 'utf8');
  assert.equal(/\.innerHTML\s*=|\.outerHTML\s*=|insertAdjacentHTML\s*\(|document\.write\s*\(/.test(appSource), false);
  assert.equal(/\.srcdoc\s*=/.test(appSource), false);
  // 渲染进程不直接发起网络请求
  assert.equal(/\bfetch\s*\(|XMLHttpRequest|WebSocket|EventSource/.test(appSource), false);

  const html = fs.readFileSync(path.join(DESKTOP_DIR, 'renderer', 'index.html'), 'utf8');
  assert.equal(/\son[a-z]+\s*=/i.test(html), false, 'HTML 不应包含内联事件处理器');
  assert.equal(/<script(?![^>]*\bsrc=)[^>]*>/i.test(html), false, 'HTML 不应包含内联脚本');
  assert.match(html, /Content-Security-Policy/);
  assert.match(html, /connect-src 'none'/);
  assert.match(html, /<script src="format\.js" defer><\/script>/);
  assert.match(html, /<script src="app\.js" defer><\/script>/);
  assert.match(html, /id="open-logs-button"/);
  assert.match(html, /查看日志/);
  assert.ok(appSource.includes('handleOpenLogs'), 'app.js 应绑定查看日志处理函数');
  assert.ok(appSource.includes('api.openLogs()'), 'app.js 应通过 preload 的 openLogs 打开日志');
  // 晚报待办提醒固定元素与 90s 轮询上限
  assert.match(html, /id="evening-todo-reminder"/);
  assert.match(html, /id="evening-todo-reminder-text"/);
  assert.ok(appSource.includes('eveningTodoReminder('), 'app.js 应调用本地模板计算晚报待办提醒');
  assert.ok(appSource.includes('const POLL_TIMEOUT_MS = 90000'), '手动刷新 job 轮询上限应为 90s');

  const css = fs.readFileSync(path.join(DESKTOP_DIR, 'renderer', 'style.css'), 'utf8');
  assert.match(css, /-webkit-app-region:\s*drag/);
  assert.match(css, /::-webkit-scrollbar/);
});
