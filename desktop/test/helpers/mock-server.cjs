'use strict';

/**
 * 本地模拟后端（仅测试/冒烟使用，不随应用发布路径加载）。
 *
 * 功能：
 * - 按 contract v1 包络实现 health / latest / generate / jobs / todos；
 * - 校验 X-Briefing-Token，记录并拒绝任何携带 Origin 的请求；
 * - 通过 /__mock/* 控制端点模拟 409 冲突，便于冒烟脚本覆盖冲突提示。
 */

const http = require('node:http');

const TOKEN_RE = /^[0-9a-f]{64}$/;
const DATE_RE = /^\d{4}-\d{2}-\d{2}$/;
const MAX_BODY_BYTES = 1024 * 1024;

function deepClone(value) {
  return JSON.parse(JSON.stringify(value));
}

function pad2(value) {
  return String(value).padStart(2, '0');
}

/** 以 2026-12-29T14:30:08+08:00 为基准的确定性 +08:00 时间戳（按业务时区字面量计算）。 */
function plus8(offsetSeconds) {
  const base = Date.UTC(2026, 11, 29, 14, 30, 8);
  const d = new Date(base + (offsetSeconds || 0) * 1000);
  return `${d.getUTCFullYear()}-${pad2(d.getUTCMonth() + 1)}-${pad2(d.getUTCDate())}T${pad2(
    d.getUTCHours(),
  )}:${pad2(d.getUTCMinutes())}:${pad2(d.getUTCSeconds())}+08:00`;
}

function envelope(data) {
  return { schema_version: 1, data, error: null };
}

function errorEnvelope(code, message) {
  return { schema_version: 1, data: null, error: { code, message } };
}

function isValidDate(value) {
  if (typeof value !== 'string' || !DATE_RE.test(value)) return false;
  const [year, month, day] = value.split('-').map(Number);
  const date = new Date(Date.UTC(year, month - 1, day));
  return (
    date.getUTCFullYear() === year && date.getUTCMonth() === month - 1 && date.getUTCDate() === day
  );
}

class MockBackend {
  /**
   * @param {object} options
   * @param {string} options.token                 64 位小写 hex 令牌
   * @param {object} options.fixtureData           briefing-latest 包络里的 data
   * @param {string} [options.refreshedHeadline]   手动刷新成功后的 headline
   * @param {Array} [options.initialTodos]
   */
  constructor(options) {
    if (!TOKEN_RE.test(options.token || '')) {
      throw new Error('MockBackend 需要 64 位小写 hex 令牌');
    }
    this.token = options.token;
    this.fixtureData = deepClone(options.fixtureData);
    this.refreshedHeadline = options.refreshedHeadline || '冒烟测试：手动刷新后的简报';
    this.latest = deepClone(options.fixtureData);
    this.todos = Array.isArray(options.initialTodos) ? deepClone(options.initialTodos) : [];
    this.nextTodoId = this.todos.reduce((max, todo) => Math.max(max, todo.id || 0), 0) + 1;
    this.nextJobId = 42;
    this.jobs = new Map();
    this.forceNextConflict = false;
    this.failNextJob = false;
    this.requests = [];
    this.server = http.createServer((req, res) => this._handle(req, res));
    this.port = null;
  }

  async listen(port = 0) {
    await new Promise((resolve, reject) => {
      this.server.once('error', reject);
      this.server.listen(port, '127.0.0.1', () => resolve());
    });
    this.port = this.server.address().port;
    return this.port;
  }

  async close() {
    await new Promise((resolve) => {
      if (typeof this.server.closeAllConnections === 'function') this.server.closeAllConnections();
      this.server.close(() => resolve());
    });
  }

  get baseUrl() {
    return `http://127.0.0.1:${this.port}`;
  }

