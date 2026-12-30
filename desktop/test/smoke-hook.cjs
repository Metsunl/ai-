'use strict';

/**
 * 集成冒烟测试钩子（只在 BRIEFING_SMOKE_TEST=1 时由 main.js 加载）。
 *
 * 它在真实的 Electron 渲染进程里驱动界面，验证：
 * - 首屏简报渲染（日期/天气/AQI/标题/新闻/数据源三态/生成时间）；
 * - preload 暴露面与安全边界（无 Node/Electron/token；外链拒绝危险协议）；
 * - 待办的新增、空输入校验、勾选完成、内联编辑、删除（经真实 IPC → 主进程 → 后端）；
 * - 立即刷新：409 冲突提示（模拟后端时）、job 轮询、完成后重新加载 latest/todos、提示更新；
 * - 后端不可用场景（scenario=backend-down）：非白屏降级界面与重试入口。
 *
 * 结果写入 BRIEFING_SMOKE_RESULT_FILE，同时在标准输出打印 SMOKE_TEST_PASSED /
 * SMOKE_TEST_FAILED 标记，供 test/run-smoke.cjs 判断。
 */

const fs = require('node:fs');
const http = require('node:http');
const path = require('node:path');

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

function envFlag(name) {
  const value = process.env[name];
  return value === '1' || value === 'true';
}

function parseJsonEnv(name) {
  const raw = process.env[name];
  if (!raw) return null;
  try {
    return JSON.parse(raw);
  } catch {
    return null;
  }
}

function postJson(url, body) {
  return new Promise((resolve, reject) => {
    const payload = Buffer.from(JSON.stringify(body || {}), 'utf8');
    const req = http.request(
      url,
      {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'Content-Length': payload.length,
        },
        timeout: 5000,
      },
      (res) => {
        const chunks = [];
        res.on('data', (chunk) => chunks.push(chunk));
        res.on('end', () => resolve({ status: res.statusCode, body: Buffer.concat(chunks).toString('utf8') }));
      },
    );
    req.on('timeout', () => req.destroy(new Error('control request timeout')));
    req.on('error', reject);
    req.end(payload);
  });
}

// 在渲染进程内读取一份结构化 UI 快照（纯读取，不修改界面）。
const READ_UI_SCRIPT = `(() => {
  const q = (id) => document.getElementById(id);
  const text = (id) => { const node = q(id); return node ? (node.textContent || '').trim() : ''; };
  const qtext = (sel) => { const node = document.querySelector(sel); return node ? (node.textContent || '').trim() : ''; };
  const all = (sel) => Array.from(document.querySelectorAll(sel));
  const btn = q('refresh-button');
  return {
    bootstrapped: document.documentElement.dataset.bootstrapped === 'true',
    headline: text('briefing-heading'),
    eveningReminderHidden: q('evening-todo-reminder') ? q('evening-todo-reminder').hidden : true,
    eveningReminderText: text('evening-todo-reminder-text'),
    eveningReminderTone: q('evening-todo-reminder') ? (q('evening-todo-reminder').dataset.tone || '') : '',
    date: text('briefing-date'),
    slot: text('briefing-slot'),
    generated: text('briefing-generated'),
    temp: qtext('[data-testid="weather-temp"]'),
    aqi: qtext('[data-testid="aqi-value"]'),
    weatherState: q('weather-panel') ? (q('weather-panel').dataset.state || '') : '',
    weatherText: q('weather-panel') ? (q('weather-panel').textContent || '').trim() : '',
    briefingViewHidden: q('briefing-view').hidden,
    emptyViewHidden: q('empty-view').hidden,
    emptyTitle: text('empty-title'),
    emptyDetail: text('empty-detail'),
    emptyErrorHidden: q('empty-error').hidden,
    emptyError: text('empty-error'),
    emptyGeneratingHidden: q('empty-generating').hidden,
    emptyGeneratingText: text('empty-generating-text'),
    staleHidden: q('stale-banner').hidden,
    staleText: (q('stale-banner').textContent || '').trim(),
    refreshingHidden: q('refreshing-banner').hidden,
    refreshingText: (q('refreshing-banner').textContent || '').trim(),
    errorHidden: q('briefing-error').hidden,
    errorText: text('briefing-error-text'),
    fatalHidden: q('fatal-state').hidden,
    fatalTitle: ((document.querySelector('#fatal-state .state-title') || {}).textContent || '').trim(),
    fatalDetail: text('fatal-detail'),
    retryDisabled: q('retry-backend-button').disabled,
    openLogsPresent: Boolean(q('open-logs-button')),
    openLogsDisabled: q('open-logs-button') ? q('open-logs-button').disabled : null,
    openLogsText: text('open-logs-button'),
    startupHidden: q('startup-state').hidden,
    workspaceHidden: q('workspace').hidden,
    newsTitles: all('[data-testid="news-title"]').map((n) => (n.textContent || '').trim()),
    newsSources: all('[data-testid="news-source"]').map((n) => (n.textContent || '').trim()),
    sourceChips: all('[data-testid="source-chip"]').map((n) => ({
      status: n.dataset.status || '',
      name: ((n.querySelector('.source-name') || {}).textContent || '').trim(),
      text: ((n.querySelector('.source-text') || {}).textContent || '').trim(),
    })),
    todoItems: all('[data-testid="todo-item"]').map((li) => {
      const checkbox = li.querySelector('[data-testid="todo-checkbox"]');
      const textNode = li.querySelector('[data-testid="todo-text"]');
      return {
        id: li.dataset.todoId || '',
        done: li.dataset.done === 'true',
        pending: li.classList.contains('pending'),
        editing: li.classList.contains('editing'),
        text: textNode ? (textNode.textContent || '') : '',
        checked: Boolean(checkbox && checkbox.checked),
        checkboxDisabled: Boolean(checkbox && checkbox.disabled),
      };
    }),
    todoEmptyHidden: q('todo-empty').hidden,
    todoErrorHidden: q('todo-error').hidden,
    todoErrorText: text('todo-error-text'),
    formErrorHidden: q('todo-form-error').hidden,
    formErrorText: text('todo-form-error'),
    todoInputValue: q('todo-input').value,
    todoAddDisabled: q('todo-add').disabled,
    todoCountText: text('todos-count'),
    footer: text('footer-status-text'),
    refreshDisabled: btn.disabled,
    refreshLabel: text('refresh-label'),
    refreshBusy: btn.classList.contains('busy'),
    toasts: all('#toast-region .toast').map((n) => (n.textContent || '').trim()),
    bodyTextLength: (document.body.innerText || '').trim().length,
  };
})()`;

