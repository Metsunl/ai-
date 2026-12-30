import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const {
  CHANNELS,
  NOTIFICATION_TITLE,
  NOTIFICATION_FALLBACK_BODY,
  registerIpcHandlers,
  buildReadyNotification,
  validateCreateTodoInput,
  validateTodoPatch,
  isValidDateString,
} = require('../lib/ipc-handlers.js');

const INVOKE_CHANNELS = Object.values(CHANNELS).filter(
  (channel) => channel !== CHANNELS.BACKEND_STATUS_EVENT && channel !== CHANNELS.WINDOW_SHOWN_EVENT,
);

function setup(overrides = {}) {
  const calls = {
    api: [],
    openExternal: [],
    notify: [],
    hideWindow: 0,
    retry: 0,
    openLogs: 0,
    getPreferences: 0,
    savePreferences: 0,
    recordClick: 0,
  };
  const defaultApi = {
    getLatestBriefing: async (...args) => {
      calls.api.push(['getLatestBriefing', ...args]);
      return { ok: true, data: { briefing: null, is_stale: false, last_attempt: null } };
    },
    generateBriefing: async (...args) => {
      calls.api.push(['generateBriefing', ...args]);
      return { ok: true, data: { job_id: 42, status: 'queued' } };
    },
    getJob: async (...args) => {
      calls.api.push(['getJob', ...args]);
      return { ok: true, data: { id: args[0], status: 'running' } };
    },
    listTodos: async (...args) => {
      calls.api.push(['listTodos', ...args]);
      return { ok: true, data: [] };
    },
    createTodo: async (...args) => {
      calls.api.push(['createTodo', ...args]);
      return { ok: true, data: { id: 3, text: args[0] && args[0].text, done: false, due_date: null } };
    },
    updateTodo: async (...args) => {
      calls.api.push(['updateTodo', ...args]);
      return { ok: true, data: { id: args[0], ...args[1] } };
    },
    deleteTodo: async (...args) => {
      calls.api.push(['deleteTodo', ...args]);
      return { ok: true, data: { id: args[0], deleted: true } };
    },
  };

  const api = { ...defaultApi, ...(overrides.api || {}) };
  const backend = {
    status: { state: 'ready', message: '本地服务已就绪', seq: 3 },
    retry: async () => {
      calls.retry += 1;
      return { state: 'ready', message: '本地服务已就绪', seq: 7 };
    },
    ...(overrides.backend || {}),
  };

  const deps = {
    api,
    backend,
    openExternal: async (url) => {
      calls.openExternal.push(url);
      if (overrides.openExternalThrows) throw new Error('open failed');
    },
    showWindow: () => {},
    hideWindow: () => {
      calls.hideWindow += 1;
    },
    notify: async (note) => {
      calls.notify.push(note);
      if (overrides.notifyThrows) throw new Error('notify failed');
      return overrides.notifyResult !== undefined ? overrides.notifyResult : true;
    },
    openLogs: async () => {
      calls.openLogs += 1;
      if (overrides.openLogsThrows) throw new Error('open logs failed');
      return overrides.openLogsResult !== undefined ? overrides.openLogsResult : true;
    },
    getPreferences: () => {
      calls.getPreferences += 1;
      return {
        onboarded: false,
        topics: ['ai'],
        topicCatalog: [{ id: 'ai', label: 'AI 与大模型' }],
      };
    },
    savePreferences: (input) => {
      calls.savePreferences += 1;
      return { ok: true, data: { onboarded: true, topics: input.topics } };
    },
    recordNewsClick: (input) => {
      calls.recordClick += 1;
      return { ok: true, data: { recorded: Boolean(input && input.title) } };
    },
    isTrusted:
      overrides.isTrusted ||
      ((event) => Boolean(event && event.sender === 'trusted')),
  };

  const ipcMain = {
    handlers: new Map(),
    handle(channel, listener) {
      this.handlers.set(channel, listener);
    },
  };
  registerIpcHandlers(ipcMain, deps);
  const invoke = (channel, ...args) => ipcMain.handlers.get(channel)({ sender: 'trusted' }, ...args);
  const invokeRaw = (channel, event, ...args) => ipcMain.handlers.get(channel)(event, ...args);
  return { calls, ipcMain, deps, invoke, invokeRaw };
}

