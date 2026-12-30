import test from 'node:test';
import assert from 'node:assert/strict';
import path from 'node:path';
import os from 'node:os';
import http from 'node:http';
import net from 'node:net';
import { EventEmitter } from 'node:events';
import { PassThrough } from 'node:stream';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const {
  BackendManager,
  TOKEN_RE,
  defaultCheckPort,
  defaultHealthCheck,
  isOfflineMode,
  portBusyMessage,
  sanitizeLogLine,
  stderrIndicatesPortConflict,
} = require('../lib/backend-manager.js');

const JAR = path.join('C:', 'repo', 'server', 'target', 'briefing-server-0.1.0.jar');
const DATA_DIR = path.join(os.tmpdir(), 'briefing-manager-test');
const FIXTURES_DIR = path.join('C:', 'repo', 'data', 'fixtures');
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

class FakeChild extends EventEmitter {
  constructor(options = {}) {
    super();
    this.pid = 4321;
    this.exitCode = null;
    this.signalCode = null;
    this.killed = false;
    this.killCalls = [];
    this.stdout = options.stdout || null;
    this.stderr = options.stderr || null;
  }

  kill(signal) {
    this.killCalls.push(signal || 'SIGTERM');
    this.killed = true;
    this.exitCode = 0;
    queueMicrotask(() => this.emit('exit', 0, null));
    return true;
  }

  exitNow(code, signal) {
    this.exitCode = code;
    this.signalCode = signal || null;
    this.emit('exit', code, signal || null);
  }
}

function createCaptureStream() {
  return {
    chunks: [],
    ended: false,
    destroyed: false,
    path: null,
    options: null,
    errorHandler: null,
    on(event, handler) {
      if (event === 'error') this.errorHandler = handler;
      return this;
    },
    write(chunk) {
      this.chunks.push(typeof chunk === 'string' ? chunk : Buffer.from(chunk).toString('utf8'));
      return true;
    },
    end() {
      this.ended = true;
    },
    destroy() {
      this.destroyed = true;
    },
    text() {
      return this.chunks.join('');
    },
  };
}

function startHttpServer(handler) {
  return new Promise((resolve) => {
    const requests = [];
    const server = http.createServer((req, res) => {
      const chunks = [];
      req.on('data', (chunk) => chunks.push(chunk));
      req.on('end', () => {
        const entry = { method: req.method, url: req.url, headers: req.headers };
        requests.push(entry);
        handler(req, res, entry);
      });
    });
    server.listen(0, '127.0.0.1', () => {
      resolve({
        port: server.address().port,
        requests,
        close: () =>
          new Promise((done) => {
            if (typeof server.closeAllConnections === 'function') server.closeAllConnections();
            server.close(() => done());
          }),
      });
    });
  });
}

function sendEnvelope(res, status, data) {
  const payload = JSON.stringify({ schema_version: 1, data, error: null });
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' });
  res.end(payload);
}

function sendError(res, status, code, message) {
  const payload = JSON.stringify({ schema_version: 1, data: null, error: { code, message } });
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' });
  res.end(payload);
}

function createHarness(overrides = {}) {
  const spawnCalls = [];
  const children = [];
  const existingPaths = new Set([JAR]);
  const checkPortCalls = [];
  const healthCalls = [];
  let tokenByte = 0xab;

  const harness = {
    spawnCalls,
    children,
    existingPaths,
    checkPortCalls,
    healthCalls,
    setTokenByte(value) {
      tokenByte = value;
    },
    spawn(cmd, args, opts) {
      spawnCalls.push({ cmd, args, opts });
      const child = new FakeChild();
      children.push(child);
      return child;
    },
    fs: {
      existsSync: (p) => existingPaths.has(p),
      mkdirSync: () => {},
    },
  };

  harness.manager = new BackendManager({
    port: 19001,
    dataDir: DATA_DIR,
    fixturesDir: FIXTURES_DIR,
    serverJar: JAR,
    offline: true,
    javaPath: 'java',
    cwd: path.join('C:', 'repo'),
    randomBytes: (n) => {
      assert.equal(n, 32);
      return Buffer.alloc(n, tokenByte);
    },
    spawn: harness.spawn,
    fs: harness.fs,
    // 单测默认不依赖真实端口与真实网络；需要默认实现时显式传 undefined 覆盖。
    checkPort: async (port) => {
      checkPortCalls.push(port);
      return { available: true };
    },
    healthCheck: async (port, timeoutMs, token) => {
      healthCalls.push({ port, timeoutMs, token });
      return true;
    },
    startupTimeoutMs: 500,
    pollIntervalMs: 5,
    healthTimeoutMs: 100,
    ...overrides,
  });
  return harness;
}