function attach(context) {
  const app = context.app;
  const getWindow = context.getWindow;
  const quit = context.quit;

  const scenario = process.env.BRIEFING_SMOKE_SCENARIO || 'happy';
  const resultFile = process.env.BRIEFING_SMOKE_RESULT_FILE || '';
  const checks = [];
  let finished = false;

  const log = (line) => {
    try {
      process.stdout.write(`[smoke] ${line}\n`);
    } catch {
      /* ignore */
    }
  };

  function assert(condition, message) {
    if (!condition) throw new Error(`断言失败：${message}`);
  }

  function record(name) {
    checks.push(name);
    log(`PASS ${name}`);
  }

  async function finish(ok, error) {
    if (finished) return;
    finished = true;
    const message = error ? (error && error.stack ? error.stack : String(error)) : null;
    const payload = { ok, scenario, checks, error: message, at: new Date().toISOString() };
    if (resultFile) {
      try {
        fs.mkdirSync(path.dirname(resultFile), { recursive: true });
        fs.writeFileSync(resultFile, JSON.stringify(payload, null, 2), 'utf8');
      } catch {
        /* ignore */
      }
    }
    if (!ok && resultFile) {
      try {
        const win = getWindow();
        if (win && !win.isDestroyed()) {
          const image = await Promise.race([win.webContents.capturePage(), sleep(1500).then(() => null)]);
          if (image && !image.isEmpty()) {
            fs.writeFileSync(`${resultFile}.fail.png`, image.toPNG());
          }
        }
      } catch {
        /* ignore */
      }
    }
    log(ok ? 'SMOKE_TEST_PASSED' : `SMOKE_TEST_FAILED: ${error && error.message ? error.message : error}`);
    await sleep(120);
    if (typeof quit === 'function') {
      try {
        await quit(ok ? 0 : 1);
        return;
      } catch {
        /* fallthrough */
      }
    }
    app.exit(ok ? 0 : 1);
  }

  async function exec(script) {
    const win = getWindow();
    if (!win || win.isDestroyed()) throw new Error('主窗口不存在或已销毁');
    return win.webContents.executeJavaScript(script, true);
  }

  const readUi = () => exec(READ_UI_SCRIPT);

  // 可选：设置 BRIEFING_SMOKE_SCREENSHOT_DIR 时保存各状态截图，便于人工检查观感。
  const screenshotDir = process.env.BRIEFING_SMOKE_SCREENSHOT_DIR || '';
  async function capture(name) {
    if (!screenshotDir) return;
    try {
      const win = getWindow();
      if (!win || win.isDestroyed()) return;
      const image = await win.webContents.capturePage();
      fs.mkdirSync(screenshotDir, { recursive: true });
      fs.writeFileSync(path.join(screenshotDir, `${name}.png`), image.toPNG());
    } catch {
      /* 截图失败不影响测试结果 */
    }
  }

  async function waitFor(description, probe, options = {}) {
    const timeoutMs = options.timeoutMs || 15000;
    const intervalMs = options.intervalMs || 100;
    const deadline = Date.now() + timeoutMs;
    let lastError = null;
    for (;;) {
      try {
        const value = await probe();
        if (value) return value;
      } catch (err) {
        lastError = err;
      }
      if (Date.now() >= deadline) {
        throw new Error(`等待超时（${timeoutMs}ms）：${description}${lastError ? `；最后错误：${lastError.message}` : ''}`);
      }
      await sleep(intervalMs);
    }
  }

  async function waitToastsWithout(text, timeoutMs) {
    await waitFor(
      `toast 提示「${text}」消失`,
      async () => {
        const snap = await readUi();
        return snap.toasts.some((t) => t.includes(text)) ? null : true;
      },
      { timeoutMs: timeoutMs || 7000, intervalMs: 120 },
    );
  }

  // -------------------------------------------------------------------------
  // 打包运行时断言（仅 BRIEFING_SMOKE_EXPECT_PACKAGED=1 时启用）
  // -------------------------------------------------------------------------

  function verifyPackagedRuntime(label, expectedOffline, options = {}) {
    const info = typeof context.getRuntimeInfo === 'function' ? context.getRuntimeInfo() : null;
    assert(info && info.isPackaged === true, `打包自测要求 app.isPackaged=true：${JSON.stringify(info)}`);
    const resources = info.resourcesPath;
    assert(typeof resources === 'string' && resources.length > 0, '缺少 process.resourcesPath');
    const expectedJava = path.join(resources, 'jre', 'bin', 'java.exe');
    const expectedJar = path.join(resources, 'server', 'briefing-server-0.1.0.jar');
    const expectedFixtures = path.join(resources, 'data', 'fixtures');
    const expectedPrompt = options.expectedPrompt || path.join(resources, 'prompts', 'morning.txt');
    const promptSource = options.promptLabel || 'bundled resources';

    assert(info.serverJar === expectedJar, `serverJar 应来自 bundled resources：${info.serverJar}`);
    assert(info.fixturesDir === expectedFixtures, `fixturesDir 应来自 bundled resources：${info.fixturesDir}`);
    assert(info.promptPath === expectedPrompt, `promptPath 应来自 ${promptSource}：${info.promptPath}`);
    assert(path.isAbsolute(info.promptPath), `runtimeInfo.promptPath 应为绝对路径：${info.promptPath}`);
    assert(info.javaPath === expectedJava, `javaPath 应为 bundled JRE：${info.javaPath}`);
    assert(info.cwd === resources, `打包期 cwd 应为 resourcesPath：${info.cwd}`);
    assert(!info.cwd.includes('app.asar'), `cwd 不应指向 app.asar：${info.cwd}`);
    assert(!info.serverJar.includes('app.asar'), `serverJar 不应位于 app.asar：${info.serverJar}`);

    const resourceFiles = [
      ['server jar', expectedJar],
      ['fixture briefing-latest.json', path.join(expectedFixtures, 'briefing-latest.json')],
      ['bundled java.exe', expectedJava],
    ];
    if (!options.skipPromptExists) resourceFiles.push(['prompt morning.txt', expectedPrompt]);
    for (const [name, file] of resourceFiles) {
      assert(fs.existsSync(file), `打包资源不存在（${name}）：${file}`);
    }

    const launch = typeof context.getLastLaunchInfo === 'function' ? context.getLastLaunchInfo() : null;
    assert(launch, '尚未记录 Java 子进程启动信息');
    assert(launch.javaPath === expectedJava, `实际启动未使用 bundled JRE：${launch.javaPath}`);
    assert(launch.serverJar === expectedJar, `实际启动未使用 bundled server jar：${launch.serverJar}`);
    assert(launch.fixturesDir === expectedFixtures, `实际启动未使用 bundled fixtures：${launch.fixturesDir}`);
    assert(launch.promptPath === expectedPrompt, `传给子进程的 prompt 路径不符（应为 ${expectedPrompt}）：${launch.promptPath}`);
    assert(path.isAbsolute(launch.promptPath), `launchInfo.promptPath 应为绝对路径：${launch.promptPath}`);
    assert(launch.offline === expectedOffline, `子进程 offline 应为 ${expectedOffline}，实际 ${launch.offline}`);
    assert(launch.cwd === resources, `子进程 cwd 应为 resourcesPath：${launch.cwd}`);
    assert(Array.isArray(launch.args) && launch.args[0] === '-jar' && launch.args[1] === expectedJar, `子进程参数应指向 bundled jar：${JSON.stringify(launch.args)}`);
    assert(!Object.keys(launch).some((key) => /token/i.test(key)), '启动诊断信息不得包含令牌字段');
    record(label);
  }

  // -------------------------------------------------------------------------
  // 场景一：正常闭环（mock 或真实 Java 后端）
  // -------------------------------------------------------------------------

  async function runHappy() {
    const expected = parseJsonEnv('BRIEFING_SMOKE_EXPECT') || {};
    const lenient = envFlag('BRIEFING_SMOKE_LENIENT_INITIAL');
    const refreshedHeadline = process.env.BRIEFING_SMOKE_REFRESHED_HEADLINE || '';
    const requireRefreshSuccess = envFlag('BRIEFING_SMOKE_REQUIRE_REFRESH_SUCCESS');
    const controlUrl = process.env.BRIEFING_SMOKE_CONTROL_URL || '';
    const secret = process.env.BRIEFING_SMOKE_SECRET || '';

    // 1. 等待首屏渲染
    const ui = await waitFor(
      '首屏简报渲染完成',
      async () => {
        const snap = await readUi();
        return snap.fatalHidden && !snap.workspaceHidden && !snap.briefingViewHidden && snap.headline ? snap : null;
      },
      { timeoutMs: 60000, intervalMs: 150 },
    );
    record('首屏渲染出简报（非白屏）');

    if (envFlag('BRIEFING_SMOKE_EXPECT_PACKAGED')) {
      verifyPackagedRuntime('打包运行时使用 bundled JRE/server/fixtures/prompts 且 cwd=resources', true);
    }

    assert(ui.bootstrapped === true, '页面应完成引导（dataset.bootstrapped）');
    if (!lenient) {
      if (expected.headline) {
        assert(ui.headline === expected.headline, `headline 应为「${expected.headline}」，实际「${ui.headline}」`);
      }
      assert(ui.slot === '晨报', `slot 标签应为“晨报”，实际“${ui.slot}”`);
      assert(ui.date === '2026年12月29日', `日期应显示 2026年12月29日，实际 ${ui.date}`);
      assert(ui.generated.includes('2026-12-29 08:00:31'), `生成时间应包含 2026-12-29 08:00:31，实际 ${ui.generated}`);
      if (expected.tempText) assert(ui.temp === expected.tempText, `温度应为 ${expected.tempText}，实际 ${ui.temp}`);
      if (expected.aqiText) assert(ui.aqi === expected.aqiText, `AQI 应为 ${expected.aqiText}，实际 ${ui.aqi}`);
      assert(ui.staleHidden === true, '正常简报不应显示旧快照警告');
      assert(ui.refreshingHidden === true, '正常简报不应显示“正在刷新”横幅');
      assert(ui.footer.includes('08:00:31'), `底部状态应显示更新时间，实际 ${ui.footer}`);
      if (expected.firstNewsTitle) {
        assert(
          ui.newsTitles[0] === expected.firstNewsTitle,
          `首条新闻标题应为「${expected.firstNewsTitle}」，实际「${ui.newsTitles[0]}」`,
        );
      }
      assert(ui.newsTitles.length >= 2, `应渲染至少 2 条新闻，实际 ${ui.newsTitles.length}`);
      assert(ui.newsSources.includes('Hacker News'), '新闻应显示来源 Hacker News');
      assert(ui.todoEmptyHidden === false, '空待办应显示空状态提示');

      const statuses = new Set(ui.sourceChips.map((c) => c.status));
      assert(
        statuses.has('ok') && statuses.has('empty') && statuses.has('error'),
        `数据源应同时渲染 ok/empty/error 三态，实际 ${JSON.stringify(ui.sourceChips)}`,
      );
      const okChip = ui.sourceChips.find((c) => c.status === 'ok');
      const emptyChip = ui.sourceChips.find((c) => c.status === 'empty');
      const errorChip = ui.sourceChips.find((c) => c.status === 'error');
      assert(okChip.text.includes('正常') && okChip.text.includes('5'), `ok 数据源文案异常：${okChip.text}`);
      assert(emptyChip.text.includes('无内容'), `empty 数据源文案异常：${emptyChip.text}`);
      assert(
        errorChip.text.includes('异常') && errorChip.text.includes('timeout'),
        `error 数据源文案异常：${errorChip.text}`,
      );
      record('简报内容正确：日期/天气/AQI/标题/新闻/来源/数据源三态/生成时间');
    } else {
      assert(ui.headline.length > 0, '应渲染非空 headline');
      assert(ui.date.length > 0 && ui.slot.length > 0 && ui.generated.length > 0, '应渲染日期/slot/生成时间');
      assert(ui.newsTitles.length >= 1, '应渲染至少 1 条新闻');
      assert(ui.sourceChips.length >= 1, '应渲染至少 1 个数据源状态');
      assert(ui.weatherState === 'available' || ui.weatherText.includes('天气暂不可用'), '天气区域应有内容');
      record('真实后端首屏简报已渲染（宽松断言）');
    }

    // 2. preload 暴露面与进程隔离
    const bridge = await exec(`(() => {
      const api = window.briefing || {};
      return {
        keys: Object.keys(api).sort(),
        allFunctions: Object.keys(api).every((k) => typeof api[k] === 'function'),
        hasRequire: typeof window.require !== 'undefined',
        hasProcess: typeof window.process !== 'undefined',
        hasModule: typeof window.module !== 'undefined',
        hasIpcRenderer: 'ipcRenderer' in window,
        tokenishKey: Object.keys(api).some((k) => /token|secret|ipc|http/i.test(k)),
      };
    })()`);
    const expectedKeys = [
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
    ].sort();
    assert(JSON.stringify(bridge.keys) === JSON.stringify(expectedKeys), `window.briefing 暴露键不符：${JSON.stringify(bridge.keys)}`);
    assert(bridge.allFunctions === true, 'window.briefing 的值应全部为函数');
    assert(
      bridge.hasRequire === false && bridge.hasProcess === false && bridge.hasModule === false && bridge.hasIpcRenderer === false,
      `渲染进程不应能访问 Node/Electron 原始能力：${JSON.stringify(bridge)}`,
    );
    assert(bridge.tokenishKey === false, 'window.briefing 不应暴露 token/ipc/http 相关成员');
    record('preload 暴露有限 API，渲染进程无 Node/Electron/token 权限');

    const latestRes = await exec('window.briefing.getLatestBriefing()');
    assert(
      latestRes && latestRes.ok === true && latestRes.data && latestRes.data.briefing,
      `getLatestBriefing 应返回简报：${JSON.stringify(latestRes)}`,
    );
    assert(latestRes.data.briefing.headline === ui.headline, '桥接 API 返回的 headline 应与页面一致');
    record('window.briefing.getLatestBriefing() 经主进程代理返回统一包络');

    const leak = await exec(`(() => {
      const secret = ${JSON.stringify(secret)};
      let htmlHas = false;
      let storageHas = false;
      try { htmlHas = secret ? document.documentElement.outerHTML.includes(secret) : false; } catch (e) {}
      try { storageHas = secret ? JSON.stringify(window.localStorage).includes(secret) : false; } catch (e) {}
      return { htmlHas, storageHas, globals: Object.keys(window).filter((k) => /token|secret/i.test(k)) };
    })()`);
    if (secret) {
      assert(leak.htmlHas === false && leak.storageHas === false, '页面 DOM/localStorage 中出现令牌');
      assert(!JSON.stringify(latestRes).includes(secret), '桥接返回数据中出现令牌');
    }
    assert(leak.globals.length === 0, `window 上不应出现 token 相关全局变量：${JSON.stringify(leak.globals)}`);
    record('页面与桥接返回值中未发现令牌');

    const blockedUrls = [
      'javascript:alert(1)',
      'file:///C:/Windows/System32/calc.exe',
      'ms-msdt:/id PCWDiagnostic',
      'data:text/html,<b>x</b>',
      'mailto:a@b.com',
      'ftp://example.com/a',
    ];
    for (const bad of blockedUrls) {
      const res = await exec(`window.briefing.openExternal(${JSON.stringify(bad)})`);
      assert(
        res && res.ok === false && res.error && res.error.code === 'INVALID_URL',
        `openExternal 应拒绝 ${bad}：${JSON.stringify(res)}`,
      );
    }
    record('openExternal 拒绝全部非 http/https 协议');

    const notifyRes = await exec('window.briefing.notifyReady({ headline: "冒烟测试：简报已更新" })');
    assert(
      notifyRes && notifyRes.ok === true && notifyRes.data && typeof notifyRes.data.shown === 'boolean',
      `notifyReady 应返回 {ok:true,data:{shown}}：${JSON.stringify(notifyRes)}`,
    );
    await sleep(250);
    record('app:notifyReady 经主进程触发系统通知');

    // 3. 待办：空校验 → 新增 → 勾选完成 → 内联编辑
    await exec(`(() => {
      const input = document.getElementById('todo-input');
      input.value = '   ';
      input.dispatchEvent(new Event('input', { bubbles: true }));
      document.getElementById('todo-add').click();
    })()`);
    await waitFor(
      '空待办输入显示校验错误',
      async () => {
        const snap = await readUi();
        return !snap.formErrorHidden && snap.formErrorText.includes('请输入待办内容') && snap.todoItems.length === 0;
      },
      { timeoutMs: 5000, intervalMs: 80 },
    );
    record('待办空输入校验生效');

    const todoText = '冒烟测试：写周报';
    const editedText = '冒烟测试：写周报（已编辑）';
    await exec(`(() => {
      const input = document.getElementById('todo-input');
      input.value = ${JSON.stringify(todoText)};
      input.dispatchEvent(new Event('input', { bubbles: true }));
      document.getElementById('todo-add').click();
    })()`);
    await waitFor(
      '新增待办出现在列表并清空输入框',
      async () => {
        const snap = await readUi();
        return snap.todoItems.some((t) => t.text === todoText) && snap.todoInputValue === '' && snap.todoAddDisabled === false
          ? snap
          : null;
      },
      { timeoutMs: 10000, intervalMs: 100 },
    );
    record('新增待办并清空输入框');

    await exec(`(() => {
      const item = Array.from(document.querySelectorAll('[data-testid="todo-item"]'))
        .find((li) => ((li.querySelector('[data-testid="todo-text"]') || {}).textContent || '') === ${JSON.stringify(todoText)});
      if (item) item.querySelector('[data-testid="todo-checkbox"]').click();
    })()`);
    await waitFor(
      '勾选待办后界面显示已完成',
      async () => {
        const snap = await readUi();
        const item = snap.todoItems.find((t) => t.text === todoText);
        return item && item.done === true && item.checked === true && item.pending === false && item.checkboxDisabled === false
          ? snap
          : null;
      },
      { timeoutMs: 10000, intervalMs: 100 },
    );
    let todosRes = await exec('window.briefing.listTodos()');
    assert(todosRes && todosRes.ok === true && Array.isArray(todosRes.data), `listTodos 应成功：${JSON.stringify(todosRes)}`);
    let saved = todosRes.data.find((t) => t.text === todoText);
    assert(saved && saved.done === true, `勾选状态应已通过 PATCH 持久化：${JSON.stringify(todosRes.data)}`);
    record('勾选完成（PATCH done）并持久化');

    await exec(`(() => {
      const item = Array.from(document.querySelectorAll('[data-testid="todo-item"]'))
        .find((li) => ((li.querySelector('[data-testid="todo-text"]') || {}).textContent || '') === ${JSON.stringify(todoText)});
      if (item) item.querySelector('[data-testid="todo-edit"]').click();
    })()`);
    await waitFor(
      '进入内联编辑模式',
      async () => (await readUi()).todoItems.some((t) => t.editing),
      { timeoutMs: 5000, intervalMs: 80 },
    );
    await exec(`(() => {
      const input = document.querySelector('.todo-edit-input');
      input.value = ${JSON.stringify(editedText)};
      input.dispatchEvent(new Event('input', { bubbles: true }));
      document.querySelector('[data-testid="todo-save"]').click();
    })()`);
    await waitFor(
      '编辑保存成功',
      async () => {
        const snap = await readUi();
        return snap.todoItems.some((t) => t.text === editedText && t.done === true && !t.editing && !t.pending) ? snap : null;
      },
      { timeoutMs: 10000, intervalMs: 100 },
    );
    todosRes = await exec('window.briefing.listTodos()');
    saved = todosRes.data.find((t) => t.text === editedText);
    assert(saved && saved.done === true, `编辑后的文本应已持久化：${JSON.stringify(todosRes.data)}`);
    record('内联编辑待办（PATCH text）并持久化');

    // 4. 409 冲突提示（仅模拟后端可通过控制端点强制下一次 generate 返回 409）
    if (controlUrl) {
      const ctrl = await postJson(`${controlUrl}/__mock/force-conflict`, {});
      assert(ctrl.status === 200, `设置冲突标记失败：HTTP ${ctrl.status}`);
      await exec("document.getElementById('refresh-button').click()");
      await waitFor(
        '409 冲突提示出现',
        async () => {
          const snap = await readUi();
          return snap.toasts.some((t) => t.includes('已有生成任务正在进行')) ? snap : null;
        },
        { timeoutMs: 5000, intervalMs: 60 },
      );
      await waitFor(
        '冲突后按钮恢复可用',
        async () => {
          const snap = await readUi();
          return snap.refreshDisabled === false && !snap.refreshBusy && snap.refreshLabel.includes('立即刷新') ? snap : null;
        },
        { timeoutMs: 5000, intervalMs: 80 },
      );
      await waitToastsWithout('已有生成任务正在进行', 7000);
      record('generate 返回 409 时显示冲突提示且按钮恢复可用');
    }

    // 5. 正常手动刷新
    await waitFor(
      '进入可手动刷新的稳定状态',
      async () => {
        const snap = await readUi();
        return snap.refreshDisabled === false && snap.refreshingHidden === true ? snap : null;
      },
      { timeoutMs: lenient ? 105000 : 15000, intervalMs: 150 },
    );

    let accepted = false;
    let conflictSeen = false;
    for (let attempt = 0; attempt < 4 && !accepted; attempt += 1) {
      await exec("document.getElementById('refresh-button').click()");
      const outcome = await waitFor(
        '刷新请求被受理或提示冲突',
        async () => {
          const snap = await readUi();
          if (snap.refreshDisabled && snap.refreshLabel.includes('生成中')) return { kind: 'accepted' };
          if (snap.toasts.some((t) => t.includes('已有生成任务正在进行'))) return { kind: 'conflict', snap };
          if (snap.toasts.some((t) => t.includes('触发刷新失败'))) return { kind: 'error', snap };
          return null;
        },
        { timeoutMs: 10000, intervalMs: 60 },
      );
      if (outcome.kind === 'accepted') {
        accepted = true;
        break;
      }
      if (outcome.kind === 'conflict') {
        conflictSeen = true;
        await waitFor(
          '等待已有生成任务结束并回到稳定状态',
          async () => {
            const snap = await readUi();
            return snap.refreshDisabled === false && snap.refreshingHidden === true ? snap : null;
          },
          { timeoutMs: 105000, intervalMs: 200 },
        );
        await waitToastsWithout('已有生成任务正在进行', 7000);
        continue;
      }
      throw new Error(`触发刷新失败：${JSON.stringify(outcome.snap && outcome.snap.toasts)}`);
    }
    assert(accepted, '手动刷新请求未被受理');
    record(conflictSeen ? '已有任务运行时先等待其结束，再成功受理手动刷新' : '点击“立即刷新”后按钮禁用并显示“生成中…”');

    const after = await waitFor(
      '生成完成、重新加载数据并恢复按钮',
      async () => {
        const snap = await readUi();
        return snap.refreshDisabled === false && !snap.refreshBusy ? snap : null;
      },
      { timeoutMs: 105000, intervalMs: 150 },
    );

    if (requireRefreshSuccess) {
      assert(after.staleHidden === true, `刷新应成功，但界面显示旧快照警告：${after.staleText}`);
      assert(after.emptyViewHidden === true && after.briefingViewHidden === false, '刷新成功后应展示简报视图');
    }
    if (refreshedHeadline) {
      assert(after.headline === refreshedHeadline, `刷新后 headline 应为「${refreshedHeadline}」，实际「${after.headline}」`);
      assert(after.slot === '手动刷新', `手动刷新后 slot 标签应为“手动刷新”，实际“${after.slot}”`);
      assert(after.generated.includes('2026-12-29 14:30:08'), `刷新后生成时间应为 2026-12-29 14:30:08，实际 ${after.generated}`);
      assert(after.footer.includes('14:30:08'), `刷新后底部状态应显示 14:30:08，实际 ${after.footer}`);
    }
    if (requireRefreshSuccess) {
      let successToastSeen = after.toasts.some((t) => t.includes('简报已更新'));
      if (!successToastSeen) {
        successToastSeen = await waitFor(
          '“简报已更新”提示出现',
          async () => ((await readUi()).toasts.some((t) => t.includes('简报已更新')) ? true : null),
          { timeoutMs: 2000, intervalMs: 80 },
        ).catch(() => false);
      }
      assert(successToastSeen === true, `刷新成功后应提示“简报已更新”，当前 toasts=${JSON.stringify(after.toasts)}`);
    }
    assert(
      after.todoItems.some((t) => t.text === editedText && t.done === true),
      `刷新后应重新加载待办并保留已有数据：${JSON.stringify(after.todoItems)}`,
    );
    record('刷新成功：job 轮询完成、重新加载 latest/todos、恢复按钮并提示更新');

    // 6. 删除待办
    await exec(`(() => {
      const item = Array.from(document.querySelectorAll('[data-testid="todo-item"]'))
        .find((li) => ((li.querySelector('[data-testid="todo-text"]') || {}).textContent || '') === ${JSON.stringify(editedText)});
      if (item) item.querySelector('[data-testid="todo-delete"]').click();
    })()`);
    await waitFor(
      '删除待办后列表为空并显示空状态',
      async () => {
        const snap = await readUi();
        return snap.todoItems.length === 0 && snap.todoEmptyHidden === false ? snap : null;
      },
      { timeoutMs: 10000, intervalMs: 100 },
    );
    const finalTodos = await exec('window.briefing.listTodos()');
    assert(
      finalTodos && finalTodos.ok === true && Array.isArray(finalTodos.data) && finalTodos.data.length === 0,
      `删除后后端待办应为空：${JSON.stringify(finalTodos)}`,
    );
    record('删除待办并同步后端');
  }

  // -------------------------------------------------------------------------
  // 场景二：后端不可用（降级界面 + 重试入口）
  // -------------------------------------------------------------------------

  async function runBackendDown() {
    const ui = await waitFor(
      '后端不可用降级界面出现',
      async () => {
        const snap = await readUi();
        return !snap.fatalHidden &&
          snap.workspaceHidden === true &&
          snap.fatalDetail.length > 0 &&
          snap.retryDisabled === false
          ? snap
          : null;
      },
      { timeoutMs: 20000, intervalMs: 100 },
    );
    assert(ui.fatalTitle === '后端不可用', `降级标题应为“后端不可用”，实际“${ui.fatalTitle}”`);
    assert(ui.bodyTextLength > 10, '降级界面不应为空白');
    assert(ui.startupHidden === true, '降级时不应继续显示启动面板');
    assert(ui.openLogsPresent === true, '失败面板缺少“查看日志”按钮');
    assert(ui.openLogsDisabled === false, '“查看日志”按钮应可点击');
    assert(ui.openLogsText.includes('查看日志'), `“查看日志”按钮文案不符：${ui.openLogsText}`);
    await capture('09-backend-down');
    record('后端不可用时显示明确降级界面（非白屏），包含“重试”和“查看日志”入口');

    // “查看日志”：点击按钮与直接调用 preload API 都应成功；烟雾测试下不拉起外部编辑器，只创建日志文件。
    const dataDir = process.env.BRIEFING_DATA_DIR || '';
    const logPath = dataDir ? path.join(dataDir, 'logs', 'server.log') : '';
    await exec("document.getElementById('open-logs-button').click()");
    if (logPath) {
      await waitFor(
        '点击“查看日志”后创建 server.log',
        async () => fs.existsSync(logPath),
        { timeoutMs: 4000, intervalMs: 80 },
      );
    }
    const logsRes = await exec('window.briefing.openLogs()');
    assert(
      logsRes && logsRes.ok === true && logsRes.data && logsRes.data.opened === true,
      `window.briefing.openLogs() 应返回 {ok:true,data:{opened:true}}：${JSON.stringify(logsRes)}`,
    );
    if (logPath) {
      assert(fs.existsSync(logPath), `日志文件应存在：${logPath}`);
      const logText = fs.readFileSync(logPath, 'utf8');
      const token = process.env.BRIEFING_LOCAL_TOKEN || '';
      if (token) assert(!logText.includes(token), '日志文件中不得出现本地令牌');
    }
    record('“查看日志”按钮/API 创建日志文件并返回成功（自动化测试不弹窗）');

    await exec("document.getElementById('retry-backend-button').click()");
    await sleep(150);
    const during = await readUi();
    assert(during.fatalHidden === false || during.startupHidden === false, '点击重试后应显示启动中或后端不可用界面');
    await waitFor(
      '重试后仍显示后端不可用且可再次重试',
      async () => {
        const snap = await readUi();
        return !snap.fatalHidden &&
          snap.fatalTitle === '后端不可用' &&
          snap.fatalDetail.length > 0 &&
          snap.retryDisabled === false
          ? snap
          : null;
      },
      { timeoutMs: 20000, intervalMs: 100 },
    );
    record('点击“重试”会重新尝试启动后端，失败后仍可再次重试');
  }

  // -------------------------------------------------------------------------
  // 场景三：逐一切换 latest fixture，验证所有展示状态（模拟后端）
  // -------------------------------------------------------------------------

  async function runStates() {
    const fixtures = parseJsonEnv('BRIEFING_SMOKE_FIXTURES') || {};
    const controlUrl = process.env.BRIEFING_SMOKE_CONTROL_URL || '';
    assert(controlUrl.length > 0, 'states 场景需要 BRIEFING_SMOKE_CONTROL_URL');
    for (const key of ['ready', 'stale', 'running', 'evening', 'manual', 'empty', 'failed-no-snapshot', 'running-no-snapshot']) {
      assert(fixtures[key] && typeof fixtures[key] === 'object', `states 场景缺少 fixture：${key}`);
    }

    const setLatestRaw = async (data) => {
      const res = await postJson(`${controlUrl}/__mock/set-latest`, { latest: data });
      assert(res.status === 200, `设置 latest 失败：HTTP ${res.status} ${res.body}`);
    };
    const setLatest = (key) => setLatestRaw(fixtures[key]);
    const setTodos = async (todos) => {
      const res = await postJson(`${controlUrl}/__mock/set-todos`, { todos });
      assert(res.status === 200, `设置待办列表失败：HTTP ${res.status} ${res.body}`);
    };
    const reload = () => {
      const win = getWindow();
      assert(win && !win.isDestroyed(), '窗口不存在');
      win.webContents.reload();
    };
    const waitState = (description, probe, timeoutMs) =>
      waitFor(
        description,
        async () => {
          const snap = await readUi();
          return snap.bootstrapped ? probe(snap) : null;
        },
        { timeoutMs: timeoutMs || 8000, intervalMs: 100 },
      );

    const initialSnap = await waitFor(
      'states：初始 ready 渲染完成',
      async () => {
        const snap = await readUi();
        return snap.bootstrapped && !snap.briefingViewHidden && snap.headline ? snap : null;
      },
      { timeoutMs: 30000, intervalMs: 150 },
    );
    // 非晚报（晨报）不显示晚报待办提醒
    assert(
      initialSnap.eveningReminderHidden === true && initialSnap.eveningReminderText === '',
      `非晚报不应显示待办提醒：${JSON.stringify({ hidden: initialSnap.eveningReminderHidden, text: initialSnap.eveningReminderText })}`,
    );

    // 1) stale：旧快照 + 失败提示 + 原 generated_at + AQI 暂无
    await setLatest('stale');
    reload();
    let snap = await waitState('stale 状态', (s) => (!s.staleHidden && s.headline && s.slot === '晨报' ? s : null));
    assert(snap.staleText.includes('本次更新失败，当前显示的是上一份简报'), `stale 提示文案不符：${snap.staleText}`);
    assert(snap.staleText.includes('LLM 返回无法解析'), `stale 应展示失败原因：${snap.staleText}`);
    assert(snap.generated.includes('2026-12-29 08:00:31'), `stale 应保留旧 generated_at：${snap.generated}`);
    assert(snap.aqi === '暂无', `AQI 不可用时应显示“暂无”而不是 0，实际：${snap.aqi}`);
    assert(snap.weatherState === 'available', 'stale 中天气可用，应正常显示天气');
    assert(snap.footer.includes('上次更新失败'), `stale 底部状态应为上次更新失败：${snap.footer}`);
    assert(snap.refreshDisabled === false, 'stale 状态应允许立即刷新');
    assert(snap.refreshingHidden === true, 'stale 不应显示刷新中横幅');
    assert(snap.newsTitles.length === 1, 'stale 应保留旧快照的 1 条新闻');
    assert(snap.headline === fixtures.stale.briefing.headline, 'stale 应展示旧快照 headline');
    await capture('01-stale');
    record('状态 stale：显示“本次更新失败，当前显示的是上一份简报”、失败原因、旧生成时间，AQI 显示“暂无”');

    // 2) running（有快照 + 正在刷新）：刷新横幅 + 旧内容保留 + 自动轮询恢复
    await setLatest('running');
    reload();
    snap = await waitState('running（有快照）状态', (s) => (!s.refreshingHidden && s.headline && s.refreshDisabled ? s : null));
    assert(snap.refreshingText.includes('正在刷新简报'), `刷新横幅应显示“正在刷新简报…”：${snap.refreshingText}`);
    assert(snap.headline === fixtures.running.briefing.headline, '刷新期间应保留旧快照 headline');
    assert(snap.generated.includes('2026-12-29 08:00:31'), '刷新期间应保留旧 generated_at');
    assert(snap.staleHidden === true, '有快照且 running 时不应显示失败警告');
    assert(snap.refreshLabel.includes('生成中') && snap.refreshBusy === true, '刷新期间按钮应禁用并显示“生成中…”');
    assert(snap.footer.includes('正在刷新'), `刷新期间底部状态应提示正在刷新：${snap.footer}`);
    await capture('02-refreshing');
    await setLatest('ready');
    snap = await waitState(
      'running 通过自动轮询恢复为 ready',
      (s) =>
        s.refreshingHidden &&
        s.headline === fixtures.ready.briefing.headline &&
        s.refreshDisabled === false &&
        s.footer.includes('更新于 08:00:31')
          ? s
          : null,
      8000,
    );
    record('状态 running（有快照）：显示“正在刷新简报…”，按钮禁用，随后自动轮询恢复为最新简报');

    // 3) evening：天气不可用 + 晚报 + 晚报待办提醒（本地模板，依据待办完成数）
    const eveningTodos = [
      {
        id: 1,
        text: '准备周报',
        done: false,
        due_date: '2026-12-29',
        created_at: '2026-12-29T08:10:00+08:00',
        updated_at: '2026-12-29T08:10:00+08:00',
      },
      {
        id: 2,
        text: '整理会议纪要',
        done: true,
        due_date: null,
        created_at: '2026-12-29T08:20:00+08:00',
        updated_at: '2026-12-29T09:00:00+08:00',
      },
    ];
    await setTodos(eveningTodos);
    await setLatest('evening');
    reload();
    snap = await waitState(
      'evening 状态（含晚报待办提醒）',
      (s) => (s.headline === fixtures.evening.briefing.headline && !s.briefingViewHidden && !s.eveningReminderHidden ? s : null),
    );
    assert(snap.slot === '晚报', `evening 的 slot 标签应为“晚报”：${snap.slot}`);
    assert(snap.date === '2026年12月29日', `evening 日期显示异常：${snap.date}`);
    assert(snap.weatherState === 'unavailable' && snap.weatherText.includes('天气暂不可用'), `weather=null 应显示“天气暂不可用”：${JSON.stringify({ state: snap.weatherState, text: snap.weatherText })}`);
    assert(snap.aqi === '', '天气不可用时不应渲染 AQI 数值');
    assert(snap.newsTitles.length === 1, `evening 应有 1 条新闻，实际 ${snap.newsTitles.length}`);
    assert(
      snap.sourceChips.length === 2 &&
        snap.sourceChips.some((c) => c.status === 'ok') &&
        snap.sourceChips.some((c) => c.status === 'empty'),
      `evening 数据源应渲染 ok + empty：${JSON.stringify(snap.sourceChips)}`,
    );
    assert(snap.footer.includes('18:00:27'), `evening 底部应显示 18:00:27：${snap.footer}`);
    assert(snap.staleHidden === true && snap.refreshingHidden === true, 'evening 不应显示任何警告横幅');
    assert(snap.todoItems.length === 2, `evening 应加载 2 条待办，实际 ${snap.todoItems.length}`);
    assert(
      snap.eveningReminderText === '今日还有 1 项未完成',
      `晚报且有 1 项未完成时应显示“今日还有 1 项未完成”，实际“${snap.eveningReminderText}”`,
    );
    assert(snap.eveningReminderTone === 'pending', `未完成提醒样式应为 pending，实际 ${snap.eveningReminderTone}`);
    await capture('03-evening');
    record('状态 evening：天气暂不可用、晚报标签、ok/empty 数据源与“今日还有 1 项未完成”提醒正确');

    // 3b) 勾选完成剩余待办：晚报提醒应实时刷新为“今日待办已全部完成”（本地模板，不改简报 payload）
    await exec(`(() => {
      const item = Array.from(document.querySelectorAll('[data-testid="todo-item"]'))
        .find((li) => ((li.querySelector('[data-testid="todo-text"]') || {}).textContent || '') === '准备周报');
      if (item) item.querySelector('[data-testid="todo-checkbox"]').click();
    })()`);
    snap = await waitState('勾选全部待办后晚报提醒变为已完成', (s) =>
      !s.eveningReminderHidden &&
      s.eveningReminderText === '今日待办已全部完成' &&
      s.eveningReminderTone === 'done' &&
      s.todoItems.length === 2 &&
      s.todoItems.every((t) => t.done === true && !t.pending)
        ? s
        : null,
    );
    record('晚报提醒随待办勾选刷新：“今日待办已全部完成”（全部完成态）');

    // 4) manual：手动刷新标签 + 天气 + AQI 48（非晚报：待办提醒隐藏）
    await setLatest('manual');
    reload();
    snap = await waitState('manual 状态', (s) => (s.headline === fixtures.manual.briefing.headline && !s.briefingViewHidden ? s : null));
    assert(snap.slot === '手动刷新', `slot 为 null 时应显示“手动刷新”：${snap.slot}`);
    assert(snap.temp === '12°', `manual 温度应为 12°，实际 ${snap.temp}`);
    assert(snap.aqi === '48', `manual AQI 应为 48，实际 ${snap.aqi}`);
    assert(snap.newsTitles[0] === fixtures.manual.briefing.news[0].title, 'manual 首条新闻标题不符');
    assert(snap.footer.includes('14:30:08'), `manual 底部应显示 14:30:08：${snap.footer}`);
    assert(
      snap.eveningReminderHidden === true && snap.eveningReminderText === '',
      `非晚报（手动刷新）应隐藏待办提醒：${JSON.stringify({ hidden: snap.eveningReminderHidden, text: snap.eveningReminderText })}`,
    );
    await capture('04-manual');
    record('状态 manual：手动刷新标签、天气、AQI 48、新闻渲染正确，非晚报隐藏待办提醒');

    // 5) empty：无快照且无尝试
    await setLatest('empty');
    reload();
    snap = await waitState('empty 状态', (s) => (s.briefingViewHidden && !s.emptyViewHidden && s.emptyTitle === '暂无简报' ? s : null));
    assert(snap.briefingViewHidden === true, 'empty 不应显示简报内容');
    assert(snap.emptyDetail.includes('立即刷新'), `empty 应引导用户立即刷新：${snap.emptyDetail}`);
    assert(snap.refreshDisabled === false && snap.refreshLabel.includes('立即刷新'), 'empty 状态应可直接刷新');
    assert(snap.footer.includes('暂无简报'), `empty 底部状态应显示“暂无简报”：${snap.footer}`);
    await capture('05-empty');
    record('状态 empty（无快照、last_attempt=null）：显示“暂无简报”');

    // 6) failed-no-snapshot：首次生成失败
    await setLatest('failed-no-snapshot');
    reload();
    snap = await waitState('failed-no-snapshot 状态', (s) => (!s.emptyViewHidden && s.emptyTitle === '首次生成失败' ? s : null));
    assert(snap.emptyErrorHidden === false && snap.emptyError.includes('LLM 返回无法解析'), `首次失败应显示失败原因：${snap.emptyError}`);
    assert(snap.footer.includes('首次生成失败'), `首次失败底部状态应提示失败：${snap.footer}`);
    assert(snap.refreshDisabled === false, '首次失败后应可再次刷新');
    assert(snap.emptyGeneratingHidden === true, '首次失败不应显示生成中');
    await capture('06-first-failed');
    record('状态 first-failed（无快照、上次失败）：显示“首次生成失败”与失败原因');

    // 7) generating（无快照 running）：生成中 → 自动轮询到失败
    await setLatest('running-no-snapshot');
    reload();
    snap = await waitState('running-no-snapshot 状态', (s) => (!s.emptyViewHidden && s.emptyTitle === '正在生成简报…' ? s : null));
    assert(snap.emptyGeneratingHidden === false && snap.emptyGeneratingText.includes('正在生成'), `应显示正在生成：${snap.emptyGeneratingText}`);
    assert(snap.emptyErrorHidden === true, '生成中不应显示上一次失败原因');
    assert(snap.refreshDisabled === true && snap.refreshLabel.includes('生成中'), '生成中按钮应禁用');
    assert(snap.footer.includes('正在生成'), `生成中底部应提示正在生成：${snap.footer}`);
    await capture('07-generating-no-snapshot');
    await setLatest('failed-no-snapshot');
    snap = await waitState(
      '无快照 running 自动轮询到首次失败',
      (s) => (!s.emptyViewHidden && s.emptyTitle === '首次生成失败' && !s.emptyErrorHidden && s.refreshDisabled === false ? s : null),
      8000,
    );
    assert(snap.emptyError.includes('LLM 返回无法解析'), `自动轮询后应展示失败原因：${snap.emptyError}`);
    record('状态 generating（无快照 running）：显示“正在生成简报…”，自动轮询后展示首次失败');

    // 8) generating（无快照 queued）：排队中 → 自动轮询到 ready
    await setLatestRaw({
      briefing: null,
      is_stale: false,
      last_attempt: { status: 'queued', finished_at: null, error: null },
    });
    reload();
    snap = await waitState(
      'queued 无快照状态',
      (s) => (!s.emptyViewHidden && s.emptyTitle === '正在生成简报…' && s.emptyGeneratingText.includes('排队中') ? s : null),
    );
    assert(snap.emptyGeneratingHidden === false, '排队中应显示生成中徽标');
    assert(snap.refreshDisabled === true, '排队中按钮应禁用');
    await setLatest('ready');
    snap = await waitState(
      'queued 自动轮询恢复为 ready',
      (s) => (!s.briefingViewHidden && s.headline === fixtures.ready.briefing.headline && s.refreshDisabled === false ? s : null),
      8000,
    );
    await capture('08-ready-restored');
    record('状态 generating（无快照 queued）：显示“排队中…”，自动轮询后恢复为最新简报');
  }

  // 打包在线开关检查：只验证已传给子进程的启动环境（不等待在线采集/LLM 完成）。
  async function runPackagedEnvCheck() {
    assert(envFlag('BRIEFING_SMOKE_EXPECT_PACKAGED'), 'packaged-env 场景需要 BRIEFING_SMOKE_EXPECT_PACKAGED=1');
    await waitFor(
      'Java 子进程已启动并记录启动信息',
      async () => {
        const launch = typeof context.getLastLaunchInfo === 'function' ? context.getLastLaunchInfo() : null;
        return launch || null;
      },
      { timeoutMs: 20000, intervalMs: 100 },
    );
    verifyPackagedRuntime(
      '打包在线开关：BRIEFING_OFFLINE=false 时向子进程传 bundled prompt/JRE/jar/fixtures',
      false,
    );
  }

  // 相对 BRIEFING_LLM_PROMPT_PATH 解析一致性：runtime-paths.js 解析为绝对路径，BackendManager 不再二次解析。
  async function runPackagedPromptCheck() {
    assert(envFlag('BRIEFING_SMOKE_EXPECT_PACKAGED'), 'packaged-prompt 场景需要 BRIEFING_SMOKE_EXPECT_PACKAGED=1');
    const raw = process.env.BRIEFING_LLM_PROMPT_PATH || '';
    assert(raw.length > 0 && !path.isAbsolute(raw), `需要相对 BRIEFING_LLM_PROMPT_PATH，实际：${raw}`);
    const expectedPrompt = path.resolve(raw);
    await waitFor(
      'Java 子进程已启动并记录启动信息',
      async () => {
        const launch = typeof context.getLastLaunchInfo === 'function' ? context.getLastLaunchInfo() : null;
        return launch || null;
      },
      { timeoutMs: 20000, intervalMs: 100 },
    );
    verifyPackagedRuntime(
      '打包相对 prompt 路径统一解析：runtimeInfo/launchInfo/子进程 env 一致且为绝对路径',
      false,
      { expectedPrompt, promptLabel: '解析后的绝对路径', skipPromptExists: true },
    );
    const info = context.getRuntimeInfo();
    const launch = context.getLastLaunchInfo();
    assert(
      info.promptPath === launch.promptPath,
      `runtimeInfo 与 launchInfo 的 promptPath 不一致：${info.promptPath} vs ${launch.promptPath}`,
    );
    assert(
      info.promptPath === expectedPrompt,
      `promptPath 应为 path.resolve(${JSON.stringify(raw)}) = ${expectedPrompt}，实际 ${info.promptPath}`,
    );
    assert(
      launch.promptPath === expectedPrompt,
      `子进程 env promptPath 应为 ${expectedPrompt}，实际 ${launch.promptPath}`,
    );
    assert(launch.promptPath !== raw, '子进程 env 不应保留原始相对路径');
    record('相对 BRIEFING_LLM_PROMPT_PATH 在 runtimeInfo/launchInfo/子进程 env 三处一致且为绝对路径');
  }

  app
    .whenReady()
    .then(async () => {
      try {
        log(`scenario=${scenario}`);
        if (scenario === 'backend-down') {
          await runBackendDown();
        } else if (scenario === 'states') {
          await runStates();
        } else if (scenario === 'packaged-env') {
          await runPackagedEnvCheck();
        } else if (scenario === 'packaged-prompt') {
          await runPackagedPromptCheck();
        } else {
          await runHappy();
        }
        await finish(true);
      } catch (err) {
        await finish(false, err);
      }
    })
    .catch((err) => finish(false, err));
}

module.exports = { attach };
