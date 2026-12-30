'use strict';

/**
 * 本地 Java 后端 HTTP 客户端（仅主进程使用）。
 *
 * 设计要点：
 * - 只用 Node 原生 node:http，不依赖 fetch/undici，避免隐式附带 Origin / Referer 等头；
 * - 令牌只放在 X-Briefing-Token 请求头里，不进入 URL，不进入返回值/错误消息；
 * - 统一解析 { schema_version, data, error } 包络，所有方法都 resolve 为
 *   { ok: true, data } 或 { ok: false, error: { code, message } }，不向调用方抛异常。
 */

const http = require('node:http');

const DEFAULT_TIMEOUT_MS = 8000;
const HEALTH_TIMEOUT_MS = 1500;
const MAX_RESPONSE_BYTES = 5 * 1024 * 1024;
const MAX_ERROR_MESSAGE_LENGTH = 500;

function fail(code, message) {
  return { ok: false, error: { code, message } };
}

function normalizeMessage(message, fallback) {
  if (typeof message !== 'string' || message.trim().length === 0) return fallback;
  const trimmed = message.trim();
  return trimmed.length > MAX_ERROR_MESSAGE_LENGTH
    ? `${trimmed.slice(0, MAX_ERROR_MESSAGE_LENGTH)}…`
    : trimmed;
}

function validateId(id) {
  if (!Number.isInteger(id) || id < 1) {
    return fail('INVALID_REQUEST', '无效的 ID');
  }
  return null;
}

/**
 * 解析统一包络。纯函数，便于单测。
 * @param {number} statusCode
 * @param {string} rawBody
 * @returns {{ok: true, data: any} | {ok: false, error: {code: string, message: string}}}
 */
function parseEnvelopeResponse(statusCode, rawBody) {
  const is2xx = statusCode >= 200 && statusCode < 300;
  let json;
  try {
    json = JSON.parse(rawBody);
  } catch {
    if (is2xx) {
      return fail('INVALID_RESPONSE', '后端返回了无法解析的数据');
    }
    return fail('HTTP_ERROR', `后端请求失败（HTTP ${statusCode}）`);
  }

  if (json === null || typeof json !== 'object' || Array.isArray(json)) {
    return fail(is2xx ? 'INVALID_RESPONSE' : 'HTTP_ERROR', '后端返回了无法识别的响应');
  }

  const { error, data, schema_version: schemaVersion } = json;

  // 错误包络：无论 HTTP 状态码如何，只要带合法 error 对象就按错误返回。
  if (error !== null && error !== undefined) {
    if (typeof error === 'object' && typeof error.code === 'string' && typeof error.message === 'string') {
      return fail(
        error.code,
        normalizeMessage(error.message, is2xx ? '后端返回了错误' : `后端请求失败（HTTP ${statusCode}）`),
      );
    }
    return fail(is2xx ? 'INVALID_RESPONSE' : 'HTTP_ERROR', '后端返回了无法识别的错误');
  }

  if (schemaVersion !== 1) {
    return fail(is2xx ? 'INVALID_RESPONSE' : 'HTTP_ERROR', '后端响应版本不受支持');
  }

  if (!is2xx) {
    return fail('HTTP_ERROR', `后端请求失败（HTTP ${statusCode}）`);
  }

  if (error !== null || data === null || data === undefined) {
    return fail('INVALID_RESPONSE', '后端返回了无法识别的响应');
  }

  return { ok: true, data };
}

class ApiClient {
  /**
   * @param {object} options
   * @param {string} [options.host]
   * @param {number} [options.port]             静态端口（单测用）
   * @param {string} [options.token]           静态令牌（单测用）
   * @param {() => number} [options.getPort]    动态端口（后端重启后仍可用）
   * @param {() => string|null} [options.getToken]
   * @param {number} [options.timeoutMs]
   * @param {number} [options.maxResponseBytes]
   */
  constructor(options = {}) {
    this.host = options.host || '127.0.0.1';
    const staticPort = options.port;
    const staticToken = options.token;
    this._getPort = typeof options.getPort === 'function' ? options.getPort : () => staticPort;
    this._getToken = typeof options.getToken === 'function' ? options.getToken : () => staticToken;
    this.timeoutMs = Number.isFinite(options.timeoutMs) ? options.timeoutMs : DEFAULT_TIMEOUT_MS;
    this.maxResponseBytes = Number.isFinite(options.maxResponseBytes)
      ? options.maxResponseBytes
      : MAX_RESPONSE_BYTES;
  }