test('backend-manager: 托管模式生成 64 位 hex 令牌并按契约启动 Java 子进程', async () => {
  const h = createHarness();
  const statuses = [];
  h.manager.on('status', (status) => statuses.push(status));

  const result = await h.manager.start();
  const expectedToken = 'ab'.repeat(32);

  assert.equal(result.state, 'ready');
  assert.equal(h.manager.status.state, 'ready');
  assert.equal(h.manager.getPort(), 19001);
  assert.equal(h.manager.getToken(), expectedToken);
  assert.match(h.manager.getToken(), TOKEN_RE);
  assert.equal(h.manager.getToken().length, 64);
  assert.equal(h.manager.getToken(), h.manager.getToken().toLowerCase());

  assert.deepEqual(h.checkPortCalls, [19001]);
  assert.equal(h.spawnCalls.length, 1);
  const call = h.spawnCalls[0];
  assert.equal(call.cmd, 'java');
  assert.deepEqual(call.args, ['-jar', JAR]);
  assert.equal(call.opts.cwd, path.join('C:', 'repo'));
  assert.equal(call.opts.windowsHide, true);
  assert.deepEqual(call.opts.stdio, ['ignore', 'pipe', 'pipe']);

  const env = call.opts.env;
  assert.equal(env.BRIEFING_LOCAL_TOKEN, expectedToken);
  assert.equal(env.BRIEFING_DATA_DIR, DATA_DIR);
  assert.equal(env.BRIEFING_FIXTURES_DIR, FIXTURES_DIR);
  assert.equal(env.BRIEFING_PORT, '19001');
  assert.equal(env.BRIEFING_OFFLINE, 'true');
  // 继承父进程环境（例如 PATH；Windows 下键名可能是 Path）
  assert.equal(env.Path ?? env.PATH, process.env.Path ?? process.env.PATH);

  assert.ok(h.healthCalls.length >= 1);
  assert.equal(h.healthCalls[0].port, 19001);
  assert.equal(h.healthCalls[0].token, expectedToken);

  // 状态事件顺序与 seq 单调递增
  const states = statuses.map((s) => s.state);
  assert.deepEqual(states, ['starting', 'ready']);
  assert.ok(statuses[1].seq > statuses[0].seq);

  // 状态快照与事件绝不泄露令牌或端口
  for (const snapshot of [h.manager.status, ...statuses]) {
    assert.deepEqual(Object.keys(snapshot).sort(), ['message', 'seq', 'state']);
    assert.equal(JSON.stringify(snapshot).includes(expectedToken), false);
  }

  // 重复 start 不会重复启动
  const again = await h.manager.start();
  assert.equal(again.state, 'ready');
  assert.equal(h.spawnCalls.length, 1);

  // stop 结束子进程并清除令牌
  await h.manager.stop();
  assert.equal(h.manager.status.state, 'stopped');
  assert.equal(h.manager.getToken(), null);
  assert.equal(h.children[0].killed, true);
  // 再次 stop 幂等
  await h.manager.stop();
  assert.equal(h.manager.status.state, 'stopped');
});

test('backend-manager: 真实 crypto 生成的令牌是随机的 64 位小写 hex', async () => {
  const spawn = () => new FakeChild();
  const fs = { existsSync: () => true, mkdirSync: () => {} };
  const base = {
    port: 19002,
    dataDir: DATA_DIR,
    fixturesDir: FIXTURES_DIR,
    serverJar: JAR,
    spawn,
    fs,
    checkPort: async () => ({ available: true }),
    healthCheck: async () => true,
    startupTimeoutMs: 200,
    pollIntervalMs: 5,
  };
  const first = new BackendManager(base);
  const second = new BackendManager(base);
  await first.start();
  await second.start();
  const tokenA = first.getToken();
  const tokenB = second.getToken();
  assert.match(tokenA, TOKEN_RE);
  assert.match(tokenB, TOKEN_RE);
  assert.notEqual(tokenA, tokenB);
  await first.stop();
  await second.stop();
});

test('backend-manager: 外部模式不启动子进程、不做端口预检，令牌必须来自环境且格式合法', async () => {
  const token = 'c'.repeat(64);
  const h = createHarness({ external: true, externalToken: token, port: 18080 });
  const result = await h.manager.start();
  assert.equal(result.state, 'ready');
  assert.equal(h.spawnCalls.length, 0);
  assert.equal(h.checkPortCalls.length, 0);
  assert.equal(h.manager.getToken(), token);
  assert.equal(h.manager.getPort(), 18080);
  assert.equal(h.healthCalls.length, 1);
  assert.equal(h.healthCalls[0].token, token);

  // 即使真实端口被占用，外部模式也不做端口预检
  let precheckCalls = 0;
  const noPrecheck = createHarness({
    external: true,
    externalToken: token,
    checkPort: async () => {
      precheckCalls += 1;
      return { available: false };
    },
  });
  const noPrecheckResult = await noPrecheck.manager.start();
  assert.equal(noPrecheckResult.state, 'ready');
  assert.equal(precheckCalls, 0);

  for (const badToken of [null, undefined, '', 'XYZ', 'c'.repeat(63), 'C'.repeat(64), 'g'.repeat(64)]) {
    const bad = createHarness({ external: true, externalToken: badToken });
    const status = await bad.manager.start();
    assert.equal(status.state, 'failed', `token=${String(badToken)} 应失败`);
    assert.match(status.message, /BRIEFING_LOCAL_TOKEN/);
    assert.equal(bad.spawnCalls.length, 0);
    assert.equal(bad.checkPortCalls.length, 0);
    assert.equal(bad.healthCalls.length, 0);
  }
});

test('backend-manager: jar 不存在时快速失败并给出明确原因（不检查端口）', async () => {
  const h = createHarness();
  h.existingPaths.delete(JAR);
  const result = await h.manager.start();
  assert.equal(result.state, 'failed');
  assert.match(result.message, /未找到后端程序/);
  assert.ok(result.message.includes(JAR));
  assert.equal(h.checkPortCalls.length, 0);
  assert.equal(h.spawnCalls.length, 0);
  assert.equal(h.healthCalls.length, 0);
  // 失败前仍不泄露令牌
  assert.equal(result.message.includes(h.manager.getToken() || 'ab'.repeat(32)), false);
});

test('backend-manager: 托管模式端口被占用时不 spawn 并给出可操作提示', async () => {
  const expectedMessage =
    '端口 18080 已被占用，请关闭占用该端口的程序，或通过 BRIEFING_PORT 换一个端口';

  for (const checkResult of [{ available: false, code: 'EADDRINUSE' }, { available: false }, null]) {
    const calls = [];
    const h = createHarness({
      port: 18080,
      checkPort: async (port) => {
        calls.push(port);
        return checkResult;
      },
    });
    const result = await h.manager.start();
    assert.equal(result.state, 'failed');
    assert.equal(result.message, expectedMessage);
    assert.deepEqual(calls, [18080]);
    assert.equal(h.spawnCalls.length, 0);
    assert.equal(h.healthCalls.length, 0);
    assert.equal(h.manager.status.state, 'failed');
    assert.equal(JSON.stringify(result).includes(h.manager.getToken() || 'ab'.repeat(32)), false);
  }

  // 预检自身抛错同样按端口不可用处理，不 spawn
  const throwing = createHarness({
    checkPort: async () => {
      throw new Error('net error');
    },
  });
  const thrown = await throwing.manager.start();
  assert.equal(thrown.state, 'failed');
  assert.equal(thrown.message, portBusyMessage(19001));
  assert.equal(throwing.spawnCalls.length, 0);
});

