'use strict';

/**
 * 集成冒烟测试启动器。
 *
 * 用法：
 *   npm run test:smoke            # 使用已构建的 Java jar（默认 server/target/briefing-server-0.1.0.jar）
 *   npm run test:smoke:mock       # 不依赖 Java：内置模拟后端（external 模式）+ 后端不可用降级场景
 *   node test/run-smoke.cjs --mock --scenario=happy
 *   node test/run-smoke.cjs --mock --scenario=backend-down
 *
 * 说明：
 * - 真实后端模式若 jar 不存在会打印 SMOKE_SKIPPED 并以 0 退出（设置 BRIEFING_SMOKE_STRICT=1 可改为退出码 2）。
 * - 真实后端模式的初始简报断言为宽松模式（允许后端启动即触发补跑），但仍要求刷新成功（可用
 *   BRIEFING_SMOKE_ALLOW_REFRESH_FAILURE=1 放宽为只要求流程结束）。
 * - 所有临时数据写到系统临时目录，不污染仓库。
 */

const crypto = require('node:crypto');
const fs = require('node:fs');
const net = require('node:net');
const os = require('node:os');
const path = require('node:path');
const { spawn, spawnSync } = require('node:child_process');
const { MockBackend } = require('./helpers/mock-server.cjs');

const DESKTOP_DIR = path.resolve(__dirname, '..');
const REPO_ROOT = path.resolve(DESKTOP_DIR, '..');
const FIXTURE_PATH = path.join(REPO_ROOT, 'data', 'fixtures', 'briefing-latest.json');
const DEFAULT_JAR = path.join(REPO_ROOT, 'server', 'target', 'briefing-server-0.1.0.jar');

const argv = process.argv.slice(2);
const mockFlag = argv.includes('--mock');
let scenarioArg = '';
for (let i = 0; i < argv.length; i += 1) {
  if (argv[i].startsWith('--scenario=')) scenarioArg = argv[i].slice('--scenario='.length);
  else if (argv[i] === '--scenario' && argv[i + 1]) scenarioArg = argv[i + 1];
}

function log(message) {
  process.stdout.write(`[run-smoke] ${message}\n`);
}

function readFixture() {
  const envelope = JSON.parse(fs.readFileSync(FIXTURE_PATH, 'utf8'));
  if (!envelope || !envelope.data || !envelope.data.briefing) {
    throw new Error(`fixture 格式异常：${FIXTURE_PATH}`);
  }
  return envelope.data;
}

function loadLatestFixtures() {
  const dir = path.join(REPO_ROOT, 'contract', 'fixtures');
  const map = {};
  for (const key of [
    'ready',
    'stale',
    'running',
    'evening',
    'manual',
    'empty',
    'failed-no-snapshot',
    'running-no-snapshot',
  ]) {
    const envelope = JSON.parse(fs.readFileSync(path.join(dir, `briefing-latest.${key}.json`), 'utf8'));
    map[key] = envelope.data;
  }
  return map;
}

function expectedFromFixture(fixture) {
  return {
    headline: fixture.briefing.headline,
    firstNewsTitle: fixture.briefing.news[0].title,
    tempText: `${fixture.briefing.weather.temp}°`,
    aqiText: String(fixture.briefing.weather.aqi),
  };
}

function cleanBaseEnv() {
  const env = { ...process.env };
  delete env.ELECTRON_RUN_AS_NODE;
  for (const key of Object.keys(env)) {
    if (key.startsWith('BRIEFING_SMOKE_')) delete env[key];
  }
  delete env.BRIEFING_EXTERNAL_SERVER;
  delete env.BRIEFING_LOCAL_TOKEN;
  return env;
}

function getElectronPath() {
  let electron;
  try {
    electron = require('electron');
  } catch (err) {
    throw new Error(
      `无法定位 Electron 可执行文件（${err.message}）。请先在 desktop/ 执行 npm install，并确认 Electron 二进制已下载。`,
    );
  }
  if (typeof electron !== 'string' || !fs.existsSync(electron)) {
    throw new Error('Electron 可执行文件不存在，请重新安装 desktop/node_modules/electron。');
  }
  return electron;
}

function getFreePort() {
  return new Promise((resolve, reject) => {
    const server = net.createServer();
    server.once('error', reject);
    server.listen(0, '127.0.0.1', () => {
      const { port } = server.address();
      server.close(() => resolve(port));
    });
  });
}

