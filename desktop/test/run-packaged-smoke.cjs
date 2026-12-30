'use strict';

/**
 * 打包产物（dist/win-unpacked）端到端冒烟。
 *
 * 场景：
 * 1. happy：以 BRIEFING_SMOKE_TEST=1 启动打包后的 AI-Briefing.exe（临时数据目录 + 随机端口），
 *    由内置 smoke-hook 驱动界面/待办/刷新，并断言实际启动的是 bundled JRE + server jar + fixtures + prompts；
 *    结束后检查临时目录中的 data.db（SQLite 表）、logs/server.log 与无残留 Java/Electron 进程。
 * 2. packaged-env：以 BRIEFING_OFFLINE=false 启动，断言传给 Java 子进程的
 *    BRIEFING_OFFLINE=false 且 BRIEFING_LLM_PROMPT_PATH 指向打包内置 prompts/morning.txt，然后立即退出。
 *
 * 用法（desktop/）：npm run test:smoke:packaged
 */

const fs = require('node:fs');
const net = require('node:net');
const os = require('node:os');
const path = require('node:path');
const { spawn, spawnSync } = require('node:child_process');

const DESKTOP_DIR = path.resolve(__dirname, '..');
const REPO_ROOT = path.resolve(DESKTOP_DIR, '..');
const FIXTURE_PATH = path.join(REPO_ROOT, 'data', 'fixtures', 'briefing-latest.json');
const UNPACKED_DIR = process.env.BRIEFING_PACKAGED_DIR
  ? path.resolve(process.env.BRIEFING_PACKAGED_DIR)
  : path.join(DESKTOP_DIR, 'dist', 'win-unpacked');
const EXE_PATH = path.join(UNPACKED_DIR, 'AI-Briefing.exe');