test('backend-manager: 健康检查超时进入 failed 并结束子进程', async () => {
  const h = createHarness({
    startupTimeoutMs: 70,
    pollIntervalMs: 10,
    healthCheck: async () => false,
  });
  const started = Date.now();
  const result = await h.manager.start();
  assert.equal(result.state, 'failed');
  assert.match(result.message, /本地服务启动超时/);
  assert.ok(Date.now() - started < 1000);
  assert.equal(h.children.length, 1);
  await sleep(10);
  assert.equal(h.children[0].killed, true);
});

test('backend-manager: 子进程在启动阶段退出 → failed（退出码）', async () => {
  const h = createHarness({
    spawn: (cmd, args, opts) => {
      h.spawnCalls.push({ cmd, args, opts });
      const child = new FakeChild();
      h.children.push(child);
      queueMicrotask(() => child.exitNow(1, null));
      return child;
    },
    healthCheck: async () => false,
  });
  const result = await h.manager.start();
  assert.equal(result.state, 'failed');
  assert.match(result.message, /后端进程启动失败（退出码 1）/);
  assert.equal(h.manager.pid, null);
});

test('backend-manager: stderr 中的端口占用错误映射为可读提示（不显示原始退出码）', async () => {
  const h = createHarness({
    startupTimeoutMs: 500,
    pollIntervalMs: 5,
    healthCheck: async () => false,
    spawn: (cmd, args, opts) => {
      h.spawnCalls.push({ cmd, args, opts });
      const child = new FakeChild({ stdout: new PassThrough(), stderr: new PassThrough() });
      h.children.push(child);
      queueMicrotask(() => {
        child.stderr.write('Web server failed to start. Port 19001 was already in use.\n');
        setTimeout(() => child.exitNow(1, null), 15);
      });
      return child;
    },
  });
  const result = await h.manager.start();
  assert.equal(result.state, 'failed');
  assert.equal(result.message, portBusyMessage(19001));
  assert.match(result.message, /端口 19001 已被占用/);
  assert.match(result.message, /BRIEFING_PORT/);
  assert.equal(result.message.includes('退出码'), false);
  assert.equal(h.children.length, 1);
});

test('backend-manager: stdout 中的 Spring 启动失败端口占用信息同样映射为可读提示', async () => {
  const h = createHarness({
    startupTimeoutMs: 500,
    pollIntervalMs: 5,
    healthCheck: async () => false,
    spawn: (cmd, args, opts) => {
      h.spawnCalls.push({ cmd, args, opts });
      const child = new FakeChild({ stdout: new PassThrough(), stderr: new PassThrough() });
      h.children.push(child);
      queueMicrotask(() => {
        child.stdout.write('Web server failed to start. Port 19001 was already in use.\n');
        setTimeout(() => child.exitNow(1, null), 15);
      });
      return child;
    },
  });
  const result = await h.manager.start();
  assert.equal(result.state, 'failed');
  assert.equal(result.message, portBusyMessage(19001));
  assert.equal(result.message.includes('退出码'), false);
});

test('backend-manager: stderr 端口占用信息晚于 exit 事件到达时仍升级提示', async () => {
  const h = createHarness({
    healthCheck: async () => false,
    spawn: (cmd, args, opts) => {
      h.spawnCalls.push({ cmd, args, opts });
      const child = new FakeChild({ stdout: new PassThrough(), stderr: new PassThrough() });
      h.children.push(child);
      setTimeout(() => child.exitNow(1, null), 5);
      return child;
    },
  });
  const result = await h.manager.start();
  assert.equal(result.state, 'failed');
  assert.match(result.message, /后端进程启动失败（退出码 1）/);
  // 模拟 Tomcat 错误输出在 exit 之后才被管道读出
  h.children[0].stderr.write('Address already in use: bind failed on port 19001\n');
  await sleep(20);
  assert.equal(h.manager.status.state, 'failed');
  assert.equal(h.manager.status.message, portBusyMessage(19001));
});

test('backend-manager: spawn 同步抛错或触发 error 事件时给出可读失败信息', async () => {
  const throwing = createHarness({
    spawn: () => {
      throw new Error('boom');
    },
  });
  const thrown = await throwing.manager.start();
  assert.equal(thrown.state, 'failed');
  assert.match(thrown.message, /无法启动 Java 后端：boom/);

  const enoent = createHarness({
    spawn: (cmd, args, opts) => {
      enoent.spawnCalls.push({ cmd, args, opts });
      const child = new FakeChild();
      enoent.children.push(child);
      queueMicrotask(() => {
        const err = new Error('spawn java ENOENT');
        err.code = 'ENOENT';
        child.emit('error', err);
      });
      return child;
    },
    healthCheck: async () => false,
  });
  const errored = await enoent.manager.start();
  assert.equal(errored.state, 'failed');
  assert.match(errored.message, /未找到 java 命令/);
});

test('backend-manager: 就绪后子进程退出 → failed（退出码/信号）', async () => {
  const h = createHarness();
  await h.manager.start();
  assert.equal(h.manager.status.state, 'ready');
  h.children[0].exitNow(2, null);
  assert.equal(h.manager.status.state, 'failed');
  assert.match(h.manager.status.message, /后端进程已退出（退出码 2）/);
  assert.equal(h.manager.pid, null);

  const h2 = createHarness();
  await h2.manager.start();
  h2.children[0].exitNow(null, 'SIGTERM');
  assert.equal(h2.manager.status.state, 'failed');
  assert.match(h2.manager.status.message, /后端进程已退出（信号 SIGTERM）/);
});