test('ipc: 注册全部业务通道，且不含事件推送通道', () => {
  const { ipcMain } = setup();
  const registered = [...ipcMain.handlers.keys()].sort();
  assert.equal(registered.length, 16);
  assert.deepEqual(registered, [...INVOKE_CHANNELS].sort());
  assert.ok(registered.includes(CHANNELS.OPEN_LOGS));
  assert.equal(CHANNELS.OPEN_LOGS, 'app:openLogs');
  assert.equal(registered.includes(CHANNELS.BACKEND_STATUS_EVENT), false);
  assert.equal(registered.includes(CHANNELS.WINDOW_SHOWN_EVENT), false);
});

test('ipc: 简报与任务通道透传 ApiClient 结果', async () => {
  const { calls, invoke } = setup();
  assert.deepEqual(await invoke(CHANNELS.LATEST), {
    ok: true,
    data: { briefing: null, is_stale: false, last_attempt: null },
  });
  assert.deepEqual(await invoke(CHANNELS.GENERATE), { ok: true, data: { job_id: 42, status: 'queued' } });
  assert.deepEqual(await invoke(CHANNELS.JOB, 42), { ok: true, data: { id: 42, status: 'running' } });
  assert.deepEqual(await invoke(CHANNELS.TODOS_LIST), { ok: true, data: [] });

  assert.deepEqual(calls.api, [
    ['getLatestBriefing'],
    ['generateBriefing'],
    ['getJob', 42],
    ['listTodos'],
  ]);
});

test('ipc: 受保护通道拒绝来自未知页面的调用', async () => {
  const { calls, invokeRaw } = setup();
  for (const channel of INVOKE_CHANNELS) {
    const foreign = await invokeRaw(channel, { sender: 'evil-webview' });
    assert.deepEqual(foreign, {
      ok: false,
      error: { code: 'FORBIDDEN', message: '拒绝来自未知页面的请求' },
    });
    const missing = await invokeRaw(channel, undefined);
    assert.equal(missing.ok, false);
    assert.equal(missing.error.code, 'FORBIDDEN');
  }
  assert.equal(calls.api.length, 0);
  assert.equal(calls.openExternal.length, 0);
  assert.equal(calls.notify.length, 0);
  assert.equal(calls.hideWindow, 0);
  assert.equal(calls.retry, 0);
  assert.equal(calls.openLogs, 0);

  // isTrusted 自身抛错时同样拒绝
  const throwing = setup({
    isTrusted: () => {
      throw new Error('boom');
    },
  });
  const rejected = await throwing.invokeRaw(CHANNELS.LATEST, { sender: 'trusted' });
  assert.equal(rejected.error.code, 'FORBIDDEN');
});

test('ipc: 待办创建校验（非空、字段白名单、日期合法）', async () => {
  const { calls, invoke } = setup();

  assert.deepEqual(await invoke(CHANNELS.TODOS_CREATE, { text: '  写周报  ' }), {
    ok: true,
    data: { id: 3, text: '写周报', done: false, due_date: null },
  });
  assert.deepEqual(calls.api.at(-1), ['createTodo', { text: '写周报' }]);
  assert.equal('due_date' in calls.api.at(-1)[1], false);

  await invoke(CHANNELS.TODOS_CREATE, { text: '带日期', due_date: '2026-12-29' });
  assert.deepEqual(calls.api.at(-1), ['createTodo', { text: '带日期', due_date: '2026-12-29' }]);

  await invoke(CHANNELS.TODOS_CREATE, { text: '清除日期', due_date: null });
  assert.deepEqual(calls.api.at(-1), ['createTodo', { text: '清除日期', due_date: null }]);

  const before = calls.api.length;
  const invalidInputs = [
    undefined,
    null,
    '写周报',
    [],
    {},
    { text: '' },
    { text: '   ' },
    { text: 123 },
    { text: 'ok', done: false },
    { text: 'ok', done: true },
    { text: 'ok', extra: 1 },
    { text: 'ok', due_date: '2026-02-31' },
    { text: 'ok', due_date: '2026-13-01' },
    { text: 'ok', due_date: '2026/12/29' },
    { text: 'ok', due_date: 20261229 },
    { text: 'ok', due_date: '2026-12-29T00:00:00+08:00' },
    { text: 'ok', due_date: '' },
  ];
  for (const input of invalidInputs) {
    const res = await invoke(CHANNELS.TODOS_CREATE, input);
    assert.equal(res.ok, false, `应拒绝 ${JSON.stringify(input)}`);
    assert.equal(res.error.code, 'INVALID_REQUEST');
  }
  assert.equal(calls.api.length, before, '非法输入不得触达后端');
});