function killTree(child) {
  if (!child || child.exitCode !== null) return;
  try {
    if (process.platform === 'win32') {
      spawnSync('taskkill', ['/pid', String(child.pid), '/T', '/F'], { stdio: 'ignore' });
    }
  } catch {
    /* ignore */
  }
  try {
    child.kill();
  } catch {
    /* ignore */
  }
}

function runElectron(label, env, timeoutMs) {
  return new Promise((resolve) => {
    const electron = getElectronPath();
    const child = spawn(electron, [DESKTOP_DIR], {
      cwd: DESKTOP_DIR,
      env,
      stdio: ['ignore', 'pipe', 'pipe'],
      windowsHide: false,
    });
    let stdout = '';
    let stderr = '';
    let timedOut = false;
    let settled = false;

    const timer = setTimeout(() => {
      timedOut = true;
      log(`${label} 超时（${timeoutMs}ms），正在结束 Electron 进程树…`);
      killTree(child);
    }, timeoutMs);

    child.stdout.on('data', (chunk) => {
      const text = chunk.toString('utf8');
      stdout += text;
      process.stdout.write(text);
    });
    child.stderr.on('data', (chunk) => {
      const text = chunk.toString('utf8');
      stderr += text;
      process.stderr.write(text);
    });
    child.once('error', (err) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolve({ code: -1, signal: null, timedOut, stdout, stderr: `${stderr}\n${err.message}` });
    });
    child.once('close', (code, signal) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolve({ code, signal, timedOut, stdout, stderr });
    });
  });
}

function readResult(resultFile) {
  try {
    return JSON.parse(fs.readFileSync(resultFile, 'utf8'));
  } catch {
    return null;
  }
}

function makeTempWorkspace(name) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), `briefing-smoke-${name}-`));
  const dataDir = path.join(dir, 'data');
  const resultFile = path.join(dir, 'result.json');
  fs.mkdirSync(dataDir, { recursive: true });
  return { dir, dataDir, resultFile };
}

function cleanupDir(dir) {
  try {
    fs.rmSync(dir, { recursive: true, force: true, maxRetries: 6, retryDelay: 200 });
  } catch {
    /* Windows 上偶尔有短暂句柄占用，保留临时目录即可 */
  }
}

function evaluateRun(label, run, result, debugPath) {
  if (result && Array.isArray(result.checks)) {
    for (const check of result.checks) log(`${label} · PASS：${check}`);
  }
  const passed = !run.timedOut && run.code === 0 && Boolean(result && result.ok === true);
  if (!passed) {
    if (run.timedOut) log(`${label} · FAIL：Electron 进程超时`);
    else if (run.code !== 0) log(`${label} · FAIL：Electron 退出码 ${run.code}${run.signal ? `（${run.signal}）` : ''}`);
    else log(`${label} · FAIL：退出码为 0 但未获得成功的 result.json`);
    if (result && result.error) {
      const firstLine = String(result.error).split('\n')[0];
      log(`${label} · 失败原因：${firstLine}`);
    }
  }
  return { passed, debugPath };
}