test('backend-manager: 健康检查返回成功但子进程已退出时不得判定 ready', async () => {
  // 变体 A：健康探测期间子进程触发 exit 事件
  const a = createHarness({
    healthCheck: async () => {
      if (a.children[0]) a.children[0].exitNow(1, null);
      return true;
    },
  });
  const statesA = [];
  a.manager.on('status', (status) => statesA.push(status.state));
  const resultA = await a.manager.start();
  assert.equal(resultA.state, 'failed');
  assert.match(resultA.message, /后端进程启动失败（退出码 1）/);
  assert.deepEqual(statesA, ['starting', 'failed']);

  // 变体 B：子进程仅标记 exitCode（exit 事件尚未派发）
  const b = createHarness({
    healthCheck: async () => {
      if (b.children[0]) b.children[0].exitCode = 2;
      return true;
    },
  });
  const statesB = [];
  b.manager.on('status', (status) => statesB.push(status.state));
  const resultB = await b.manager.start();
  assert.equal(resultB.state, 'failed');
  assert.match(resultB.message, /后端进程启动失败（退出码 2）/);
  assert.equal(statesB.includes('ready'), false);
  assert.equal(statesB[0], 'starting');
  assert.equal(statesB.at(-1), 'failed');
});

test('backend-manager: defaultHealthCheck 需要本次令牌通过受保护接口，仅公开 health 成功不算就绪', async () => {
  const token = 'e'.repeat(64);
  const managerToken = 'ab'.repeat(32);
  const acceptedTokens = new Set([token, managerToken]);
  let mode = 'foreign';
  const server = await startHttpServer((req, res) => {
    if (req.method === 'GET' && req.url === '/api/health') {
      sendEnvelope(res, 200, { status: 'ready', api_version: 1 });
      return;
    }
    if (req.method === 'GET' && req.url === '/api/todos') {
      const supplied = req.headers['x-briefing-token'];
      if (mode === 'valid' && acceptedTokens.has(supplied)) {
        sendEnvelope(res, 200, []);
        return;
      }
      if (mode === 'weird-shape' && acceptedTokens.has(supplied)) {
        sendEnvelope(res, 200, { not: 'array' });
        return;
      }
      sendError(res, 401, 'UNAUTHORIZED', '令牌缺失或无效');
      return;
    }
    res.writeHead(404);
    res.end();
  });

  try {
    // 仅 health 正常、受保护接口拒绝（模拟占用端口的其它服务）
    assert.equal(await defaultHealthCheck(server.port, 800, token), false);
    // 无令牌直接失败，不发起请求
    const requestCountBefore = server.requests.length;
    assert.equal(await defaultHealthCheck(server.port, 800, ''), false);
    assert.equal(await defaultHealthCheck(server.port, 800, null), false);
    assert.equal(server.requests.length, requestCountBefore);

    // 受保护接口返回结构不合法也不算就绪
    mode = 'weird-shape';
    assert.equal(await defaultHealthCheck(server.port, 800, token), false);

    // 令牌匹配且数据合法才算就绪
    mode = 'valid';
    assert.equal(await defaultHealthCheck(server.port, 800, token), true);
    const healthReqs = server.requests.filter((r) => r.url === '/api/health');
    const todoReqs = server.requests.filter((r) => r.url === '/api/todos');
    assert.ok(healthReqs.length >= 1);
    assert.ok(todoReqs.length >= 1);
    assert.equal(healthReqs.every((r) => r.headers['x-briefing-token'] === undefined), true);
    assert.equal(todoReqs.every((r) => r.headers['x-briefing-token'] === token), true);
    assert.equal(server.requests.some((r) => r.headers.origin !== undefined), false);

    // 管理器集成：占用端口的“别的服务”不被判 ready；认可本次令牌后才 ready
    mode = 'foreign';
    const h = createHarness({
      port: server.port,
      healthCheck: undefined,
      startupTimeoutMs: 140,
      pollIntervalMs: 15,
      healthTimeoutMs: 200,
    });
    const states = [];
    h.manager.on('status', (status) => states.push(status.state));
    const first = await h.manager.start();
    assert.equal(first.state, 'failed');
    assert.match(first.message, /本地服务启动超时/);
    assert.equal(states.includes('ready'), false);
    assert.equal(h.spawnCalls.length, 1);
    assert.equal(h.children[0].killed, true);

    const probeToken = 'ab'.repeat(32);
    const protectedReqs = server.requests.filter((r) => r.url === '/api/todos');
    assert.ok(protectedReqs.some((r) => r.headers['x-briefing-token'] === probeToken));
    assert.equal(JSON.stringify(first).includes(probeToken), false);

    mode = 'valid';
    const second = await h.manager.retry();
    assert.equal(second.state, 'ready');
    assert.equal(h.spawnCalls.length, 2);
    await h.manager.stop();
  } finally {
    await server.close();
  }
});

test('backend-manager: defaultCheckPort 检查 127.0.0.1 端口占用并在释放后通过', async () => {
  const blocker = net.createServer();
  await new Promise((resolve) => blocker.listen(0, '127.0.0.1', resolve));
  const port = blocker.address().port;
  try {
    const busy = await defaultCheckPort(port);
    assert.equal(busy.available, false);
    assert.equal(busy.code, 'EADDRINUSE');
  } finally {
    await new Promise((resolve) => blocker.close(resolve));
  }
  const free = await defaultCheckPort(port);
  assert.equal(free.available, true);
});