  /**
   * 发起一次 API 请求，永不 reject。
   * @param {string} method
   * @param {string} apiPath  以 /api/ 开头的路径
   * @param {{body?: any, auth?: boolean, timeoutMs?: number}} [opts]
   */
  request(method, apiPath, opts = {}) {
    return new Promise((resolve) => {
      let settled = false;
      let timer = null;
      let req = null;

      const finish = (result) => {
        if (settled) return;
        settled = true;
        if (timer) {
          clearTimeout(timer);
          timer = null;
        }
        resolve(result);
      };

      try {
        const auth = opts.auth !== false;
        const port = this._getPort();
        const token = auth ? this._getToken() : null;

        if (!Number.isInteger(port) || port < 1 || port > 65535) {
          finish(fail('BACKEND_UNAVAILABLE', '本地简报服务尚未就绪'));
          return;
        }
        if (auth && (typeof token !== 'string' || token.length === 0)) {
          finish(fail('BACKEND_UNAVAILABLE', '本地简报服务尚未就绪'));
          return;
        }
        if (typeof apiPath !== 'string' || !apiPath.startsWith('/api/')) {
          finish(fail('INVALID_REQUEST', '无效的接口路径'));
          return;
        }

        let payload;
        if (opts.body !== undefined) {
          payload = JSON.stringify(opts.body);
        }
        const payloadBuffer = payload === undefined ? null : Buffer.from(payload, 'utf8');

        const headers = {
          Accept: 'application/json',
        };
        if (auth) {
          headers['X-Briefing-Token'] = token;
        }
        if (payloadBuffer) {
          headers['Content-Type'] = 'application/json; charset=utf-8';
          headers['Content-Length'] = String(payloadBuffer.length);
        }
        // 注意：这里绝不设置 Origin / Referer；契约规定带 Origin 的 /api/* 一律 403。

        const timeoutMs = Number.isFinite(opts.timeoutMs) ? opts.timeoutMs : this.timeoutMs;

        req = http.request(
          {
            host: this.host,
            port,
            path: apiPath,
            method,
            headers,
            agent: false,
          },
          (res) => {
            const chunks = [];
            let total = 0;
            res.on('data', (chunk) => {
              if (settled) return;
              total += chunk.length;
              if (total > this.maxResponseBytes) {
                res.destroy();
                finish(fail('INVALID_RESPONSE', '后端响应数据过大'));
                return;
              }
              chunks.push(chunk);
            });
            res.on('end', () => {
              if (settled) return;
              const raw = Buffer.concat(chunks).toString('utf8');
              finish(parseEnvelopeResponse(res.statusCode || 0, raw));
            });
            res.on('error', () => {
              finish(fail('BACKEND_UNAVAILABLE', '读取本地简报服务响应失败'));
            });
            res.on('aborted', () => {
              finish(fail('BACKEND_UNAVAILABLE', '本地简报服务响应被中断'));
            });
          },
        );

        timer = setTimeout(() => {
          const err = new Error('timeout');
          err.code = 'ETIMEDOUT';
          try {
            req.destroy(err);
          } catch {
            /* ignore */
          }
          finish(fail('BACKEND_TIMEOUT', '本地简报服务响应超时'));
        }, Math.max(1, timeoutMs));

        req.on('error', (err) => {
          if (err && err.code === 'ETIMEDOUT') {
            finish(fail('BACKEND_TIMEOUT', '本地简报服务响应超时'));
            return;
          }
          const suffix = err && typeof err.code === 'string' ? `（${err.code}）` : '';
          finish(fail('BACKEND_UNAVAILABLE', `无法连接本地简报服务${suffix}`));
        });

        if (payloadBuffer) {
          req.end(payloadBuffer);
        } else {
          req.end();
        }
      } catch (err) {
        if (req) {
          try {
            req.destroy();
          } catch {
            /* ignore */
          }
        }
        finish(fail('BACKEND_UNAVAILABLE', '本地简报服务请求失败'));
      }
    });
  }

  // ---- 接口封装 ----

  checkHealth(opts = {}) {
    return this.request('GET', '/api/health', {
      auth: false,
      timeoutMs: Number.isFinite(opts.timeoutMs) ? opts.timeoutMs : HEALTH_TIMEOUT_MS,
    });
  }

  getLatestBriefing() {
    return this.request('GET', '/api/briefing/latest');
  }

  generateBriefing() {
    return this.request('POST', '/api/briefing/generate', { body: {} });
  }

  getJob(id) {
    const invalid = validateId(id);
    if (invalid) return Promise.resolve(invalid);
    return this.request('GET', `/api/briefing/jobs/${id}`);
  }

  listTodos() {
    return this.request('GET', '/api/todos');
  }

  createTodo(payload) {
    return this.request('POST', '/api/todos', { body: payload });
  }

  updateTodo(id, patch) {
    const invalid = validateId(id);
    if (invalid) return Promise.resolve(invalid);
    return this.request('PATCH', `/api/todos/${id}`, { body: patch });
  }

  deleteTodo(id) {
    const invalid = validateId(id);
    if (invalid) return Promise.resolve(invalid);
    return this.request('DELETE', `/api/todos/${id}`);
  }
}

module.exports = {
  ApiClient,
  parseEnvelopeResponse,
  DEFAULT_TIMEOUT_MS,
  HEALTH_TIMEOUT_MS,
  MAX_RESPONSE_BYTES,
};