function verifyMockBackend(mock, options) {
  const failures = [];
  const { token, refreshedHeadline } = options;
  const requests = mock.requests;

  const withOrigin = requests.filter((r) => r.hasOrigin || r.origin !== undefined);
  if (withOrigin.length > 0) {
    failures.push(`存在携带 Origin 的请求：${JSON.stringify(withOrigin.map((r) => `${r.method} ${r.url}`))}`);
  }
  const withReferer = requests.filter((r) => r.headers && r.headers.referer !== undefined);
  if (withReferer.length > 0) {
    failures.push(`存在携带 Referer 的请求：${JSON.stringify(withReferer.map((r) => `${r.method} ${r.url}`))}`);
  }
  const badToken = requests.filter(
    (r) => r.url.startsWith('/api/') && r.url !== '/api/health' && r.token !== token,
  );
  if (badToken.length > 0) {
    failures.push(
      `受保护接口存在缺失/错误令牌：${JSON.stringify(badToken.map((r) => `${r.method} ${r.url}`))}`,
    );
  }
  if (requests.some((r) => r.url.includes(token))) {
    failures.push('令牌出现在请求 URL 中');
  }
  const healthRequests = requests.filter((r) => r.url === '/api/health');
  if (healthRequests.length === 0) failures.push('未观察到 /api/health 就绪探测');
  if (healthRequests.some((r) => r.hasToken)) failures.push('/api/health 不应携带令牌');

  const hasRequest = (predicate) => requests.some(predicate);
  const required = [
    ['GET /api/briefing/latest', (r) => r.method === 'GET' && r.url === '/api/briefing/latest'],
    ['POST /api/briefing/generate', (r) => r.method === 'POST' && r.url === '/api/briefing/generate'],
    ['GET /api/briefing/jobs/42', (r) => r.method === 'GET' && r.url === '/api/briefing/jobs/42'],
    ['GET /api/todos', (r) => r.method === 'GET' && r.url === '/api/todos'],
    ['POST /api/todos', (r) => r.method === 'POST' && r.url === '/api/todos'],
    ['PATCH /api/todos/:id', (r) => r.method === 'PATCH' && /^\/api\/todos\/\d+$/.test(r.url)],
    ['DELETE /api/todos/:id', (r) => r.method === 'DELETE' && /^\/api\/todos\/\d+$/.test(r.url)],
  ];
  for (const [name, predicate] of required) {
    if (!hasRequest(predicate)) failures.push(`未观察到接口调用：${name}`);
  }
  const generateCalls = requests.filter(
    (r) => r.method === 'POST' && r.url === '/api/briefing/generate',
  );
  if (generateCalls.length < 2) {
    failures.push(`预期至少 2 次 POST /generate（1 次 409 冲突 + 1 次成功受理），实际 ${generateCalls.length}`);
  }
  const conflictForced = requests.filter(
    (r) => r.method === 'POST' && r.url === '/__mock/force-conflict',
  );
  if (conflictForced.length === 0) failures.push('未观察到 409 冲突控制调用');

  if (!mock.latest || mock.latest.is_stale !== false) {
    failures.push('手动刷新后 latest.is_stale 应为 false');
  }
  if (!mock.latest || !mock.latest.last_attempt || mock.latest.last_attempt.status !== 'succeeded') {
    failures.push('手动刷新后 last_attempt 应为 succeeded');
  }
  if (!mock.latest || !mock.latest.briefing || mock.latest.briefing.headline !== refreshedHeadline) {
    failures.push('手动刷新后 mock.latest 应更新为新的 headline');
  }
  if (mock.todos.length !== 0) failures.push(`删除后 mock 待办应为空，实际 ${JSON.stringify(mock.todos)}`);

  return failures;
}

async function scenarioMockHappy() {
  const fixture = readFixture();
  const token = crypto.randomBytes(32).toString('hex');
  const refreshedHeadline = '冒烟测试：手动刷新后的简报';
  const mock = new MockBackend({ token, fixtureData: fixture, refreshedHeadline, initialTodos: [] });
  const port = await mock.listen(0);
  const ws = makeTempWorkspace('mock-happy');

  const env = cleanBaseEnv();
  Object.assign(env, {
    BRIEFING_SMOKE_TEST: '1',
    BRIEFING_KEEP_OPEN: '1',
    BRIEFING_EXTERNAL_SERVER: '1',
    BRIEFING_LOCAL_TOKEN: token,
    BRIEFING_PORT: String(port),
    BRIEFING_DATA_DIR: ws.dataDir,
    BRIEFING_SMOKE_RESULT_FILE: ws.resultFile,
    BRIEFING_SMOKE_SCENARIO: 'happy',
    BRIEFING_SMOKE_CONTROL_URL: mock.baseUrl,
    BRIEFING_SMOKE_SECRET: token,
    BRIEFING_SMOKE_EXPECT: JSON.stringify(expectedFromFixture(fixture)),
    BRIEFING_SMOKE_REFRESHED_HEADLINE: refreshedHeadline,
    BRIEFING_SMOKE_REQUIRE_REFRESH_SUCCESS: '1',
  });

  let run;
  let result;
  try {
    log(`mock/happy：启动 Electron（模拟后端 127.0.0.1:${port}）`);
    run = await runElectron('mock/happy', env, 120000);
    result = readResult(ws.resultFile);
    const evalResult = evaluateRun('mock/happy', run, result, ws.dir);
    const failures = verifyMockBackend(mock, { token, refreshedHeadline });
    for (const failure of failures) log(`mock/happy · 请求校验失败：${failure}`);
    const passed = evalResult.passed && failures.length === 0;
    log(`mock/happy 请求统计：共 ${mock.requests.length} 次，令牌校验/无 Origin 校验/接口覆盖校验${failures.length === 0 ? '通过' : '未通过'}`);
    return { name: 'mock/happy', ok: passed, skipped: false, workspace: ws.dir };
  } finally {
    await mock.close();
    // 成功后清理临时目录；失败时保留现场供排查
    const okNow = Boolean(run && result && result.ok && run.code === 0);
    if (okNow && mock.requests.length > 0) cleanupDir(ws.dir);
    else log(`mock/happy：保留临时目录 ${ws.dir}`);
  }
}