test('backend-manager: retry 重新生成令牌、重启子进程并恢复 ready', async () => {
  const h = createHarness();
  h.existingPaths.delete(JAR);
  h.setTokenByte(0x11);
  const failed = await h.manager.start();
  assert.equal(failed.state, 'failed');
  const tokenAfterFail = h.manager.getToken();
  assert.equal(tokenAfterFail, '11'.repeat(32));

  // 模拟构建完成后重试
  h.existingPaths.add(JAR);
  h.setTokenByte(0x22);
  const ready = await h.manager.retry();
  assert.equal(ready.state, 'ready');
  assert.equal(h.manager.getToken(), '22'.repeat(32));
  assert.notEqual(h.manager.getToken(), tokenAfterFail);
  assert.equal(h.spawnCalls.length, 1);
  assert.equal(h.children.length, 1);
  assert.equal(h.spawnCalls[0].opts.env.BRIEFING_LOCAL_TOKEN, '22'.repeat(32));

  // 就绪状态下 retry：旧子进程被结束，新子进程带新令牌启动
  h.setTokenByte(0x33);
  const restarted = await h.manager.retry();
  assert.equal(restarted.state, 'ready');
  assert.equal(h.manager.getToken(), '33'.repeat(32));
  assert.equal(h.spawnCalls.length, 2);
  assert.equal(h.children.length, 2);
  assert.equal(h.children[0].killed, true);
  assert.equal(h.children[1].killed, false);
  assert.equal(h.spawnCalls[1].opts.env.BRIEFING_LOCAL_TOKEN, '33'.repeat(32));
  assert.equal(h.manager.status.state, 'ready');
});

test('backend-manager: 并发 start 复用同一启动过程', async () => {
  let healthResolve;
  let healthCalls = 0;
  const h = createHarness({
    healthCheck: () => {
      healthCalls += 1;
      return new Promise((resolve) => {
        healthResolve = resolve;
      });
    },
  });
  const p1 = h.manager.start();
  const p2 = h.manager.start();
  assert.equal(p1, p2);
  await sleep(5);
  assert.equal(h.spawnCalls.length, 1);
  assert.equal(h.manager.status.state, 'starting');
  healthResolve(true);
  const [r1, r2] = await Promise.all([p1, p2]);
  assert.equal(r1.state, 'ready');
  assert.equal(r2.state, 'ready');
  assert.equal(h.spawnCalls.length, 1);
  assert.equal(healthCalls, 1);
});

test('backend-manager: stop 会使进行中的启动失效', async () => {
  const h = createHarness({
    startupTimeoutMs: 5000,
    pollIntervalMs: 20,
    healthCheck: async () => false,
  });
  const startPromise = h.manager.start();
  await sleep(15);
  assert.equal(h.manager.status.state, 'starting');
  await h.manager.stop();
  const result = await startPromise;
  assert.equal(result.state, 'stopped');
  assert.equal(h.manager.status.state, 'stopped');
  assert.equal(h.children[0].killed, true);
  assert.equal(h.manager.getToken(), null);
});

test('backend-manager: offline=false 时传递 BRIEFING_OFFLINE=false，默认 true', async () => {
  const h = createHarness({ offline: false });
  await h.manager.start();
  assert.equal(h.spawnCalls[0].opts.env.BRIEFING_OFFLINE, 'false');
  await h.manager.stop();

  assert.equal(h.manager.getLastLaunchInfo().offline, false);

  const defaultHarness = createHarness();
  assert.equal(defaultHarness.manager.getLastLaunchInfo(), null);
  await defaultHarness.manager.start();
  assert.equal(defaultHarness.spawnCalls[0].opts.env.BRIEFING_OFFLINE, 'true');
  assert.equal(defaultHarness.manager.getLastLaunchInfo().offline, true);
  await defaultHarness.manager.stop();
});

test('backend-manager: promptPath 始终以绝对路径传给子进程，不被原始环境变量覆盖', async () => {
  const previousPrompt = process.env.BRIEFING_LLM_PROMPT_PATH;
  const previousApiKey = process.env.BRIEFING_LLM_API_KEY;
  try {
    delete process.env.BRIEFING_LLM_PROMPT_PATH;
    const bundledPrompt = path.join('C:', 'Program Files', 'AI Briefing', 'resources', 'prompts', 'morning.txt');
    const h = createHarness({
      promptPath: bundledPrompt,
      offline: true,
    });
    assert.equal(h.manager.getLastLaunchInfo(), null);
    await h.manager.start();
    assert.equal(h.spawnCalls[0].opts.env.BRIEFING_LLM_PROMPT_PATH, bundledPrompt);
    assert.equal(path.isAbsolute(h.spawnCalls[0].opts.env.BRIEFING_LLM_PROMPT_PATH), true);
    const launch = h.manager.getLastLaunchInfo();
    assert.equal(launch.promptPath, bundledPrompt);
    assert.equal(launch.javaPath, 'java');
    assert.deepEqual(launch.args, ['-jar', JAR]);
    assert.equal(launch.cwd, path.join('C:', 'repo'));
    assert.equal(launch.serverJar, JAR);
    assert.equal(launch.dataDir, DATA_DIR);
    assert.equal(launch.fixturesDir, FIXTURES_DIR);
    assert.equal(launch.port, 19001);
    assert.equal(launch.offline, true);
    // 诊断信息绝不能包含令牌
    assert.equal(JSON.stringify(launch).includes('ab'.repeat(32)), false);
    assert.equal(Object.keys(launch).includes('token'), false);
    await h.manager.stop();

    // 原始相对 BRIEFING_LLM_PROMPT_PATH 不再覆盖 promptPath（显式 env 的优先级由 runtime-paths.js 统一处理）
    const rawRelative = path.join('relative', 'my prompt.txt');
    process.env.BRIEFING_LLM_PROMPT_PATH = rawRelative;
    const h2 = createHarness({ promptPath: bundledPrompt });
    await h2.manager.start();
    assert.equal(h2.spawnCalls[0].opts.env.BRIEFING_LLM_PROMPT_PATH, bundledPrompt);
    assert.notEqual(h2.spawnCalls[0].opts.env.BRIEFING_LLM_PROMPT_PATH, rawRelative);
    assert.equal(h2.manager.getLastLaunchInfo().promptPath, bundledPrompt);
    await h2.manager.stop();

    // promptPath 选项为相对路径时也会规范化为绝对路径，子进程 env 与 launchInfo 一致
    delete process.env.BRIEFING_LLM_PROMPT_PATH;
    const relativeOption = path.join('relative', 'prompts', 'morning.txt');
    const expectedAbsolute = path.resolve(relativeOption);
    process.env.BRIEFING_LLM_API_KEY = 'test-key-not-logged';
    const h3 = createHarness({ promptPath: relativeOption });
    await h3.manager.start();
    assert.equal(h3.spawnCalls[0].opts.env.BRIEFING_LLM_PROMPT_PATH, expectedAbsolute);
    assert.equal(path.isAbsolute(h3.spawnCalls[0].opts.env.BRIEFING_LLM_PROMPT_PATH), true);
    assert.equal(h3.manager.getLastLaunchInfo().promptPath, expectedAbsolute);
    // 其它 LLM 环境变量（API key/base URL/model）原样继承给子进程
    assert.equal(h3.spawnCalls[0].opts.env.BRIEFING_LLM_API_KEY, 'test-key-not-logged');
    await h3.manager.stop();

    // promptPath 为空：不设置该 env，并清除父进程继承的原始值（即使父进程存在相对值也不透传）
    process.env.BRIEFING_LLM_PROMPT_PATH = rawRelative;
    const h4 = createHarness();
    await h4.manager.start();
    assert.equal('BRIEFING_LLM_PROMPT_PATH' in h4.spawnCalls[0].opts.env, false);
    assert.equal(h4.manager.getLastLaunchInfo().promptPath, null);
    assert.equal(h4.spawnCalls[0].opts.env.BRIEFING_LLM_API_KEY, 'test-key-not-logged');
    await h4.manager.stop();
  } finally {
    if (previousPrompt === undefined) delete process.env.BRIEFING_LLM_PROMPT_PATH;
    else process.env.BRIEFING_LLM_PROMPT_PATH = previousPrompt;
    if (previousApiKey === undefined) delete process.env.BRIEFING_LLM_API_KEY;
    else process.env.BRIEFING_LLM_API_KEY = previousApiKey;
  }
});