  _handle(req, res) {
    const chunks = [];
    let size = 0;
    let aborted = false;
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > MAX_BODY_BYTES) {
        aborted = true;
        this._sendJson(res, 400, errorEnvelope('INVALID_REQUEST', '请求体过大'));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      if (aborted) return;
      const rawBody = Buffer.concat(chunks).toString('utf8');
      const record = {
        method: req.method,
        url: req.url,
        headers: { ...req.headers },
        hasOrigin: Object.prototype.hasOwnProperty.call(req.headers, 'origin'),
        origin: req.headers.origin,
        hasToken: Object.prototype.hasOwnProperty.call(req.headers, 'x-briefing-token'),
        token: req.headers['x-briefing-token'],
        body: rawBody,
      };
      this.requests.push(record);
      try {
        this._route(req, res, record);
      } catch (err) {
        this._sendJson(res, 500, errorEnvelope('INTERNAL_ERROR', `模拟后端内部错误：${err.message}`));
      }
    });
  }

  _sendJson(res, status, body) {
    if (res.writableEnded) return;
    const payload = Buffer.from(JSON.stringify(body), 'utf8');
    res.writeHead(status, {
      'Content-Type': 'application/json; charset=utf-8',
      'Content-Length': payload.length,
    });
    res.end(payload);
  }

  _parseJson(record) {
    if (!record.body) return { empty: true, value: null };
    try {
      return { empty: false, value: JSON.parse(record.body) };
    } catch {
      return { error: true };
    }
  }

  _route(req, res, record) {
    const url = new URL(record.url, 'http://127.0.0.1');
    const pathname = url.pathname;
    const method = req.method || 'GET';

    // 与控制端一样：任何带 Origin 的请求一律 403（契约要求，先于鉴权）。
    if (record.hasOrigin) {
      this._sendJson(res, 403, errorEnvelope('FORBIDDEN', '跨来源请求被拒绝'));
      return;
    }

    // 冒烟测试控制端点（不属于契约 API）
    if (pathname === '/__mock/force-conflict' && method === 'POST') {
      this.forceNextConflict = true;
      this._sendJson(res, 200, { ok: true, data: { forceNextConflict: true } });
      return;
    }
    if (pathname === '/__mock/state' && method === 'GET') {
      this._sendJson(res, 200, {
        ok: true,
        data: { todos: this.todos, latest: this.latest, forceNextConflict: this.forceNextConflict },
      });
      return;
    }
    if (pathname === '/__mock/set-latest' && method === 'POST') {
      const parsed = this._parseJson(record);
      if (
        parsed.error ||
        parsed.empty ||
        !parsed.value ||
        typeof parsed.value !== 'object' ||
        !parsed.value.latest ||
        typeof parsed.value.latest !== 'object'
      ) {
        this._sendJson(res, 400, { ok: false, error: '需要 { "latest": {...} }' });
        return;
      }
      this.latest = deepClone(parsed.value.latest);
      this._sendJson(res, 200, { ok: true, data: { updated: true } });
      return;
    }
    if (pathname === '/__mock/set-todos' && method === 'POST') {
      const parsed = this._parseJson(record);
      if (
        parsed.error ||
        parsed.empty ||
        !parsed.value ||
        typeof parsed.value !== 'object' ||
        !Array.isArray(parsed.value.todos)
      ) {
        this._sendJson(res, 400, { ok: false, error: '需要 { "todos": [...] }' });
        return;
      }
      this.todos = deepClone(parsed.value.todos);
      this.nextTodoId =
        this.todos.reduce((max, todo) => Math.max(max, Number.isInteger(todo && todo.id) ? todo.id : 0), 0) + 1;
      this._sendJson(res, 200, { ok: true, data: { updated: true, count: this.todos.length } });
      return;
    }

    if (pathname === '/api/health' && method === 'GET') {
      this._sendJson(res, 200, envelope({ status: 'ready', api_version: 1 }));
      return;
    }

    if (!pathname.startsWith('/api/')) {
      this._sendJson(res, 404, errorEnvelope('NOT_FOUND', '资源不存在'));
      return;
    }

    if (record.token !== this.token) {
      this._sendJson(res, 401, errorEnvelope('UNAUTHORIZED', '令牌缺失或无效'));
      return;
    }

    if (pathname === '/api/briefing/latest' && method === 'GET') {
      this._sendJson(res, 200, envelope(deepClone(this.latest)));
      return;
    }

    if (pathname === '/api/briefing/generate' && method === 'POST') {
      const parsed = this._parseJson(record);
      if (parsed.error) {
        this._sendJson(res, 400, errorEnvelope('INVALID_REQUEST', '请求 JSON 无效'));
        return;
      }
      if (!parsed.empty) {
        const value = parsed.value;
        if (value === null || typeof value !== 'object' || Array.isArray(value) || Object.keys(value).length > 0) {
          this._sendJson(res, 400, errorEnvelope('INVALID_REQUEST', '生成请求体必须为空对象'));
          return;
        }
      }
      const active = [...this.jobs.values()].some(
        (job) => job.status === 'queued' || job.status === 'running',
      );
      if (this.forceNextConflict) {
        this.forceNextConflict = false;
        this._sendJson(res, 409, errorEnvelope('GENERATION_IN_PROGRESS', '已有生成任务正在进行，请稍候'));
        return;
      }
      if (active) {
        this._sendJson(res, 409, errorEnvelope('GENERATION_IN_PROGRESS', '已有生成任务正在进行，请稍候'));
        return;
      }
      const job = {
        id: this.nextJobId++,
        date: '2026-12-29',
        slot: null,
        trigger: 'manual',
        status: 'queued',
        created_at: plus8(-8),
        finished_at: null,
        error: null,
        _polls: 0,
        _fail: this.failNextJob,
      };
      this.failNextJob = false;
      this.jobs.set(job.id, job);
      this._sendJson(res, 202, envelope({ job_id: job.id, status: 'queued' }));
      return;
    }

    const jobMatch = /^\/api\/briefing\/jobs\/(\d+)$/.exec(pathname);
    if (jobMatch && method === 'GET') {
      const job = this.jobs.get(Number(jobMatch[1]));
      if (!job) {
        this._sendJson(res, 404, errorEnvelope('NOT_FOUND', '任务不存在'));
        return;
      }
      this._advanceJob(job);
      this._sendJson(res, 200, envelope(this._publicJob(job)));
      return;
    }

    if (pathname === '/api/todos' && method === 'GET') {
      this._sendJson(res, 200, envelope(deepClone(this.todos)));
      return;
    }

    if (pathname === '/api/todos' && method === 'POST') {
      const parsed = this._parseJson(record);
      if (parsed.error || parsed.empty) {
        this._sendJson(res, 400, errorEnvelope('INVALID_REQUEST', '请求 JSON 无效'));
        return;
      }
      const input = parsed.value;
      if (input === null || typeof input !== 'object' || Array.isArray(input)) {
        this._sendJson(res, 400, errorEnvelope('INVALID_REQUEST', '请求格式无效'));
        return;
      }
      const keys = Object.keys(input);
      if (keys.some((key) => key !== 'text' && key !== 'due_date')) {
        this._sendJson(res, 400, errorEnvelope('INVALID_REQUEST', '请求包含不支持的字段'));
        return;
      }
      if (typeof input.text !== 'string' || input.text.trim().length === 0) {
        this._sendJson(res, 400, errorEnvelope('INVALID_REQUEST', '待办内容不能为空'));
        return;
      }
      let dueDate = null;
      if (Object.prototype.hasOwnProperty.call(input, 'due_date')) {
        if (input.due_date !== null && !isValidDate(input.due_date)) {
          this._sendJson(res, 400, errorEnvelope('INVALID_REQUEST', '截止日期格式应为 YYYY-MM-DD'));
          return;
        }
        dueDate = input.due_date;
      }
      const todo = {
        id: this.nextTodoId++,
        text: input.text.trim(),
        done: false,
        due_date: dueDate,
        created_at: plus8(0),
        updated_at: plus8(0),
      };
      this.todos.push(todo);
      this._sendJson(res, 201, envelope(deepClone(todo)));
      return;
    }

    const todoMatch = /^\/api\/todos\/(\d+)$/.exec(pathname);
    if (todoMatch && (method === 'PATCH' || method === 'DELETE')) {
      const id = Number(todoMatch[1]);
      const index = this.todos.findIndex((todo) => todo.id === id);
      if (index === -1) {
        this._sendJson(res, 404, errorEnvelope('NOT_FOUND', '待办不存在'));
        return;
      }
      if (method === 'DELETE') {
        this.todos.splice(index, 1);
        this._sendJson(res, 200, envelope({ id, deleted: true }));
        return;
      }
      const parsed = this._parseJson(record);
      if (parsed.error || parsed.empty) {
        this._sendJson(res, 400, errorEnvelope('INVALID_REQUEST', '请求 JSON 无效'));
        return;
      }
      const patch = parsed.value;
      if (patch === null || typeof patch !== 'object' || Array.isArray(patch)) {
        this._sendJson(res, 400, errorEnvelope('INVALID_REQUEST', '请求格式无效'));
        return;
      }
      const keys = Object.keys(patch);
      if (keys.length === 0) {
        this._sendJson(res, 400, errorEnvelope('INVALID_REQUEST', '至少需要修改一项内容'));
        return;
      }
      if (keys.some((key) => key !== 'text' && key !== 'done' && key !== 'due_date')) {
        this._sendJson(res, 400, errorEnvelope('INVALID_REQUEST', '请求包含不支持的字段'));
        return;
      }
      const next = { ...this.todos[index] };
      if (keys.includes('text')) {
        if (typeof patch.text !== 'string' || patch.text.trim().length === 0) {
          this._sendJson(res, 400, errorEnvelope('INVALID_REQUEST', '待办内容不能为空'));
          return;
        }
        next.text = patch.text.trim();
      }
      if (keys.includes('done')) {
        if (typeof patch.done !== 'boolean') {
          this._sendJson(res, 400, errorEnvelope('INVALID_REQUEST', 'done 必须是布尔值'));
          return;
        }
        next.done = patch.done;
      }
      if (keys.includes('due_date')) {
        if (patch.due_date !== null && !isValidDate(patch.due_date)) {
          this._sendJson(res, 400, errorEnvelope('INVALID_REQUEST', '截止日期格式应为 YYYY-MM-DD'));
          return;
        }
        next.due_date = patch.due_date;
      }
      next.updated_at = plus8(60);
      this.todos[index] = next;
      this._sendJson(res, 200, envelope(deepClone(next)));
      return;
    }

    this._sendJson(res, 404, errorEnvelope('NOT_FOUND', '资源不存在'));
  }

  _publicJob(job) {
    const { _polls, _fail, ...rest } = job;
    return deepClone(rest);
  }

  _advanceJob(job) {
    if (job.status === 'succeeded' || job.status === 'failed') return;
    job._polls += 1;
    if (job._polls === 1) {
      job.status = 'running';
      return;
    }
    if (job._polls < 2) return;

    // 第二次轮询时结束任务
    if (job._fail) {
      const finishedAt = plus8(97);
      job.status = 'failed';
      job.finished_at = finishedAt;
      job.error = '离线生成失败（模拟）';
      if (this.latest.briefing) {
        this.latest.is_stale = true;
        this.latest.last_attempt = { status: 'failed', finished_at: finishedAt, error: job.error };
      } else {
        this.latest.is_stale = false;
        this.latest.last_attempt = { status: 'failed', finished_at: finishedAt, error: job.error };
      }
      return;
    }

    const finishedAt = plus8(0);
    const previous = this.latest.briefing ? deepClone(this.latest.briefing) : null;
    if (previous) {
      const nextBriefing = {
        ...previous,
        slot: null,
        status: 'ready',
        generated_at: finishedAt,
        headline: this.refreshedHeadline,
      };
      if (previous.weather) {
        nextBriefing.weather = { ...previous.weather, updated_at: plus8(-6) };
      }
      this.latest = {
        briefing: nextBriefing,
        is_stale: false,
        last_attempt: { status: 'succeeded', finished_at: finishedAt, error: null },
      };
    } else {
      // 极端情况：无快照时借用 fixture 生成一份
      const fallback = deepClone(this.fixtureData.briefing);
      fallback.slot = null;
      fallback.generated_at = finishedAt;
      fallback.headline = this.refreshedHeadline;
      this.latest = {
        briefing: fallback,
        is_stale: false,
        last_attempt: { status: 'succeeded', finished_at: finishedAt, error: null },
      };
    }
    job.status = 'succeeded';
    job.finished_at = finishedAt;
    job.error = null;
  }
}

module.exports = { MockBackend, envelope, errorEnvelope, plus8 };