async function scenarioMockBackendDown() {
  const port = await getFreePort();
  const token = 'd'.repeat(64);
  const ws = makeTempWorkspace('mock-down');
  const env = cleanBaseEnv();
  Object.assign(env, {
    BRIEFING_SMOKE_TEST: '1',
    BRIEFING_KEEP_OPEN: '1',
    BRIEFING_EXTERNAL_SERVER: '1',
    BRIEFING_LOCAL_TOKEN: token,
    BRIEFING_PORT: String(port),
    BRIEFING_STARTUP_TIMEOUT_MS: '1200',
    BRIEFING_DATA_DIR: ws.dataDir,
    BRIEFING_SMOKE_RESULT_FILE: ws.resultFile,
    BRIEFING_SMOKE_SCENARIO: 'backend-down',
  });
  if (process.env.BRIEFING_SMOKE_SCREENSHOT_DIR) {
    env.BRIEFING_SMOKE_SCREENSHOT_DIR = process.env.BRIEFING_SMOKE_SCREENSHOT_DIR;
  }

  log(`mock/backend-down：启动 Electron（无后端监听 127.0.0.1:${port}）`);
  const run = await runElectron('mock/backend-down', env, 40000);
  const result = readResult(ws.resultFile);
  const evalResult = evaluateRun('mock/backend-down', run, result, ws.dir);
  if (evalResult.passed) cleanupDir(ws.dir);
  else log(`mock/backend-down：保留临时目录 ${ws.dir}`);
  return { name: 'mock/backend-down', ok: evalResult.passed, skipped: false, workspace: ws.dir };
}

async function scenarioMockStates() {
  const fixture = readFixture();
  const fixtures = loadLatestFixtures();
  const token = crypto.randomBytes(32).toString('hex');
  const mock = new MockBackend({ token, fixtureData: fixture, initialTodos: [] });
  const port = await mock.listen(0);
  const ws = makeTempWorkspace('mock-states');

  const env = cleanBaseEnv();
  Object.assign(env, {
    BRIEFING_SMOKE_TEST: '1',
    BRIEFING_KEEP_OPEN: '1',
    BRIEFING_EXTERNAL_SERVER: '1',
    BRIEFING_LOCAL_TOKEN: token,
    BRIEFING_PORT: String(port),
    BRIEFING_DATA_DIR: ws.dataDir,
    BRIEFING_SMOKE_RESULT_FILE: ws.resultFile,
    BRIEFING_SMOKE_SCENARIO: 'states',
    BRIEFING_SMOKE_CONTROL_URL: mock.baseUrl,
    BRIEFING_SMOKE_FIXTURES: JSON.stringify(fixtures),
  });
  if (process.env.BRIEFING_SMOKE_SCREENSHOT_DIR) {
    env.BRIEFING_SMOKE_SCREENSHOT_DIR = process.env.BRIEFING_SMOKE_SCREENSHOT_DIR;
  }

  let run;
  let result;
  let passed = false;
  try {
    log(`mock/states：启动 Electron（模拟后端 127.0.0.1:${port}，依次切换契约 fixture）`);
    run = await runElectron('mock/states', env, 150000);
    result = readResult(ws.resultFile);
    const evalResult = evaluateRun('mock/states', run, result, ws.dir);
    const failures = [];
    if (mock.requests.some((r) => r.hasOrigin || r.origin !== undefined)) {
      failures.push('存在携带 Origin 的请求');
    }
    if (mock.requests.some((r) => r.url.startsWith('/api/') && r.url !== '/api/health' && r.token !== token)) {
      failures.push('存在缺失/错误令牌的受保护请求');
    }
    for (const failure of failures) log(`mock/states · 请求校验失败：${failure}`);
    passed = evalResult.passed && failures.length === 0;
    return { name: 'mock/states', ok: passed, skipped: false, workspace: ws.dir };
  } finally {
    await mock.close();
    if (passed) cleanupDir(ws.dir);
    else log(`mock/states：保留临时目录 ${ws.dir}`);
  }
}