test('backend-manager: isOfflineMode 默认离线，仅显式 false 启用在线采集', () => {
  assert.equal(isOfflineMode(undefined), true);
  assert.equal(isOfflineMode(null), true);
  assert.equal(isOfflineMode(''), true);
  assert.equal(isOfflineMode('true'), true);
  assert.equal(isOfflineMode('1'), true);
  assert.equal(isOfflineMode('offline'), true);
  assert.equal(isOfflineMode('false'), false);
  assert.equal(isOfflineMode('FALSE'), false);
  assert.equal(isOfflineMode(' False '), false);
  assert.equal(isOfflineMode('false\n'), false);
});

test('backend-manager: sanitizeLogLine / 端口占用模式识别（纯函数）', () => {
  assert.equal(sanitizeLogLine('2026-12-29 INFO Started BriefingServerApplication'), '2026-12-29 INFO Started BriefingServerApplication');
  assert.equal(sanitizeLogLine('at com.aibriefing.server.Foo(Foo.java:12)'), 'at com.aibriefing.server.Foo(Foo.java:12)');
  assert.equal(sanitizeLogLine('visit https://example.com/news/a?b=1'), 'visit https://example.com/news/a?b=1');
  assert.equal(sanitizeLogLine('load C:\\secret\\app.jar'), 'load <path>');
  assert.equal(sanitizeLogLine('D:/projects/secret/data.db'), '<path>');
  assert.equal(sanitizeLogLine('java "C:\\Program Files\\Java\\bin\\java.exe" -jar'), 'java "<path>" -jar');
  assert.equal(sanitizeLogLine('(file:/D:/secret/app.jar)'), '(<path>)');
  assert.equal(sanitizeLogLine('jar:nested:/D:/secret/app.jar/!BOOT-INF/classes/!/ started'), '<path> started');
  assert.equal(sanitizeLogLine('jar:file:/C:/secret/app.jar!/BOOT-INF'), '<path>');
  assert.equal(sanitizeLogLine('share \\\\server\\share\\file.txt'), 'share <path>');
  assert.equal(sanitizeLogLine('share \\\\server\\Share (x86)\\My File.txt, end'), 'share <path>, end');
  assert.equal(sanitizeLogLine('C:\\secret\\a.db: permission denied'), '<path>: permission denied');

  // 括号 (x86)、空格、逗号、分号组成的完整路径段必须整段替换，不残留路径片段
  assert.equal(
    sanitizeLogLine('jar at C:\\Program Files (x86)\\AI Briefing\\server.jar now'),
    'jar at <path> now',
  );
  assert.equal(sanitizeLogLine('C:\\Program Files (x86)\\AI Briefing\\server.jar'), '<path>');
  assert.equal(sanitizeLogLine('D:\\data\\a,b;c\\file.jar loaded'), '<path> loaded');
  assert.equal(sanitizeLogLine('C:\\Program Files (x86)\\Foo, Bar; Baz\\app.jar'), '<path>');
  assert.equal(sanitizeLogLine('C:\\Program Files\\Java\\bin\\java.exe -jar app.jar'), '<path> -jar app.jar');
  assert.equal(sanitizeLogLine('load C:\\secret\\a.jar, then retry'), 'load <path>, then retry');
  assert.equal(sanitizeLogLine('load C:\\secret\\a.jar; permission denied'), 'load <path>; permission denied');
  assert.equal(sanitizeLogLine('jar:file:/C:/Program%20Files%20(x86)/app.jar!/BOOT-INF'), '<path>');
  assert.equal(
    sanitizeLogLine('jar:nested:/D:/Program Files (x86)/AI Briefing/app.jar/!BOOT-INF/classes/!/ started'),
    '<path> started',
  );
  assert.equal(sanitizeLogLine('file:/home/user/.cache/app.jar'), '<path>');
  assert.equal(sanitizeLogLine('file:///C:/Program Files (x86)/x.jar ok'), '<path> ok');

  // POSIX 绝对路径（含空格/括号，如 macOS/Linux 用户目录、临时目录）
  assert.equal(sanitizeLogLine('/home/user/.config/app/config.json'), '<path>');
  assert.equal(sanitizeLogLine('open (see /Users/alice/Library/Application Support/App/file.txt)'), 'open (see <path>)');
  assert.equal(sanitizeLogLine('at /home/user/app.js:12'), 'at <path>:12');
  assert.equal(sanitizeLogLine('/opt/app/bin/run --flag'), '<path> --flag');
  assert.equal(sanitizeLogLine('/tmp/foo, bar.txt done'), '<path> done');
  assert.equal(sanitizeLogLine('/var/log/briefing/server.log'), '<path>');

  // 已知路径（dataDir/serverJar 等）按完整字面量优先替换，即使不在通用根目录白名单内
  assert.equal(
    sanitizeLogLine('open /custom root/secret (x86)/file.bin end', ['/custom root/secret (x86)/file.bin']),
    'open <path> end',
  );
  assert.equal(
    sanitizeLogLine(
      'copy C:\\Users\\Alice\\AppData\\Roaming\\briefing-card\\logs\\server.log ok',
      ['C:\\Users\\Alice\\AppData\\Roaming\\briefing-card', 'C:\\Users\\Alice\\AppData\\Roaming\\briefing-card\\logs\\server.log'],
    ),
    'copy <path> ok',
  );

  // 不误伤普通日志：API 路径、URL（含查询串中的 /home/...）、日期、版本号、Java 栈
  for (const safe of [
    'GET /api/briefing/latest 200 OK',
    'GET /api/todos',
    'POST /api/briefing/generate',
    'visit https://example.com/news/a?b=1',
    'visit https://example.com/home/alice/profile?x=/home/bob',
    'https://example.com/Users/alice/settings',
    '2026/12/29 1.2.3 v2.0.0',
    'at com.aibriefing.server.Foo(Foo.java:12)',
    'Started BriefingServerApplication in 3.25 seconds (process running for 4.1)',
  ]) {
    assert.equal(sanitizeLogLine(safe), safe, `不应误伤：${safe}`);
  }

  assert.equal(sanitizeLogLine('WARNING: A restricted method in java.lang.System has been called'), null);
  assert.equal(sanitizeLogLine('WARNING: Use --enable-native-access=ALL-UNNAMED to avoid a warning'), null);
  assert.equal(sanitizeLogLine('WARNING: native access is restricted'), null);

  assert.equal(stderrIndicatesPortConflict('Web server failed to start. Port 18080 was already in use.'), true);
  assert.equal(stderrIndicatesPortConflict('Port 19001 was already in use'), true);
  assert.equal(stderrIndicatesPortConflict('java.net.BindException: Address already in use'), true);
  assert.equal(stderrIndicatesPortConflict('Web server failed to start'), true);
  assert.equal(stderrIndicatesPortConflict('org.apache.catalina.LifecycleException: PortInUseException'), true);
  assert.equal(stderrIndicatesPortConflict('java.lang.RuntimeException: boom'), false);
  assert.equal(stderrIndicatesPortConflict(''), false);
  assert.equal(stderrIndicatesPortConflict(null), false);

  assert.equal(
    portBusyMessage(18080),
    '端口 18080 已被占用，请关闭占用该端口的程序，或通过 BRIEFING_PORT 换一个端口',
  );
});