test('ipc: 待办更新校验（ID、空补丁、字段类型与白名单）', async () => {
  const { calls, invoke } = setup();

  assert.deepEqual(await invoke(CHANNELS.TODOS_UPDATE, 5, { done: true }), {
    ok: true,
    data: { id: 5, done: true },
  });
  assert.deepEqual(calls.api.at(-1), ['updateTodo', 5, { done: true }]);

  await invoke(CHANNELS.TODOS_UPDATE, 5, { text: '  新标题  ' });
  assert.deepEqual(calls.api.at(-1), ['updateTodo', 5, { text: '新标题' }]);

  await invoke(CHANNELS.TODOS_UPDATE, 5, { due_date: null });
  assert.deepEqual(calls.api.at(-1), ['updateTodo', 5, { due_date: null }]);

  await invoke(CHANNELS.TODOS_UPDATE, 5, { text: '全部', done: false, due_date: '2026-12-30' });
  assert.deepEqual(calls.api.at(-1), ['updateTodo', 5, { text: '全部', done: false, due_date: '2026-12-30' }]);

  const before = calls.api.length;
  for (const badId of [0, -1, 1.5, '5', null, undefined, NaN]) {
    const res = await invoke(CHANNELS.TODOS_UPDATE, badId, { done: true });
    assert.equal(res.ok, false);
    assert.equal(res.error.code, 'INVALID_REQUEST');
  }
  for (const badPatch of [
    undefined,
    null,
    [],
    'done',
    {},
    { unknown: 1 },
    { text: '' },
    { text: '   ' },
    { text: 5 },
    { text: null },
    { done: 'true' },
    { done: 1 },
    { done: null },
    { due_date: '2026-02-30' },
    { due_date: 'tomorrow' },
    { due_date: 123 },
    { text: 'ok', extra: true },
    { due_date: null, unknown: 1 },
  ]) {
    const res = await invoke(CHANNELS.TODOS_UPDATE, 5, badPatch);
    assert.equal(res.ok, false, `应拒绝补丁 ${JSON.stringify(badPatch)}`);
    assert.equal(res.error.code, 'INVALID_REQUEST');
  }
  assert.equal(calls.api.length, before, '非法更新不得触达后端');
});

test('ipc: 待办删除校验 ID', async () => {
  const { calls, invoke } = setup();
  assert.deepEqual(await invoke(CHANNELS.TODOS_DELETE, 9), { ok: true, data: { id: 9, deleted: true } });
  assert.deepEqual(calls.api.at(-1), ['deleteTodo', 9]);
  const before = calls.api.length;
  for (const badId of [0, -3, 2.5, '9', null, undefined]) {
    const res = await invoke(CHANNELS.TODOS_DELETE, badId);
    assert.equal(res.ok, false);
    assert.equal(res.error.code, 'INVALID_REQUEST');
  }
  assert.equal(calls.api.length, before);
});

test('ipc: 外链只放行 http/https，其他协议返回失败且不调用系统打开', async () => {
  const { calls, invoke } = setup();
  const blocked = [
    'javascript:alert(1)',
    'JavaScript:alert(1)',
    'file:///C:/Windows/System32/calc.exe',
    'ms-msdt:/id PCWDiagnostic',
    'data:text/html,<h1>x</h1>',
    'mailto:a@b.com',
    'ftp://example.com/x',
    'vbscript:msgbox(1)',
    'about:blank',
    'chrome://settings',
    '\\\\server\\share\\file',
    '',
    '   ',
    null,
    undefined,
    123,
    {},
  ];
  for (const url of blocked) {
    const res = await invoke(CHANNELS.OPEN_EXTERNAL, url);
    assert.deepEqual(
      res,
      { ok: false, error: { code: 'INVALID_URL', message: '出于安全考虑，仅支持打开 http 或 https 链接' } },
      `应拒绝 ${String(url)}`,
    );
  }
  assert.equal(calls.openExternal.length, 0);

  const okHttps = await invoke(CHANNELS.OPEN_EXTERNAL, 'https://example.com/news/desktop-notes');
  assert.deepEqual(okHttps, { ok: true, data: { opened: true } });
  const okHttp = await invoke(CHANNELS.OPEN_EXTERNAL, '  HTTP://EXAMPLE.COM/Path?q=1  ');
  assert.deepEqual(okHttp, { ok: true, data: { opened: true } });
  assert.deepEqual(calls.openExternal, ['https://example.com/news/desktop-notes', 'http://example.com/Path?q=1']);
});