function log(message) {
  process.stdout.write(`[packaged-smoke] ${message}\n`);
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

function readFixture() {
  const envelope = JSON.parse(fs.readFileSync(FIXTURE_PATH, 'utf8'));
  return envelope.data;
}

function expectedFromFixture(fixture) {
  return {
    headline: fixture.briefing.headline,
    firstNewsTitle: fixture.briefing.news[0].title,
    tempText: `${fixture.briefing.weather.temp}°`,
    aqiText: String(fixture.briefing.weather.aqi),
  };
}

function cleanEnv() {
  // 隔离宿主环境中的所有 BRIEFING_* 变量（日志目录、调度器、LLM、采集器、离线开关、外部服务等），
  // 只保留测试随后显式设置的值；同时移除 Electron 运行模式与 DeepSeek 备用密钥，避免污染测试或泄露凭据。
  const env = {};
  for (const [key, value] of Object.entries(process.env)) {
    if (key.startsWith('BRIEFING_')) continue;
    if (key === 'ELECTRON_RUN_AS_NODE') continue;
    if (key === 'DEEPSEEK_API_KEY') continue;
    env[key] = value;
  }
  return env;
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

function readResult(resultFile) {
  try {
    return JSON.parse(fs.readFileSync(resultFile, 'utf8'));
  } catch {
    return null;
  }
}

function runPackaged(label, env, timeoutMs) {
  return new Promise((resolve) => {
    const child = spawn(EXE_PATH, [], {
      cwd: UNPACKED_DIR,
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
      log(`${label} 超时（${timeoutMs}ms），正在结束打包应用进程树…`);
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
    const pid = child.pid;
    child.once('error', (err) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolve({ code: -1, signal: null, timedOut, stdout, stderr: `${stderr}\n${err.message}`, pid });
    });
    child.once('close', (code, signal) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolve({ code, signal, timedOut, stdout, stderr, pid });
    });
  });
}

function evaluateResult(label, run, result) {
  if (result && Array.isArray(result.checks)) {
    for (const check of result.checks) log(`${label} · PASS：${check}`);
  }
  const passed = !run.timedOut && run.code === 0 && Boolean(result && result.ok === true);
  if (!passed) {
    if (run.timedOut) log(`${label} · FAIL：打包应用超时`);
    else if (run.code !== 0) log(`${label} · FAIL：退出码 ${run.code}${run.signal ? `（${run.signal}）` : ''}`);
    else log(`${label} · FAIL：退出码为 0 但未获得成功 result.json`);
    if (result && result.error) {
      log(`${label} · 失败原因：${String(result.error).split('\n')[0]}`);
    }
  }
  return passed;
}

function queryCandidateProcesses() {
  const ps = [
    "$ErrorActionPreference = 'SilentlyContinue'",
    "Get-CimInstance Win32_Process -Filter \"Name='AI-Briefing.exe' OR Name='java.exe' OR Name='electron.exe'\" |",
    '  Select-Object ProcessId,ParentProcessId,Name,CommandLine | ConvertTo-Json -Compress',
  ].join('\n');
  const res = spawnSync('powershell.exe', ['-NoProfile', '-NonInteractive', '-Command', ps], {
    encoding: 'utf8',
  });
  if (res.status !== 0) {
    return { error: (res.stderr || res.stdout || 'powershell query failed').trim(), list: [] };
  }
  const text = (res.stdout || '').trim();
  if (!text) return { error: null, list: [] };
  try {
    const parsed = JSON.parse(text);
    return { error: null, list: Array.isArray(parsed) ? parsed : [parsed] };
  } catch (err) {
    return { error: `无法解析进程列表：${err.message}`, list: [] };
  }
}

/**
 * 只检查本次冒烟启动的打包应用（rootPid）及其后代进程，避免把同时运行的其它
 * AI-Briefing 实例（例如用户/其它测试打开的 dist\win-unpacked\AI-Briefing.exe）误判为残留。
 */
function findResidualProcesses(rootPid) {
  const snapshot = queryCandidateProcesses();
  if (snapshot.error) return { error: snapshot.error, list: [] };
  if (!Number.isInteger(rootPid) || rootPid <= 0) return { error: null, list: [] };
  const descendants = new Set([rootPid]);
  let changed = true;
  while (changed) {
    changed = false;
    for (const proc of snapshot.list) {
      if (!descendants.has(proc.ProcessId) && descendants.has(proc.ParentProcessId)) {
        descendants.add(proc.ProcessId);
        changed = true;
      }
    }
  }
  return { error: null, list: snapshot.list.filter((proc) => descendants.has(proc.ProcessId)) };
}

async function waitForNoResidualProcesses(label, rootPid) {
  let last = { error: null, list: [] };
  for (let attempt = 0; attempt < 8; attempt += 1) {
    last = findResidualProcesses(rootPid);
    if (last.error) return { ok: false, message: `残留进程检查失败：${last.error}`, list: [] };
    if (last.list.length === 0) return { ok: true, message: '无残留 Java/Electron 进程（仅检查本次启动的进程树）', list: [] };
    await sleep(400);
  }
  return {
    ok: false,
    message: `${label} 退出后仍有残留进程：${last.list
      .map((p) => `${p.Name}#${p.ProcessId}(parent=${p.ParentProcessId})`)
      .join(', ')}`,
    list: last.list,
  };
}

function inspectDatabase(dbPath) {
  if (!fs.existsSync(dbPath)) return { ok: false, message: `data.db 不存在：${dbPath}` };
  const size = fs.statSync(dbPath).size;
  const buffer = fs.readFileSync(dbPath);
  const headerOk = buffer.subarray(0, 16).toString('latin1') === 'SQLite format 3\u0000';
  if (!headerOk) return { ok: false, message: `data.db 不是有效的 SQLite 文件（${size} 字节）` };
  let tables = [];
  let sqliteError = null;
  try {
    // Node 24 内置 node:sqlite（只读检查表结构）
    const { DatabaseSync } = require('node:sqlite');
    const db = new DatabaseSync(dbPath, { readOnly: true });
    try {
      tables = db
        .prepare("SELECT name FROM sqlite_master WHERE type='table' ORDER BY name")
        .all()
        .map((row) => row.name);
    } finally {
      db.close();
    }
  } catch (err) {
    sqliteError = err.message;
  }
  return { ok: true, message: `data.db ${size} 字节，SQLite 头有效`, tables, sqliteError };
}

function cleanupDir(dir) {
  try {
    fs.rmSync(dir, { recursive: true, force: true, maxRetries: 6, retryDelay: 200 });
  } catch {
    /* Windows 上可能有短暂句柄占用，保留临时目录即可 */
  }
}

function verifyBundledLayout() {
  const required = [
    'AI-Briefing.exe',
    'resources/app.asar',
    'resources/server/briefing-server-0.1.0.jar',
    'resources/data/fixtures/briefing-latest.json',
    'resources/prompts/morning.txt',
    'resources/jre/bin/java.exe',
  ];
  const missing = required.filter((rel) => !fs.existsSync(path.join(UNPACKED_DIR, rel)));
  if (missing.length > 0) {
    return `打包产物缺少文件：${missing.join(', ')}（目录：${UNPACKED_DIR}）。请先运行 npm run package:win 或 npm run package:dir。`;
  }
  return null;
}

async function scenarioHappy() {
  const fixture = readFixture();
  const port = await getFreePort();
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'briefing-packaged-happy-'));
  const dataDir = path.join(dir, 'data');
  const resultFile = path.join(dir, 'result.json');
  fs.mkdirSync(dataDir, { recursive: true });

  const env = cleanEnv();
  Object.assign(env, {
    BRIEFING_SMOKE_TEST: '1',
    BRIEFING_KEEP_OPEN: '1',
    // 关闭调度器：避免补跑/定点任务引入时间依赖或额外后台生成。
    BRIEFING_SCHEDULER_ENABLED: 'false',
    BRIEFING_DATA_DIR: dataDir,
    BRIEFING_PORT: String(port),
    BRIEFING_STARTUP_TIMEOUT_MS: '60000',
    BRIEFING_SMOKE_RESULT_FILE: resultFile,
    BRIEFING_SMOKE_SCENARIO: 'happy',
    BRIEFING_SMOKE_EXPECT: JSON.stringify(expectedFromFixture(fixture)),
    BRIEFING_SMOKE_LENIENT_INITIAL: '1',
    BRIEFING_SMOKE_REQUIRE_REFRESH_SUCCESS: '1',
    BRIEFING_SMOKE_EXPECT_PACKAGED: '1',
  });

  log(`packaged/happy：启动 ${EXE_PATH}（临时数据目录，随机端口 ${port}，默认离线）`);
  const run = await runPackaged('packaged/happy', env, 240000);
  const result = readResult(resultFile);
  let passed = evaluateResult('packaged/happy', run, result);

  const failures = [];
  const residual = await waitForNoResidualProcesses('packaged/happy', run.pid);
  if (!residual.ok) failures.push(residual.message);
  else log(`packaged/happy · PASS：${residual.message}`);

  const dbInfo = inspectDatabase(path.join(dataDir, 'data.db'));
  if (!dbInfo.ok) {
    failures.push(dbInfo.message);
  } else {
    log(`packaged/happy · data.db：${dbInfo.message}；表：${(dbInfo.tables || []).join(', ') || '(未读取)'}`);
    if (dbInfo.sqliteError) {
      log(`packaged/happy · 提示：node:sqlite 不可用（${dbInfo.sqliteError}），仅完成 SQLite 文件头检查`);
    } else {
      for (const table of ['briefings', 'briefing_versions', 'generation_jobs', 'todos']) {
        if (!dbInfo.tables.includes(table)) failures.push(`data.db 缺少表 ${table}`);
      }
      if (!failures.some((f) => f.startsWith('data.db 缺少表'))) {
        log('packaged/happy · PASS：data.db 含 briefings/briefing_versions/generation_jobs/todos 表');
      }
    }
  }

  const serverLogPath = path.join(dataDir, 'logs', 'server.log');
  if (!fs.existsSync(serverLogPath)) {
    failures.push(`server.log 不存在：${serverLogPath}`);
  } else {
    const logText = fs.readFileSync(serverLogPath, 'utf8');
    if (logText.trim().length === 0) {
      failures.push('server.log 为空（未捕获到 Java 子进程输出）');
    } else if (/restricted method|native-access/i.test(logText)) {
      failures.push('server.log 含未过滤的 JVM restricted/native-access 警告');
    } else if (!/Tomcat started on port|Started BriefingServerApplication|briefing-server/i.test(logText)) {
      failures.push('server.log 未见 Spring Boot 启动日志');
    } else {
      log(`packaged/happy · PASS：logs/server.log 已生成并包含 Spring Boot 启动日志（${logText.length} 字符）`);
    }
    const jsonl = fs.readdirSync(path.join(dataDir, 'logs')).filter((name) => name.endsWith('.jsonl'));
    if (jsonl.length === 0) failures.push('logs/ 下未生成运行记录 run-*.jsonl');
    else log(`packaged/happy · PASS：日志目录包含运行记录 ${jsonl.join(', ')}`);
  }

  for (const failure of failures) log(`packaged/happy · FAIL：${failure}`);
  passed = passed && failures.length === 0;
  if (passed) cleanupDir(dir);
  else log(`packaged/happy：保留临时目录 ${dir}`);
  return { name: 'packaged/happy', ok: passed, dir };
}

async function scenarioOfflineEnv() {
  const port = await getFreePort();
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'briefing-packaged-env-'));
  const dataDir = path.join(dir, 'data');
  const resultFile = path.join(dir, 'result.json');
  fs.mkdirSync(dataDir, { recursive: true });

  const env = cleanEnv();
  Object.assign(env, {
    BRIEFING_SMOKE_TEST: '1',
    BRIEFING_KEEP_OPEN: '1',
    BRIEFING_OFFLINE: 'false',
    // 显式关闭调度器：避免退出前启动补跑触发默认外网采集/LLM。
    BRIEFING_SCHEDULER_ENABLED: 'false',
    BRIEFING_DATA_DIR: dataDir,
    BRIEFING_PORT: String(port),
    BRIEFING_STARTUP_TIMEOUT_MS: '30000',
    BRIEFING_SMOKE_RESULT_FILE: resultFile,
    BRIEFING_SMOKE_SCENARIO: 'packaged-env',
    BRIEFING_SMOKE_EXPECT_PACKAGED: '1',
  });

  log(`packaged/env-check：启动 ${EXE_PATH}（BRIEFING_OFFLINE=false，仅校验子进程启动环境）`);
  const run = await runPackaged('packaged/env-check', env, 60000);
  const result = readResult(resultFile);
  let passed = evaluateResult('packaged/env-check', run, result);
  const failures = [];
  const residual = await waitForNoResidualProcesses('packaged/env-check', run.pid);
  if (!residual.ok) failures.push(residual.message);
  else log(`packaged/env-check · PASS：${residual.message}`);
  for (const failure of failures) log(`packaged/env-check · FAIL：${failure}`);
  passed = passed && failures.length === 0;
  if (passed) cleanupDir(dir);
  else log(`packaged/env-check：保留临时目录 ${dir}`);
  return { name: 'packaged/env-check', ok: passed, dir };
}

async function scenarioRelativePrompt() {
  const port = await getFreePort();
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'briefing-packaged-prompt-'));
  const dataDir = path.join(dir, 'data');
  const resultFile = path.join(dir, 'result.json');
  fs.mkdirSync(dataDir, { recursive: true });
  // 相对路径：打包 exe 的 cwd 为 UNPACKED_DIR；主进程 runtime-paths 会解析为绝对路径，
  // BackendManager 必须直接使用该绝对路径（不能按 Java 子进程 cwd=resources 再次解析）。
  const relativePrompt = path.join('relative', 'prompts', 'morning.txt');
  const expectedAbsolute = path.resolve(UNPACKED_DIR, relativePrompt);

  const env = cleanEnv();
  Object.assign(env, {
    BRIEFING_SMOKE_TEST: '1',
    BRIEFING_KEEP_OPEN: '1',
    BRIEFING_OFFLINE: 'false',
    BRIEFING_SCHEDULER_ENABLED: 'false',
    BRIEFING_LLM_PROMPT_PATH: relativePrompt,
    BRIEFING_DATA_DIR: dataDir,
    BRIEFING_PORT: String(port),
    BRIEFING_STARTUP_TIMEOUT_MS: '30000',
    BRIEFING_SMOKE_RESULT_FILE: resultFile,
    BRIEFING_SMOKE_SCENARIO: 'packaged-prompt',
    BRIEFING_SMOKE_EXPECT_PACKAGED: '1',
  });

  log(
    `packaged/prompt-path：启动 ${EXE_PATH}（相对 BRIEFING_LLM_PROMPT_PATH=${relativePrompt}，期望绝对路径 ${expectedAbsolute}）`,
  );
  const run = await runPackaged('packaged/prompt-path', env, 60000);
  const result = readResult(resultFile);
  let passed = evaluateResult('packaged/prompt-path', run, result);
  const failures = [];
  const residual = await waitForNoResidualProcesses('packaged/prompt-path', run.pid);
  if (!residual.ok) failures.push(residual.message);
  else log(`packaged/prompt-path · PASS：${residual.message}`);
  for (const failure of failures) log(`packaged/prompt-path · FAIL：${failure}`);
  passed = passed && failures.length === 0;
  if (passed) cleanupDir(dir);
  else log(`packaged/prompt-path：保留临时目录 ${dir}`);
  return { name: 'packaged/prompt-path', ok: passed, dir };
}

async function main() {
  log(`打包目录：${UNPACKED_DIR}`);
  const layoutError = verifyBundledLayout();
  if (layoutError) {
    log(layoutError);
    process.exit(1);
  }
  log('PASS：打包产物包含 exe、app.asar、bundled server jar、fixtures、prompt 与 JRE');

  const results = [];
  results.push(await scenarioHappy());
  results.push(await scenarioOfflineEnv());
  results.push(await scenarioRelativePrompt());

  log('========== 打包冒烟汇总 ==========');
  for (const item of results) log(`${item.name}: ${item.ok ? 'SMOKE_PASSED' : 'SMOKE_FAILED'}`);
  process.exit(results.every((item) => item.ok) ? 0 : 1);
}

main().catch((err) => {
  console.error('[packaged-smoke] 致命错误：', err);
  process.exit(1);
});