test('backend-manager: 日志按行缓冲脱敏本地路径、丢弃 JVM 警告并在退出时 flush 尾部', async () => {
  const capture = createCaptureStream();
  const mkdirCalls = [];
  const fakeFs = {
    existsSync: (p) => p === JAR,
    mkdirSync: (dir) => {
      mkdirCalls.push(dir);
    },
    createWriteStream: (p, opts) => {
      capture.path = p;
      capture.options = opts;
      return capture;
    },
  };
  const h = createHarness({
    fs: fakeFs,
    healthCheck: async () => {
      await sleep(45);
      return true;
    },
    spawn: (cmd, args, opts) => {
      h.spawnCalls.push({ cmd, args, opts });
      const child = new FakeChild({ stdout: new PassThrough(), stderr: new PassThrough() });
      h.children.push(child);
      setTimeout(() => {
        child.stdout.write('2026-12-29 INFO boot C:\\secret\\app.jar ok\n');
        const zh = Buffer.from('中文日志正常\n', 'utf8');
        // 多字节字符跨 chunk 边界
        child.stdout.write(zh.subarray(0, 2));
        setTimeout(() => {
          child.stdout.write(zh.subarray(2));
          child.stdout.write('visit https://example.com/news/a?b=1\n');
          child.stderr.write('WARNING: A restricted method in java.lang.System has been called\n');
          // 路径跨 chunk 边界
          child.stderr.write('WARNING: java.lang.System::load (file:/D:/sec');
          child.stderr.write('ret/lib.jar) done\n');
          child.stderr.write('jar:nested:/D:/secret/app.jar/!BOOT-INF/classes/!/ started\n');
          child.stderr.write('WARNING: Use --enable-native-access=ALL-UNNAMED to avoid a warning\n');
          child.stderr.write('C:\\Program Files\\Java\\bin\\java.exe -jar app.jar\n');
          child.stdout.write('root C:\\Program Files (x86)\\AI Briefing\\server.jar done\n');
          child.stdout.write('csv D:\\data\\a,b;c\\file.jar done\n');
          child.stderr.write('nested jar:file:/C:/Program%20Files%20(x86)/app.jar!/BOOT-INF\n');
          child.stderr.write('home /home/alice/.config/app/settings.json loaded\n');
          child.stdout.write(`known ${path.join(DATA_DIR, 'logs', 'server.log')} ready\n`);
          child.stdout.write('api GET /api/briefing/latest ok\n');
          child.stdout.write('url https://example.com/people/profile?x=/docs/guide\n');
          // 末尾无换行：依赖退出/关闭时 flush
          child.stderr.write('partial tail D:/tail/path');
        }, 8);
      }, 2);
      return child;
    },
  });

  const result = await h.manager.start();
  assert.equal(result.state, 'ready');

  // 就绪后仍在运行，日志已按行写入
  const beforeStop = capture.text();
  assert.ok(beforeStop.includes('2026-12-29 INFO boot <path> ok'));
  assert.ok(beforeStop.includes('中文日志正常'));
  assert.ok(beforeStop.includes('visit https://example.com/news/a?b=1'));

  await h.manager.stop();
  const log = capture.text();

  assert.equal(capture.path, path.join(DATA_DIR, 'logs', 'server.log'));
  assert.deepEqual(capture.options, { flags: 'a' });
  assert.ok(mkdirCalls.includes(path.join(DATA_DIR, 'logs')));
  assert.equal(capture.ended, true);

  // 本地路径全部替换，不泄露 C:\secret / D:/...
  assert.equal(log.includes('C:\\secret'), false);
  assert.equal(log.includes('C:\\Program Files'), false);
  assert.equal(log.includes('D:/secret'), false);
  assert.equal(log.includes('D:/tail/path'), false);
  assert.ok(log.includes('WARNING: java.lang.System::load (<path>) done'));
  assert.ok(log.includes('<path> started'));
  assert.ok(log.includes('<path> -jar app.jar'));
  assert.ok(log.includes('partial tail <path>\n'));

  // JVM 受限方法/native-access 警告行被丢弃
  assert.equal(/restricted method|native-access/i.test(log), false);

  // 加强脱敏：带 (x86)/空格/逗号/分号、编码 URI、POSIX、已知路径全部不残留原路径
  assert.ok(log.includes('root <path> done'));
  assert.ok(log.includes('csv <path> done'));
  assert.ok(log.includes('nested <path>\n'));
  assert.ok(log.includes('home <path> loaded'));
  assert.ok(log.includes('known <path> ready'));
  for (const forbidden of [
    '(x86)',
    'AI Briefing',
    'a,b;c',
    '/home/alice',
    'D:/data',
    'Program%20Files',
    'briefing-manager-test',
  ]) {
    assert.equal(log.includes(forbidden), false, `日志不应残留路径片段：${forbidden}`);
  }

  // 正常内容保留（含 URL 查询串），令牌不落盘
  assert.ok(log.includes('visit https://example.com/news/a?b=1'));
  assert.ok(log.includes('api GET /api/briefing/latest ok'));
  assert.ok(log.includes('url https://example.com/people/profile?x=/docs/guide'));
  assert.equal(log.includes('ab'.repeat(32)), false);
});