test('ipc: shell.openExternal 异常时返回 OPEN_FAILED', async () => {
  const { invoke } = setup({ openExternalThrows: true });
  const res = await invoke(CHANNELS.OPEN_EXTERNAL, 'https://example.com/');
  assert.deepEqual(res, { ok: false, error: { code: 'OPEN_FAILED', message: '无法打开链接' } });
});

test('ipc: 系统通知标题固定为“简报已更新”，正文简短且无 headline 时有兜底', async () => {
  const { calls, invoke } = setup();
  assert.equal(NOTIFICATION_TITLE, '简报已更新');
  assert.equal(NOTIFICATION_FALLBACK_BODY, '最新简报已生成，点击查看。');

  const plain = await invoke(CHANNELS.NOTIFY_READY, undefined);
  assert.deepEqual(plain, { ok: true, data: { shown: true } });
  assert.deepEqual(calls.notify.at(-1), {
    title: '简报已更新',
    body: '最新简报已生成，点击查看。',
  });

  await invoke(CHANNELS.NOTIFY_READY, { headline: '  早报：开源工具与\n AI 应用迎来更新  ' });
  assert.deepEqual(calls.notify.at(-1), {
    title: '简报已更新',
    body: '最新简报：早报：开源工具与 AI 应用迎来更新',
  });

  await invoke(CHANNELS.NOTIFY_READY, { headline: 123 });
  assert.equal(calls.notify.at(-1).body, NOTIFICATION_FALLBACK_BODY);

  const longHeadline = '长'.repeat(100);
  const built = buildReadyNotification({ headline: longHeadline });
  assert.equal(built.title, '简报已更新');
  assert.ok(built.body.startsWith('最新简报：'));
  assert.ok(built.body.endsWith('…'));
  assert.ok(built.body.length <= '最新简报：'.length + 61);

  const hidden = setup({ notifyResult: false });
  assert.deepEqual(await hidden.invoke(CHANNELS.NOTIFY_READY, { headline: 'x' }), {
    ok: true,
    data: { shown: false },
  });

  const failing = setup({ notifyThrows: true });
  const failed = await failing.invoke(CHANNELS.NOTIFY_READY, { headline: 'x' });
  assert.equal(failed.ok, false);
  assert.equal(failed.error.code, 'INTERNAL_ERROR');
});

test('ipc: 后端状态、重试与隐藏窗口通道', async () => {
  const { calls, invoke } = setup();
  assert.deepEqual(await invoke(CHANNELS.BACKEND_STATUS), {
    ok: true,
    data: { state: 'ready', message: '本地服务已就绪', seq: 3 },
  });
  assert.deepEqual(await invoke(CHANNELS.RETRY_BACKEND), {
    ok: true,
    data: { state: 'ready', message: '本地服务已就绪', seq: 7 },
  });
  assert.equal(calls.retry, 1);
  assert.deepEqual(await invoke(CHANNELS.HIDE_WINDOW), { ok: true, data: { hidden: true } });
  assert.equal(calls.hideWindow, 1);
});

test('ipc: 本地内容偏好与点击记录通道', async () => {
  const { calls, invoke } = setup();
  assert.deepEqual(await invoke(CHANNELS.PREFERENCES_GET), {
    ok: true,
    data: {
      onboarded: false,
      topics: ['ai'],
      topicCatalog: [{ id: 'ai', label: 'AI 与大模型' }],
    },
  });
  assert.deepEqual(await invoke(CHANNELS.PREFERENCES_SET, { topics: ['ai', 'dev'] }), {
    ok: true,
    data: { onboarded: true, topics: ['ai', 'dev'] },
  });
  assert.deepEqual(await invoke(CHANNELS.RECORD_NEWS_CLICK, { title: '标题' }), {
    ok: true,
    data: { recorded: true },
  });
  assert.equal(calls.getPreferences, 1);
  assert.equal(calls.savePreferences, 1);
  assert.equal(calls.recordClick, 1);
});