async function scenarioReal() {
  const jar = process.env.BRIEFING_SERVER_JAR
    ? path.resolve(process.env.BRIEFING_SERVER_JAR)
    : DEFAULT_JAR;
  if (!fs.existsSync(jar)) {
    log(`SMOKE_SKIPPED: 未找到后端 jar（${jar}）。`);
    log('请先在 server/ 构建 briefing-server-0.1.0.jar 后运行 npm run test:smoke；');
    log('如需先验证桌面端，可运行 npm run test:smoke:mock（不需要 Java 后端）。');
    return { name: 'real/happy', ok: process.env.BRIEFING_SMOKE_STRICT !== '1', skipped: true, exitCode: process.env.BRIEFING_SMOKE_STRICT === '1' ? 2 : 0 };
  }

  const fixture = readFixture();
  const port = await getFreePort();
  const ws = makeTempWorkspace('real');
  const env = cleanBaseEnv();
  delete env.BRIEFING_EXTERNAL_SERVER;
  delete env.BRIEFING_LOCAL_TOKEN;
  delete env.BRIEFING_FIXTURES_DIR;
  Object.assign(env, {
    BRIEFING_SMOKE_TEST: '1',
    BRIEFING_KEEP_OPEN: '1',
    BRIEFING_SERVER_JAR: jar,
    BRIEFING_PORT: String(port),
    BRIEFING_DATA_DIR: ws.dataDir,
    BRIEFING_FIXTURES_DIR: path.join(REPO_ROOT, 'data', 'fixtures'),
    BRIEFING_STARTUP_TIMEOUT_MS: '45000',
    BRIEFING_SMOKE_RESULT_FILE: ws.resultFile,
    BRIEFING_SMOKE_SCENARIO: 'happy',
    BRIEFING_SMOKE_EXPECT: JSON.stringify(expectedFromFixture(fixture)),
    BRIEFING_SMOKE_LENIENT_INITIAL: '1',
    BRIEFING_SMOKE_REQUIRE_REFRESH_SUCCESS:
      process.env.BRIEFING_SMOKE_ALLOW_REFRESH_FAILURE === '1' ? '0' : '1',
  });

  log(`real/happy：启动 Electron 并托管 Java 后端（jar=${jar}，端口=${port}，数据目录=${ws.dataDir}）`);
  const run = await runElectron('real/happy', env, 240000);
  const result = readResult(ws.resultFile);
  const evalResult = evaluateRun('real/happy', run, result, ws.dir);
  if (evalResult.passed) cleanupDir(ws.dir);
  else log(`real/happy：保留临时目录 ${ws.dir}（含 result.json / 失败截图 / server.log）`);
  return { name: 'real/happy', ok: evalResult.passed, skipped: false, workspace: ws.dir };
}

async function main() {
  const results = [];
  if (mockFlag) {
    const which = scenarioArg || 'all';
    if (which === 'all' || which === 'happy') results.push(await scenarioMockHappy());
    if (which === 'all' || which === 'states') results.push(await scenarioMockStates());
    if (which === 'all' || which === 'backend-down') results.push(await scenarioMockBackendDown());
    if (results.length === 0) throw new Error(`未知场景：${scenarioArg}（可选 happy / states / backend-down）`);
  } else {
    results.push(await scenarioReal());
  }

  log('========== 冒烟测试汇总 ==========');
  for (const item of results) {
    log(`${item.name}: ${item.skipped ? 'SMOKE_SKIPPED' : item.ok ? 'SMOKE_PASSED' : 'SMOKE_FAILED'}`);
  }
  if (results.some((item) => !item.ok)) process.exit(1);
  if (results.some((item) => item.skipped && item.exitCode)) process.exit(item.exitCode);
  process.exit(0);
}

main().catch((err) => {
  console.error('[run-smoke] 致命错误：', err);
  process.exit(1);
});
