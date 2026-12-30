import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const { ApiClient, parseEnvelopeResponse } = require('../lib/api-client.js');

const TOKEN = 'a'.repeat(64);
const TOKEN_B = 'b'.repeat(64);

function startTestServer(handler) {
  return new Promise((resolve) => {
    const requests = [];
    const server = http.createServer((req, res) => {
      const chunks = [];
      req.on('data', (chunk) => chunks.push(chunk));
      req.on('end', () => {
        const entry = {
          method: req.method,
          url: req.url,
          headers: req.headers,
          body: Buffer.concat(chunks).toString('utf8'),
        };
        requests.push(entry);
        handler(req, res, entry);
      });
    });
    server.listen(0, '127.0.0.1', () => {
      const { port } = server.address();
      resolve({
        port,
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

function sendJson(res, status, body) {
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' });
  res.end(JSON.stringify(body));
}

function envelope(data) {
  return { schema_version: 1, data, error: null };
}

function errorEnvelope(code, message) {
  return { schema_version: 1, data: null, error: { code, message } };
}

test('api-client: 请求头携带令牌与 JSON，且绝不带 Origin/Referer', async () => {
  const server = await startTestServer((req, res, entry) => {
    if (req.method === 'GET' && req.url === '/api/health') {
      sendJson(res, 200, envelope({ status: 'ready', api_version: 1 }));
      return;
    }
    if (req.method === 'GET' && req.url === '/api/briefing/latest') {
      sendJson(res, 200, envelope({ briefing: null, is_stale: false, last_attempt: null }));
      return;
    }
    if (req.method === 'POST' && req.url === '/api/briefing/generate') {
      sendJson(res, 202, envelope({ job_id: 42, status: 'queued' }));
      return;
    }
    if (req.method === 'PATCH' && req.url === '/api/todos/7') {
      sendJson(
        res,
        200,
        envelope({
          id: 7,
          text: '写周报',
          done: true,
          due_date: null,
          created_at: '2026-12-29T10:00:00+08:00',
          updated_at: '2026-12-29T10:01:00+08:00',
        }),
      );
      return;
    }
    if (req.method === 'DELETE' && req.url === '/api/todos/7') {
      sendJson(res, 200, envelope({ id: 7, deleted: true }));
      return;
    }
    sendJson(res, 404, errorEnvelope('NOT_FOUND', '资源不存在'));
  });

  try {
    const client = new ApiClient({ port: server.port, token: TOKEN });

    const latest = await client.getLatestBriefing();
    assert.deepEqual(latest, { ok: true, data: { briefing: null, is_stale: false, last_attempt: null } });

    const generated = await client.generateBriefing();
    assert.deepEqual(generated, { ok: true, data: { job_id: 42, status: 'queued' } });

    const updated = await client.updateTodo(7, { done: true });
    assert.equal(updated.ok, true);
    assert.equal(updated.data.done, true);

    const deleted = await client.deleteTodo(7);
    assert.deepEqual(deleted, { ok: true, data: { id: 7, deleted: true } });

    const health = await client.checkHealth();
    assert.equal(health.ok, true);
    assert.equal(health.data.status, 'ready');

    // 5 次请求；逐一检查头
    assert.equal(server.requests.length, 5);
    for (const entry of server.requests) {
      assert.equal(entry.headers.origin, undefined, `${entry.method} ${entry.url} 不应带 Origin`);
      assert.equal(entry.headers.referer, undefined, `${entry.method} ${entry.url} 不应带 Referer`);
      assert.equal(entry.headers.accept, 'application/json');
    }

    const [getLatest, postGenerate, patchTodo, deleteTodo, getHealth] = server.requests;

    assert.equal(getLatest.method, 'GET');
    assert.equal(getLatest.url, '/api/briefing/latest');
    assert.equal(getLatest.headers['x-briefing-token'], TOKEN);
    assert.equal(getLatest.body, '');

    assert.equal(postGenerate.method, 'POST');
    assert.equal(postGenerate.headers['x-briefing-token'], TOKEN);
    assert.equal(postGenerate.headers['content-type'], 'application/json; charset=utf-8');
    assert.equal(postGenerate.headers['content-length'], '2');
    assert.equal(postGenerate.body, '{}');

    assert.equal(patchTodo.method, 'PATCH');
    assert.equal(patchTodo.url, '/api/todos/7');
    assert.equal(patchTodo.headers['x-briefing-token'], TOKEN);
    assert.deepEqual(JSON.parse(patchTodo.body), { done: true });

    assert.equal(deleteTodo.method, 'DELETE');
    assert.equal(deleteTodo.url, '/api/todos/7');
    assert.equal(deleteTodo.headers['x-briefing-token'], TOKEN);
    assert.equal(deleteTodo.headers['content-type'], undefined);
    assert.equal(deleteTodo.body, '');

    // /api/health 免令牌
    assert.equal(getHealth.url, '/api/health');
    assert.equal(getHealth.headers['x-briefing-token'], undefined);
  } finally {
    await server.close();
  }
});

test('api-client: 错误包络解析为 {ok:false,error:{code,message}}', async () => {
  const server = await startTestServer((req, res) => {
    if (req.url === '/api/briefing/generate') {
      sendJson(res, 409, errorEnvelope('GENERATION_IN_PROGRESS', '已有生成任务正在进行'));
      return;
    }
    if (req.url === '/api/briefing/jobs/404') {
      sendJson(res, 404, errorEnvelope('NOT_FOUND', '资源不存在'));
      return;
    }
    if (req.url === '/api/todos') {
      sendJson(res, 401, errorEnvelope('UNAUTHORIZED', '令牌缺失或无效'));
      return;
    }
    if (req.url === '/api/todos/500') {
      sendJson(res, 500, errorEnvelope('INTERNAL_ERROR', '服务器内部错误'));
      return;
    }
    sendJson(res, 404, errorEnvelope('NOT_FOUND', '资源不存在'));
  });

  try {
    const client = new ApiClient({ port: server.port, token: TOKEN });

    const conflict = await client.generateBriefing();
    assert.deepEqual(conflict, {
      ok: false,
      error: { code: 'GENERATION_IN_PROGRESS', message: '已有生成任务正在进行' },
    });
    assert.deepEqual(Object.keys(conflict.error).sort(), ['code', 'message']);

    assert.deepEqual(await client.getJob(404), {
      ok: false,
      error: { code: 'NOT_FOUND', message: '资源不存在' },
    });
    assert.deepEqual(await client.listTodos(), {
      ok: false,
      error: { code: 'UNAUTHORIZED', message: '令牌缺失或无效' },
    });
    const internal = await client.updateTodo(500, { done: false });
    assert.deepEqual(internal, {
      ok: false,
      error: { code: 'INTERNAL_ERROR', message: '服务器内部错误' },
    });
    // 错误结果里不得包含令牌
    assert.equal(JSON.stringify([conflict, internal]).includes(TOKEN), false);
  } finally {
    await server.close();
  }
});

test('api-client: 非包络响应、非法 JSON 与异常状态码的降级处理', async () => {
  const server = await startTestServer((req, res) => {
    switch (req.url) {
      case '/api/briefing/latest':
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end('not json');
        return;
      case '/api/todos':
        sendJson(res, 200, { schema_version: 2, data: [], error: null });
        return;
      case '/api/briefing/jobs/1':
        sendJson(res, 200, { schema_version: 1, data: null, error: null });
        return;
      case '/api/briefing/jobs/2':
        res.writeHead(500, { 'Content-Type': 'text/plain' });
        res.end('oops');
        return;
      case '/api/briefing/jobs/3':
        sendJson(res, 200, { schema_version: 1, data: null, error: { code: 'ODD', message: '包络里带错误' } });
        return;
      case '/api/briefing/jobs/4':
        sendJson(res, 400, { error: { code: 'ONLY_CODE' } });
        return;
      case '/api/todos/1':
        sendJson(res, 201, envelope([{ id: 1 }]));
        return;
      default:
        sendJson(res, 404, errorEnvelope('NOT_FOUND', '资源不存在'));
    }
  });

  try {
    const client = new ApiClient({ port: server.port, token: TOKEN });

    assert.deepEqual(await client.getLatestBriefing(), {
      ok: false,
      error: { code: 'INVALID_RESPONSE', message: '后端返回了无法解析的数据' },
    });
    assert.deepEqual(await client.listTodos(), {
      ok: false,
      error: { code: 'INVALID_RESPONSE', message: '后端响应版本不受支持' },
    });
    assert.equal((await client.getJob(1)).error.code, 'INVALID_RESPONSE');
    assert.deepEqual(await client.getJob(2), {
      ok: false,
      error: { code: 'HTTP_ERROR', message: '后端请求失败（HTTP 500）' },
    });
    assert.deepEqual(await client.getJob(3), {
      ok: false,
      error: { code: 'ODD', message: '包络里带错误' },
    });
    assert.equal((await client.getJob(4)).error.code, 'HTTP_ERROR');
    assert.deepEqual(await client.updateTodo(1, { done: true }), { ok: true, data: [{ id: 1 }] });
  } finally {
    await server.close();
  }
});

test('api-client: 连接失败与超时返回 BACKEND_UNAVAILABLE / BACKEND_TIMEOUT', async () => {
  // 先拿一个空闲端口再关闭，制造连接拒绝
  const probe = await startTestServer((req, res) => sendJson(res, 200, envelope({})));
  const closedPort = probe.port;
  await probe.close();

  const refusedClient = new ApiClient({ port: closedPort, token: TOKEN, timeoutMs: 1500 });
  const refused = await refusedClient.getLatestBriefing();
  assert.equal(refused.ok, false);
  assert.equal(refused.error.code, 'BACKEND_UNAVAILABLE');
  assert.equal(JSON.stringify(refused).includes(TOKEN), false);

  // 超时
  let pending = [];
  const slowServer = await startTestServer((req, res) => {
    const timer = setTimeout(() => {
      try {
        sendJson(res, 200, envelope({}));
      } catch {
        /* 客户端已断开 */
      }
    }, 600);
    pending.push(timer);
  });
  try {
    const slowClient = new ApiClient({ port: slowServer.port, token: TOKEN, timeoutMs: 80 });
    const started = Date.now();
    const timedOut = await slowClient.listTodos();
    assert.equal(timedOut.ok, false);
    assert.equal(timedOut.error.code, 'BACKEND_TIMEOUT');
    assert.ok(Date.now() - started < 550, '应在超时后立刻返回');
  } finally {
    for (const timer of pending) clearTimeout(timer);
    await slowServer.close();
  }

  // 未就绪的端口/令牌不发起请求
  const noPort = new ApiClient({ token: TOKEN });
  assert.equal((await noPort.getLatestBriefing()).error.code, 'BACKEND_UNAVAILABLE');
  const noToken = new ApiClient({ port: 18080, token: null });
  assert.equal((await noToken.getLatestBriefing()).error.code, 'BACKEND_UNAVAILABLE');
  // 非受保护的健康检查只要求端口
  assert.equal((await noPort.checkHealth()).error.code, 'BACKEND_UNAVAILABLE');
});

test('api-client: 动态 getPort/getToken 在后端重启后生效', async () => {
  const server = await startTestServer((req, res) => {
    sendJson(res, 200, envelope({ briefing: null, is_stale: false, last_attempt: null }));
  });
  try {
    let token = TOKEN;
    const client = new ApiClient({
      getPort: () => server.port,
      getToken: () => token,
    });
    const first = await client.getLatestBriefing();
    assert.equal(first.ok, true);
    token = TOKEN_B;
    const second = await client.getLatestBriefing();
    assert.equal(second.ok, true);

    assert.equal(server.requests.length, 2);
    assert.equal(server.requests[0].headers['x-briefing-token'], TOKEN);
    assert.equal(server.requests[1].headers['x-briefing-token'], TOKEN_B);
    assert.equal(server.requests[0].headers.origin, undefined);
  } finally {
    await server.close();
  }
});

test('api-client: 非法 ID 直接拒绝且不发起请求', async () => {
  let hits = 0;
  const server = await startTestServer((req, res) => {
    hits += 1;
    sendJson(res, 200, envelope({}));
  });
  try {
    const client = new ApiClient({ port: server.port, token: TOKEN });
    for (const bad of [0, -1, 1.5, '1', null, undefined, NaN]) {
      assert.equal((await client.getJob(bad)).error.code, 'INVALID_REQUEST');
      assert.equal((await client.updateTodo(bad, { done: true })).error.code, 'INVALID_REQUEST');
      assert.equal((await client.deleteTodo(bad)).error.code, 'INVALID_REQUEST');
    }
    assert.equal(hits, 0);
  } finally {
    await server.close();
  }
});

test('api-client: parseEnvelopeResponse 纯函数边界', () => {
  assert.deepEqual(parseEnvelopeResponse(200, JSON.stringify(envelope([]))), { ok: true, data: [] });
  assert.deepEqual(parseEnvelopeResponse(202, JSON.stringify(envelope({ job_id: 1, status: 'queued' }))), {
    ok: true,
    data: { job_id: 1, status: 'queued' },
  });
  assert.equal(parseEnvelopeResponse(200, '[]').error.code, 'INVALID_RESPONSE');
  assert.equal(parseEnvelopeResponse(200, 'null').error.code, 'INVALID_RESPONSE');
  assert.equal(parseEnvelopeResponse(500, 'not json').error.code, 'HTTP_ERROR');
  assert.equal(parseEnvelopeResponse(200, '{"schema_version":1,"data":{},"error":null,"extra":1}').ok, true);
  assert.equal(
    parseEnvelopeResponse(503, JSON.stringify({ schema_version: 1, data: null, error: null })).error.code,
    'HTTP_ERROR',
  );
});