test('ipc: openLogs 只调用主进程日志能力，失败统一为 LOG_OPEN_FAILED', async () => {
  const okCase = setup();
  assert.deepEqual(await okCase.invoke(CHANNELS.OPEN_LOGS), { ok: true, data: { opened: true } });
  assert.equal(okCase.calls.openLogs, 1);

  const throwing = setup({ openLogsThrows: true });
  assert.deepEqual(await throwing.invoke(CHANNELS.OPEN_LOGS), {
    ok: false,
    error: { code: 'LOG_OPEN_FAILED', message: '无法打开日志文件' },
  });
  assert.equal(throwing.calls.openLogs, 1);

  const falsy = setup({ openLogsResult: false });
  assert.deepEqual(await falsy.invoke(CHANNELS.OPEN_LOGS), {
    ok: false,
    error: { code: 'LOG_OPEN_FAILED', message: '无法打开日志文件' },
  });

  // 未受信任来源被拦截，不会触发主进程打开日志
  const forbidden = await throwing.invokeRaw(CHANNELS.OPEN_LOGS, { sender: 'evil' });
  assert.deepEqual(forbidden, {
    ok: false,
    error: { code: 'FORBIDDEN', message: '拒绝来自未知页面的请求' },
  });
  assert.equal(throwing.calls.openLogs, 1);

  // 未注入能力时安全失败
  const base = setup();
  const ipcMain = {
    handlers: new Map(),
    handle(channel, listener) {
      this.handlers.set(channel, listener);
    },
  };
  registerIpcHandlers(ipcMain, { ...base.deps, openLogs: undefined });
  const res = await ipcMain.handlers.get(CHANNELS.OPEN_LOGS)({ sender: 'trusted' });
  assert.deepEqual(res, { ok: false, error: { code: 'LOG_OPEN_FAILED', message: '无法打开日志文件' } });
});

test('ipc: 处理函数抛错或返回非法结构时兜底为 INTERNAL_ERROR', async () => {
  const throwing = setup({
    api: {
      listTodos: async () => {
        throw new Error('unexpected');
      },
      getLatestBriefing: async () => undefined,
      generateBriefing: async () => ({ ok: true }),
      getJob: async () => ({ ok: false, error: { code: '' } }),
      updateTodo: async () => ({ ok: false, error: { code: 'GENERATION_IN_PROGRESS', message: '冲突' } }),
    },
  });
  assert.equal((await throwing.invoke(CHANNELS.TODOS_LIST)).error.code, 'INTERNAL_ERROR');
  assert.equal((await throwing.invoke(CHANNELS.LATEST)).error.code, 'INTERNAL_ERROR');
  assert.deepEqual(await throwing.invoke(CHANNELS.GENERATE), { ok: true, data: null });
  assert.equal((await throwing.invoke(CHANNELS.JOB, 1)).error.code, 'INTERNAL_ERROR');
  assert.deepEqual(await throwing.invoke(CHANNELS.TODOS_UPDATE, 1, { done: true }), {
    ok: false,
    error: { code: 'GENERATION_IN_PROGRESS', message: '冲突' },
  });
});

test('ipc: 校验辅助函数', () => {
  assert.equal(isValidDateString('2026-12-29'), true);
  assert.equal(isValidDateString('2024-02-29'), true);
  assert.equal(isValidDateString('2026-02-29'), false);
  assert.equal(isValidDateString('2026-02-31'), false);
  assert.equal(isValidDateString('2026-00-10'), false);
  assert.equal(isValidDateString('2026-12-00'), false);
  assert.equal(isValidDateString('2026-12-32'), false);
  assert.equal(isValidDateString('2026-1-1'), false);
  assert.equal(isValidDateString('0000-01-01'), false);
  assert.equal(isValidDateString(20261229), false);
  assert.equal(isValidDateString(null), false);

  assert.equal(Boolean(validateCreateTodoInput({ text: '  x ' }).value), true);
  assert.equal(validateCreateTodoInput({ text: '  x ' }).value.text, 'x');
  assert.equal(Boolean(validateTodoPatch({ done: true }).value), true);
  assert.equal(validateTodoPatch({ due_date: null }).value.due_date, null);
  assert.equal(Boolean(validateTodoPatch({}).error), true);
});