test('backend-manager: exit 不关闭日志，close 前到达的尾部输出仍写入并在 close 时 flush/关闭', async () => {
  const capture = createCaptureStream();
  const fakeFs = {
    existsSync: (p) => p === JAR,
    mkdirSync: () => {},
    createWriteStream: () => capture,
  };
  const stdout = new PassThrough();
  const stderr = new PassThrough();
  const h = createHarness({
    fs: fakeFs,
    startupTimeoutMs: 5000,
    pollIntervalMs: 10,
    healthCheck: async () => false,
    spawn: (cmd, args, opts) => {
      h.spawnCalls.push({ cmd, args, opts });
      const child = new FakeChild({ stdout, stderr });
      h.children.push(child);
      return child;
    },
  });

  const startPromise = h.manager.start();
  await sleep(15);
  assert.equal(h.children.length, 1);
  const child = h.children[0];

  stdout.write('before exit line\n');
  child.exitNow(3, null);
  const result = await startPromise;
  assert.equal(result.state, 'failed');
  assert.match(result.message, /后端进程启动失败（退出码 3）/);

  // exit 后 close 前：日志流保持打开，尾部输出继续按行脱敏写入
  assert.equal(capture.ended, false);
  stdout.write('after exit stdout C:\\Program Files (x86)\\tail\\a.log');
  stderr.write('\nafter exit stderr /home/alice/tail.log\n');
  await sleep(20);
  assert.equal(capture.ended, false);

  child.emit('close', 3, null);
  assert.equal(capture.ended, true);
  const log = capture.text();
  assert.ok(log.includes('before exit line'));
  assert.ok(log.includes('after exit stdout <path>\n'));
  assert.ok(log.includes('after exit stderr <path>\n'));
  assert.equal(log.includes('C:\\Program Files'), false);
  assert.equal(log.includes('/home/alice'), false);

  // close 后诊断缓存与日志状态已清理：迟到输出不再写入
  stderr.write('too late after close\n');
  stdout.write('too late stdout\n');
  await sleep(15);
  assert.equal(capture.text().includes('too late'), false);
  assert.equal(capture.ended, true);
});

test('backend-manager: 启动超时后 close 事件清理日志流与诊断缓存', async () => {
  const capture = createCaptureStream();
  const fakeFs = {
    existsSync: (p) => p === JAR,
    mkdirSync: () => {},
    createWriteStream: () => capture,
  };
  const stdout = new PassThrough();
  const stderr = new PassThrough();
  const h = createHarness({
    fs: fakeFs,
    startupTimeoutMs: 40,
    pollIntervalMs: 10,
    healthCheck: async () => false,
    spawn: (cmd, args, opts) => {
      h.spawnCalls.push({ cmd, args, opts });
      const child = new FakeChild({ stdout, stderr });
      h.children.push(child);
      return child;
    },
  });

  const result = await h.manager.start();
  assert.equal(result.state, 'failed');
  assert.match(result.message, /本地服务启动超时/);
  // 超时清理杀死了子进程；exit 后仍等待 close 才关闭日志
  assert.equal(h.children[0].killed, true);
  stdout.write('timeout tail line');
  await sleep(10);
  h.children[0].emit('close', 0, null);
  assert.equal(capture.ended, true);
  const log = capture.text();
  assert.ok(log.includes('timeout tail line'));
  assert.equal(h.manager._logStates.size, 0);
  assert.equal(h.manager._childDiagnostics.size, 0);
  assert.equal(h.manager._logCloseTimers.size, 0);
});
