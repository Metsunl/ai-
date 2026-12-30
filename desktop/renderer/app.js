/*
 * AI 简报渲染进程。
 *
 * 安全约定：
 * - 只通过 preload 暴露的 window.briefing 与主进程通信；
 * - 所有来自后端/fixture 的文本一律用 textContent / createTextNode 写入，禁止 innerHTML；
 * - 页面内不发起任何网络请求（CSP connect-src 'none'）。
 */
(function () {
  'use strict';

  const F = window.BriefingFormat;
  const api = window.briefing;

  const POLL_INTERVAL_MS = 400;
  // 90s：在线模式下后端可能排队并重试 LLM（两次尝试各约 20s），60s 容易过早超时。
  const POLL_TIMEOUT_MS = 90000;
  const AUTO_REFRESH_INTERVAL_MS = 1800;
  const TOAST_DURATION_MS = 3600;
  const TODO_ERROR_DURATION_MS = 8000;
  const FORM_ERROR_DURATION_MS = 3500;
  const SILENT_RELOAD_MIN_INTERVAL_MS = 2500;

  const state = {
    backend: { state: 'idle', message: '', seq: null },
    backendSeq: null,
    backendReady: false,
    retryingBackend: false,
    openingLogs: false,
    fatal: null,
    loadedOnce: false,
    latest: null,
    latestError: null,
    latestLoading: false,
    todos: [],
    todosLoaded: false,
    todosLoading: false,
    todosError: null,
    creatingTodo: false,
    pendingTodoIds: new Set(),
    editingTodoId: null,
    editingDraft: null,
    focusEditId: null,
    generating: false,
    activeJobId: null,
    autoPollTimer: null,
    loadSeq: 0,
    lastLoadAt: 0,
    preferences: {
      loaded: false,
      catalog: [],
      selected: new Set(),
      onboarded: true,
      open: false,
      required: false,
      saving: false,
    },
  };

  /** @type {Record<string, HTMLElement>} */
  const els = {};
  let formErrorTimer = null;
  let todoErrorTimer = null;

  // -------------------------------------------------------------------------
  // 基础工具
  // -------------------------------------------------------------------------

  function byId(id) {
    const node = document.getElementById(id);
    if (!node) throw new Error(`缺少界面元素 #${id}`);
    return node;
  }

  function show(node, visible) {
    node.hidden = !visible;
  }

  function createEl(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined && text !== null) node.textContent = String(text);
    return node;
  }

  function createIcon(name, extraClass) {
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('class', extraClass ? `icon ${extraClass}` : 'icon');
    svg.setAttribute('aria-hidden', 'true');
    const use = document.createElementNS('http://www.w3.org/2000/svg', 'use');
    use.setAttribute('href', `#i-${name}`);
    svg.appendChild(use);
    return svg;
  }

  function delay(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms));
  }

  /** 调用 preload API，保证永远 resolve 为 {ok,data} 或 {ok:false,error}。 */
  async function safeCall(fn) {
    try {
      const result = await fn();
      if (result && typeof result === 'object' && typeof result.ok === 'boolean') {
        return result;
      }
      return { ok: false, error: { code: 'INVALID_RESPONSE', message: '主进程返回了无效的数据' } };
    } catch {
      return { ok: false, error: { code: 'IPC_ERROR', message: '无法与主进程通信' } };
    }
  }

  function isBackendDownError(error) {
    return Boolean(error && (error.code === 'BACKEND_UNAVAILABLE' || error.code === 'BACKEND_TIMEOUT'));
  }

  function modeOfLatest(latest) {
    if (!latest) return null;
    return F.briefingMode(latest);
  }

  function isAutoActive() {
    const mode = modeOfLatest(state.latest);
    return Boolean(mode && (mode.mode === 'refreshing' || mode.mode === 'generating'));
  }

  // -------------------------------------------------------------------------
  // Toast / 底部状态
  // -------------------------------------------------------------------------

  function showToast(message, kind, duration) {
    const text = typeof message === 'string' ? message.trim() : '';
    if (!text) return;
    const tone = kind || 'info';
    const toast = createEl('div', tone === 'info' ? 'toast' : `toast ${tone}`);
    toast.setAttribute('role', tone === 'error' ? 'alert' : 'status');
    const iconName = tone === 'success' ? 'check' : tone === 'error' || tone === 'warn' ? 'alert' : 'bell';
    toast.append(createIcon(iconName), createEl('span', '', text));
    els.toastRegion.append(toast);
    while (els.toastRegion.children.length > 3) {
      els.toastRegion.firstElementChild.remove();
    }
    const ttl = Number.isFinite(duration) ? duration : TOAST_DURATION_MS;
    setTimeout(() => {
      toast.classList.add('leaving');
      setTimeout(() => toast.remove(), 220);
    }, ttl);
  }

  function setFooter(text, tone) {
    els.footerStatusText.textContent = text;
    els.footerStatusText.title = text;
    if (!tone) {
      show(els.footerDot, false);
      return;
    }
    show(els.footerDot, true);
    els.footerDot.className = tone === 'ok' ? 'status-dot' : `status-dot ${tone}`;
  }

  function computeChrome() {
    if (state.fatal) {
      return { disabled: true, busy: false, label: '立即刷新', status: '后端不可用', tone: 'danger' };
    }
    if (!state.backendReady) {
      return {
        disabled: true,
        busy: false,
        label: '立即刷新',
        status: state.backend.state === 'starting' ? '正在启动本地服务…' : '正在连接本地服务…',
        tone: 'info',
      };
    }
    const mode = modeOfLatest(state.latest);
    const autoActive = Boolean(mode && (mode.mode === 'refreshing' || mode.mode === 'generating'));

    if (state.generating) {
      return { disabled: true, busy: true, label: '生成中…', status: '正在生成简报…', tone: 'info' };
    }
    if (autoActive) {
      const queued = state.latest && state.latest.last_attempt && state.latest.last_attempt.status === 'queued';
      const status = mode.mode === 'refreshing' ? '正在刷新简报…' : queued ? '生成任务排队中…' : '正在生成简报…';
      return { disabled: true, busy: true, label: '生成中…', status, tone: 'info' };
    }
    if (!state.loadedOnce && state.latestLoading) {
      return { disabled: true, busy: false, label: '立即刷新', status: '正在加载简报…', tone: 'info' };
    }
    if (mode) {
      if (mode.mode === 'stale') {
        return { disabled: false, busy: false, label: '立即刷新', status: '上次更新失败', tone: 'warn' };
      }
      if (mode.mode === 'first-failed') {
        return { disabled: false, busy: false, label: '立即刷新', status: '首次生成失败', tone: 'danger' };
      }
      if (mode.mode === 'empty') {
        return { disabled: false, busy: false, label: '立即刷新', status: '暂无简报', tone: null };
      }
      if (state.latest && state.latest.briefing) {
        const time = F.formatTime(state.latest.briefing.generated_at, { seconds: true });
        return { disabled: false, busy: false, label: '立即刷新', status: `更新于 ${time}`, tone: 'ok' };
      }
    }
    return { disabled: false, busy: false, label: '立即刷新', status: '准备就绪', tone: 'ok' };
  }

  function renderFooter() {
    const chrome = computeChrome();
    els.refreshButton.disabled = chrome.disabled;
    els.refreshButton.classList.toggle('busy', Boolean(chrome.busy));
    els.refreshButton.setAttribute('aria-busy', chrome.busy ? 'true' : 'false');
    show(els.refreshSpinner, Boolean(chrome.busy));
    show(els.refreshIcon, !chrome.busy);
    els.refreshLabel.textContent = chrome.label;
    setFooter(chrome.status, chrome.tone);
  }

  function updateHeaderSubtitle() {
    const briefing = state.latest && state.latest.briefing;
    if (briefing && typeof briefing === 'object') {
      els.headerSubtitle.textContent = `${F.slotLabel(briefing.slot)} · ${F.formatDateCn(briefing.date)}`;
    } else {
      els.headerSubtitle.textContent = '你的每日信息速览';
    }
  }

  // -------------------------------------------------------------------------
  // 内容偏好（首次使用引导、后续调整、点击记录）
  // -------------------------------------------------------------------------

  function normalizeTopicSelection(topics, catalog) {
    const allowed = new Set(catalog.map((topic) => topic.id));
    const result = [];
    if (!Array.isArray(topics)) return result;
    for (const value of topics) {
      if (typeof value === 'string' && allowed.has(value) && !result.includes(value)) {
        result.push(value);
      }
    }
    return result;
  }

  function clearPreferencesError() {
    els.preferencesError.textContent = '';
    show(els.preferencesError, false);
  }

  function showPreferencesError(message) {
    els.preferencesError.textContent = message;
    show(els.preferencesError, true);
  }

  function renderPreferenceOptions() {
    els.preferencesOptions.replaceChildren();
    for (const topic of state.preferences.catalog) {
      const label = createEl('label', 'preference-option');
      const input = document.createElement('input');
      input.type = 'checkbox';
      input.value = topic.id;
      input.checked = state.preferences.selected.has(topic.id);
      input.setAttribute('data-testid', `preference-${topic.id}`);
      input.addEventListener('change', () => {
        if (input.checked) state.preferences.selected.add(topic.id);
        else state.preferences.selected.delete(topic.id);
        clearPreferencesError();
      });
      label.append(input, createEl('span', 'preference-label', topic.label));
      els.preferencesOptions.append(label);
    }
  }

  function openPreferencesModal(required) {
    if (state.preferences.catalog.length === 0 || state.preferences.open) return;
    state.preferences.open = true;
    state.preferences.required = Boolean(required);
    clearPreferencesError();
    els.preferencesSave.disabled = false;
    els.preferencesSave.textContent = required ? '保存并开始' : '保存';
    show(els.preferencesCancel, !required);
    renderPreferenceOptions();
    show(els.preferencesModal, true);
    els.app.inert = true;
    const first = els.preferencesOptions.querySelector('input[type="checkbox"]');
    if (first) first.focus();
    else els.preferencesSave.focus();
  }

  function closePreferencesModal() {
    if (!state.preferences.open) return;
    state.preferences.open = false;
    state.preferences.required = false;
    state.preferences.saving = false;
    show(els.preferencesModal, false);
    els.app.inert = false;
    els.preferencesSave.disabled = false;
    els.preferencesButton.focus();
  }

  async function loadPreferences() {
    const res = await safeCall(() => api.getPreferences());
    if (!res.ok || !res.data || typeof res.data !== 'object') {
      state.preferences.loaded = true;
      showToast('读取内容偏好失败，仍使用默认内容', 'warn');
      return;
    }
    const data = res.data;
    const catalog = Array.isArray(data.topicCatalog)
      ? data.topicCatalog.filter(
          (topic) => topic && typeof topic.id === 'string' && typeof topic.label === 'string',
        )
      : [];
    const seen = new Set();
    state.preferences.catalog = catalog.filter((topic) => {
      if (seen.has(topic.id)) return false;
      seen.add(topic.id);
      return true;
    });
    const selected = normalizeTopicSelection(data.topics, state.preferences.catalog);
    if (selected.length > 0) {
      state.preferences.selected = new Set(selected);
    } else {
      state.preferences.selected = new Set(state.preferences.catalog.map((topic) => topic.id));
    }
    state.preferences.onboarded = data.onboarded === true;
    state.preferences.loaded = true;
    if (!state.preferences.onboarded && state.preferences.catalog.length > 0) {
      openPreferencesModal(true);
    }
  }

  function handlePreferencesButtonClick() {
    if (state.preferences.catalog.length === 0 || state.preferences.open) return;
    openPreferencesModal(false);
  }

  function handlePreferencesCancel() {
    if (state.preferences.required) return;
    closePreferencesModal();
  }

  async function handleSavePreferences() {
    if (state.preferences.saving) return;
    const topics = state.preferences.catalog
      .filter((topic) => state.preferences.selected.has(topic.id))
      .map((topic) => topic.id);
    if (topics.length === 0) {
      showPreferencesError('请至少选择一项内容偏好');
      return;
    }
    state.preferences.saving = true;
    els.preferencesSave.disabled = true;
    const res = await safeCall(() => api.savePreferences({ topics }));
    state.preferences.saving = false;
    els.preferencesSave.disabled = false;
    if (!res.ok) {
      showPreferencesError((res.error && res.error.message) || '保存内容偏好失败');
      return;
    }
    const data = res.data && typeof res.data === 'object' ? res.data : {};
    const saved = normalizeTopicSelection(data.topics, state.preferences.catalog);
    if (saved.length > 0) state.preferences.selected = new Set(saved);
    state.preferences.onboarded = true;
    closePreferencesModal();
    showToast('内容偏好已保存，将在下次生成简报时生效', 'success');
  }

  function recordNewsClick(item) {
    if (!item || typeof item !== 'object') return;
    const title = typeof item.title === 'string' ? item.title : '';
    if (!title) return;
    const payload = {
      title,
      summary: typeof item.summary === 'string' ? item.summary : '',
      source: typeof item.source === 'string' ? item.source : '',
    };
    safeCall(() => api.recordNewsClick(payload));
  }

  // -------------------------------------------------------------------------
  // 后端状态与页面骨架
  // -------------------------------------------------------------------------

  function renderBackendState() {
    if (state.fatal) {
      show(els.startupState, false);
      show(els.workspace, false);
      show(els.fatalState, true);
      els.fatalDetail.textContent = state.fatal.message || '无法连接本地简报服务。';
      els.retryBackendButton.disabled = Boolean(state.retryingBackend);
      els.retryBackendButton.textContent = state.retryingBackend ? '正在重试…' : '重试';
      els.openLogsButton.disabled = Boolean(state.openingLogs);
      return;
    }
    if (!state.backendReady) {
      show(els.fatalState, false);
      show(els.workspace, false);
      show(els.startupState, true);
      if (state.backend.state === 'starting') {
        els.startupDetail.textContent = state.backend.message || '首次启动需要几秒钟，请稍候。';
      } else {
        els.startupDetail.textContent = '正在准备本地服务…';
      }
      return;
    }
    show(els.startupState, false);
    show(els.fatalState, false);
    show(els.workspace, true);
  }

  function renderAll() {
    renderBackendState();
    renderBriefing();
    renderTodos();
    renderFooter();
    updateHeaderSubtitle();
  }

  function applyBackendStatus(status) {
    if (!status || typeof status !== 'object') return;
    const seq = typeof status.seq === 'number' ? status.seq : null;
    if (seq !== null && state.backendSeq !== null && seq <= state.backendSeq) return;
    if (seq !== null) state.backendSeq = seq;

    const nextState = typeof status.state === 'string' ? status.state : 'failed';
    const message = typeof status.message === 'string' ? status.message : '';
    state.backend = { state: nextState, message, seq };

    if (nextState === 'ready') {
      const wasReady = state.backendReady;
      state.backendReady = true;
      state.fatal = null;
      if (!wasReady || !state.loadedOnce) {
        loadAll({ silent: false });
      } else {
        renderAll();
      }
      return;
    }

    // idle / starting / stopped：过渡态；failed：明确的后端不可用
    state.backendReady = false;
    cancelGenerationForBackendLoss();
    state.fatal = nextState === 'failed' ? { message: message || '本地简报服务不可用' } : null;
    renderAll();
  }

  function cancelGenerationForBackendLoss() {
    clearAutoPoll();
    if (state.generating) {
      state.generating = false;
      state.activeJobId = null;
      showToast('本地服务连接中断，生成已中止', 'warn');
      renderFooter();
    }
  }

  function enterFatalFromError(error) {
    const message = (error && error.message) || '无法连接本地简报服务';
    state.fatal = { message };
    state.backendReady = false;
    cancelGenerationForBackendLoss();
    renderAll();
  }

  async function handleRetryBackend() {
    if (state.retryingBackend) return;
    state.retryingBackend = true;
    state.fatal = null;
    state.backend = { state: 'starting', message: '正在重新启动本地服务…', seq: state.backendSeq };
    cancelGenerationForBackendLoss();
    renderAll();

    const res = await safeCall(() => api.retryBackend());
    state.retryingBackend = false;
    if (!res.ok) {
      state.fatal = { message: (res.error && res.error.message) || '重试启动失败' };
      renderAll();
      return;
    }
    // 正常情况下状态事件已先到达并按 seq 生效；这里再兜底应用一次最终状态。
    applyBackendStatus(res.data);
    // 状态事件可能已先把界面切到 failed，这里刷新一次以恢复“重试”按钮可用状态。
    renderAll();
  }

  async function handleOpenLogs() {
    if (state.openingLogs) return;
    state.openingLogs = true;
    els.openLogsButton.disabled = true;
    const res = await safeCall(() => api.openLogs());
    state.openingLogs = false;
    els.openLogsButton.disabled = false;
    if (!res.ok) {
      showToast((res.error && res.error.message) || '无法打开日志文件', 'error');
    }
  }

  // -------------------------------------------------------------------------
  // 数据加载
  // -------------------------------------------------------------------------

  async function loadAll(options) {
    const silent = Boolean(options && options.silent);
    if (!state.backendReady || state.fatal) return false;

    const token = ++state.loadSeq;
    if (!silent) {
      state.latestLoading = true;
      state.todosLoading = true;
    }
    renderAll();

    const [latestRes, todosRes] = await Promise.all([
      safeCall(() => api.getLatestBriefing()),
      safeCall(() => api.listTodos()),
    ]);

    if (token !== state.loadSeq) return false;
    state.latestLoading = false;
    state.todosLoading = false;
    state.lastLoadAt = Date.now();
    state.loadedOnce = true;

    let fatalError = null;

    if (latestRes.ok) {
      state.latest = latestRes.data && typeof latestRes.data === 'object' ? latestRes.data : null;
      state.latestError = null;
    } else {
      state.latestError = latestRes.error || { code: 'UNKNOWN', message: '加载简报失败' };
      if (isBackendDownError(state.latestError)) fatalError = state.latestError;
    }

    if (todosRes.ok) {
      state.todos = Array.isArray(todosRes.data) ? todosRes.data : [];
      state.todosLoaded = true;
      state.todosError = null;
      syncEditingTodo();
      clearTodoError();
    } else {
      state.todosError = todosRes.error || { code: 'UNKNOWN', message: '加载待办失败' };
      if (isBackendDownError(state.todosError)) fatalError = fatalError || state.todosError;
    }

    if (fatalError) {
      state.fatal = { message: fatalError.message || '无法连接本地简报服务' };
      state.backendReady = false;
      cancelGenerationForBackendLoss();
      renderAll();
      return false;
    }

    renderAll();
    manageAutoPoll();
    return true;
  }

  /** 仅静默刷新 latest（自动轮询用）；不显示骨架、不影响待办。 */
  async function refreshLatestSilently() {
    if (!state.backendReady || state.fatal || state.generating) return { ok: false };
    const loadSeqAtStart = state.loadSeq;
    const res = await safeCall(() => api.getLatestBriefing());
    if (!state.backendReady || state.fatal) return res;
    if (state.loadSeq !== loadSeqAtStart) return res; // 已有更新的全量加载

    if (res.ok) {
      state.latest = res.data && typeof res.data === 'object' ? res.data : null;
      state.latestError = null;
      state.loadedOnce = true;
      renderBriefing();
      renderFooter();
      updateHeaderSubtitle();
      manageAutoPoll();
    } else if (isBackendDownError(res.error)) {
      enterFatalFromError(res.error);
    } else {
      // 临时错误：保留当前内容并继续按节奏轮询，直到拿到最终状态或后端恢复。
      manageAutoPoll();
    }
    return res;
  }

  async function loadTodosOnly() {
    if (!state.backendReady || state.fatal) return;
    clearTodoError();
    state.todosLoading = true;
    state.todosError = null;
    renderTodos();
    const res = await safeCall(() => api.listTodos());
    state.todosLoading = false;
    if (res.ok) {
      state.todos = Array.isArray(res.data) ? res.data : [];
      state.todosLoaded = true;
      state.todosError = null;
      state.lastLoadAt = Date.now();
      syncEditingTodo();
      clearTodoError();
      renderTodos();
      return;
    }
    if (isBackendDownError(res.error)) {
      state.todosError = null;
      enterFatalFromError(res.error);
      return;
    }
    state.todosError = res.error || { code: 'UNKNOWN', message: '加载待办失败' };
    renderTodos();
  }

  // -------------------------------------------------------------------------
  // 简报渲染
  // -------------------------------------------------------------------------

  /** 晚报待办提醒：仅当最新简报为晚报且待办成功加载时显示（本地模板，不进入简报 payload）。 */
  function renderEveningReminder() {
    const briefing =
      state.latest && state.latest.briefing && typeof state.latest.briefing === 'object'
        ? state.latest.briefing
        : null;
    const view = F.eveningTodoReminder({
      slot: briefing ? briefing.slot : null,
      todos: state.todos,
      todosLoaded: state.todosLoaded,
      todosError: state.todosError,
    });
    show(els.eveningReminder, view.visible);
    els.eveningReminder.dataset.tone = view.visible ? view.tone : 'none';
    els.eveningReminderText.textContent = view.visible ? view.text : '';
    els.eveningReminderIcon.setAttribute('href', view.tone === 'done' ? '#i-check' : '#i-clock');
  }

  function renderBriefing() {
    renderEveningReminder();
    const latest = state.latest;

    if (state.latestLoading && !latest) {
      show(els.briefingLoading, true);
      show(els.briefingError, false);
      show(els.briefingView, false);
      show(els.emptyView, false);
      return;
    }
    show(els.briefingLoading, false);

    if (state.latestError && !latest) {
      els.briefingErrorText.textContent = `简报加载失败：${state.latestError.message || '未知错误'}`;
      show(els.briefingError, true);
      show(els.briefingView, false);
      show(els.emptyView, false);
      return;
    }

    if (state.latestError && latest) {
      els.briefingErrorText.textContent = `简报刷新失败：${state.latestError.message || '未知错误'}`;
      show(els.briefingError, true);
    } else {
      show(els.briefingError, false);
    }

    if (!latest) {
      show(els.briefingView, false);
      show(els.emptyView, false);
      return;
    }

    const mode = F.briefingMode(latest);
    const briefing = latest.briefing && typeof latest.briefing === 'object' ? latest.briefing : null;

    if (!briefing) {
      renderEmptyView(latest, mode);
      return;
    }
    renderBriefingView(latest, briefing, mode);
  }

  function renderBriefingView(latest, briefing, mode) {
    show(els.emptyView, false);
    show(els.briefingView, true);

    const attempt = latest.last_attempt && typeof latest.last_attempt === 'object' ? latest.last_attempt : null;
    const generatedFull = F.formatDateTime(briefing.generated_at, { seconds: true });

    // 旧快照提示
    if (mode.mode === 'stale') {
      show(els.staleBanner, true);
      const error = attempt && typeof attempt.error === 'string' && attempt.error.trim() ? attempt.error.trim() : '';
      els.staleDetail.textContent = error ? `失败原因：${error}` : '最近一次更新未能完成，内容可能不是最新。';
      const parts = [`上一份简报生成于 ${generatedFull}`];
      if (attempt && attempt.finished_at) {
        parts.push(`更新失败于 ${F.formatDateTime(attempt.finished_at, { seconds: true })}`);
      }
      els.staleTime.textContent = parts.join(' · ');
    } else {
      show(els.staleBanner, false);
    }

    // 有快照且正在刷新
    if (mode.mode === 'refreshing') {
      show(els.refreshingBanner, true);
      els.refreshingTitle.textContent = '正在刷新简报…';
      els.refreshingDetail.textContent = `正在生成新内容，当前显示的是上一份简报（生成于 ${generatedFull}）。`;
    } else {
      show(els.refreshingBanner, false);
    }

    // 头部信息
    els.briefingDate.textContent = F.formatDateCn(briefing.date);
    els.briefingSlot.textContent = F.slotLabel(briefing.slot);
    els.briefingSlot.dataset.slot = briefing.slot === 'morning' || briefing.slot === 'evening' ? briefing.slot : 'manual';
    els.briefingGenerated.textContent = `生成于 ${generatedFull}`;
    els.briefingGenerated.title = `简报生成时间：${generatedFull}`;

    renderWeather(briefing.weather);
    els.briefingHeading.textContent = typeof briefing.headline === 'string' ? briefing.headline : '';

    renderNews(Array.isArray(briefing.news) ? briefing.news : []);
    renderSources(Array.isArray(briefing.sources) ? briefing.sources : []);
  }

  function renderWeather(weather) {
    const panel = els.weatherPanel;
    panel.replaceChildren();
    const view = F.weatherView(weather);

    if (!view.available) {
      panel.dataset.state = 'unavailable';
      panel.title = '天气暂不可用';
      const wrap = createEl('div', 'weather-unavailable');
      wrap.append(createIcon('cloud'));
      const texts = createEl('div', 'weather-unavailable-text');
      texts.append(
        createEl('span', 'weather-unavailable-title', view.unavailableText),
        createEl('span', 'weather-unavailable-hint', view.hint),
      );
      wrap.append(texts);
      panel.append(wrap);
      return;
    }

    panel.dataset.state = 'available';
    panel.title = `天气更新于 ${view.updatedText}`;

    const wrap = createEl('div', 'weather-available');

    const main = createEl('div', 'weather-main');
    const temp = createEl('span', 'weather-temp', view.tempText);
    temp.dataset.testid = 'weather-temp';
    const loc = createEl('div', 'weather-loc');
    loc.append(
      createEl('span', 'weather-city', view.city),
      createEl('span', 'weather-range', `${view.highText} / ${view.lowText}`),
    );
    main.append(temp, loc);

    const side = createEl('div', 'weather-side');
    side.append(createEl('span', 'weather-precip', view.precipText));

    const aqi = createEl('span', `aqi-badge tone-${view.aqiTone}`);
    aqi.dataset.aqiAvailable = view.aqiAvailable ? 'true' : 'false';
    aqi.title = view.aqiAvailable ? `空气质量指数 ${view.aqiText}（${view.aqiLabel}）` : '空气质量数据暂不可用';
    aqi.append(createEl('span', 'aqi-key', 'AQI'));
    const aqiValue = createEl('span', 'aqi-value', view.aqiText);
    aqiValue.dataset.testid = 'aqi-value';
    aqi.append(aqiValue);
    if (view.aqiLabel) {
      aqi.append(createEl('span', 'aqi-label', view.aqiLabel));
    }
    side.append(aqi);

    wrap.append(main, side);
    panel.append(wrap);
  }

  function renderNews(news) {
    els.newsList.replaceChildren();
    els.newsCount.textContent = news.length > 0 ? `${news.length} 条` : '';
    show(els.newsEmpty, news.length === 0);

    const fragment = document.createDocumentFragment();
    for (const raw of news) {
      if (!raw || typeof raw !== 'object') continue;
      const item = raw;
      const titleText = typeof item.title === 'string' ? item.title : '';
      const sourceText = typeof item.source === 'string' && item.source ? item.source : '未知来源';
      const summaryText = typeof item.summary === 'string' ? item.summary : '';

      const article = createEl('article', 'news-item');
      article.dataset.testid = 'news-item';
      article.setAttribute('role', 'link');
      article.tabIndex = 0;
      article.setAttribute('aria-label', `打开原文：${titleText}`);
      article.title = '点击打开原文';

      const top = createEl('div', 'news-top');
      const source = createEl('span', 'news-source', sourceText);
      source.dataset.testid = 'news-source';
      top.append(source);
      const timeText = F.formatShortDate(item.published_at);
      if (timeText) top.append(createEl('span', 'news-time', timeText));

      const title = createEl('h4', 'news-title', titleText);
      title.dataset.testid = 'news-title';
      const summary = createEl('p', 'news-summary', summaryText);
      summary.dataset.testid = 'news-summary';

      const footer = createEl('div', 'news-footer');
      const openHint = createEl('span', 'news-open');
      openHint.append(document.createTextNode('查看原文'), createIcon('link'));
      footer.append(openHint);

      article.append(top, title, summary, footer);

      const activate = () => {
        recordNewsClick(item);
        handleOpenExternal(item.url);
      };
      article.addEventListener('click', activate);
      article.addEventListener('keydown', (event) => {
        if (event.key === 'Enter' || event.key === ' ' || event.key === 'Spacebar') {
          event.preventDefault();
          activate();
        }
      });
      fragment.append(article);
    }
    els.newsList.append(fragment);
  }

  function renderSources(sources) {
    els.sourcesList.replaceChildren();
    const valid = sources.filter((source) => source && typeof source === 'object');
    els.sourcesCount.textContent = valid.length > 0 ? `${valid.length} 个来源` : '';
    show(els.sourcesEmpty, valid.length === 0);

    const fragment = document.createDocumentFragment();
    for (const source of valid) {
      const view = F.sourceView(source);
      const li = createEl('li', 'source-chip');
      li.dataset.testid = 'source-chip';
      li.dataset.status = view.tone;
      li.title = view.title;
      li.setAttribute('aria-label', view.title);

      const symbol = createEl('span', 'source-symbol', view.symbol);
      symbol.setAttribute('aria-hidden', 'true');
      const name = createEl('span', 'source-name', typeof source.name === 'string' ? source.name : '未知来源');
      name.dataset.testid = 'source-name';
      const text = createEl('span', 'source-text', view.text);
      text.dataset.testid = 'source-status-text';

      li.append(symbol, name, text);
      fragment.append(li);
    }
    els.sourcesList.append(fragment);
  }

  function renderEmptyView(latest, mode) {
    show(els.briefingView, false);
    show(els.emptyView, true);

    const attempt = latest.last_attempt && typeof latest.last_attempt === 'object' ? latest.last_attempt : null;
    let iconName = 'inbox';
    let dangerIcon = false;
    let title = '暂无简报';
    let detail = '';
    let errorText = '';
    let generatingText = '';

    if (mode.mode === 'first-failed') {
      iconName = 'alert';
      dangerIcon = true;
      title = '首次生成失败';
      detail = '还没有可展示的简报内容。可以点击下方“立即刷新”重新生成。';
      const error = mode.error || (attempt && attempt.error) || '';
      errorText = error ? `失败原因：${error}` : '最近一次生成未能完成。';
    } else if (mode.mode === 'generating') {
      iconName = 'inbox';
      title = '正在生成简报…';
      detail = '首份简报正在生成，完成后会自动显示在这里。';
      generatingText = F.generationStatusText(mode.attemptStatus);
    } else {
      iconName = 'inbox';
      title = '暂无简报';
      detail = '还没有生成过简报。点击下方“立即刷新”，生成第一份简报。';
    }

    els.emptyIcon.replaceChildren(createIcon(iconName));
    els.emptyIcon.classList.toggle('danger', dangerIcon);
    els.emptyTitle.textContent = title;
    els.emptyDetail.textContent = detail;

    if (errorText) {
      els.emptyError.textContent = errorText;
      show(els.emptyError, true);
    } else {
      els.emptyError.textContent = '';
      show(els.emptyError, false);
    }

    if (generatingText) {
      els.emptyGeneratingText.textContent = generatingText;
      show(els.emptyGenerating, true);
    } else {
      show(els.emptyGenerating, false);
    }
  }

  // -------------------------------------------------------------------------
  // 自动轮询（后端已有 queued/running 任务时）
  // -------------------------------------------------------------------------

  function clearAutoPoll() {
    if (state.autoPollTimer) {
      clearTimeout(state.autoPollTimer);
      state.autoPollTimer = null;
    }
  }

  function scheduleAutoRefresh() {
    if (state.autoPollTimer || state.generating) return;
    if (!state.backendReady || state.fatal) return;
    state.autoPollTimer = setTimeout(async () => {
      state.autoPollTimer = null;
      if (!state.backendReady || state.fatal || state.generating) return;
      await refreshLatestSilently();
    }, AUTO_REFRESH_INTERVAL_MS);
  }

  function manageAutoPoll() {
    if (!state.backendReady || state.fatal || state.generating) {
      clearAutoPoll();
      return;
    }
    if (isAutoActive()) {
      scheduleAutoRefresh();
    } else {
      clearAutoPoll();
    }
  }

  // -------------------------------------------------------------------------
  // 手动刷新（generate → 轮询 job → 重新加载 → 通知）
  // -------------------------------------------------------------------------

  async function handleRefreshClick() {
    if (state.generating || !state.backendReady || state.fatal) return;
    if (isAutoActive()) {
      showToast('已有生成任务正在进行，请稍候', 'warn');
      return;
    }

    state.generating = true;
    state.activeJobId = null;
    clearAutoPoll();
    clearTodoError();
    renderBriefing();
    renderFooter();

    try {
      const startRes = await safeCall(() => api.refresh());
      if (!startRes.ok) {
        const error = startRes.error || {};
        if (error.code === 'GENERATION_IN_PROGRESS') {
          showToast('已有生成任务正在进行，请稍候', 'warn');
          // 重新加载以呈现后端正在运行的任务，并自动轮询其完成。
          await loadAll({ silent: true });
        } else if (isBackendDownError(error)) {
          enterFatalFromError(error);
        } else {
          showToast(`触发刷新失败：${error.message || '未知错误'}`, 'error');
        }
        return;
      }

      const jobId = startRes.data ? startRes.data.job_id : null;
      if (!Number.isInteger(jobId) || jobId < 1) {
        showToast('后端返回了无效的任务编号', 'error');
        return;
      }
      state.activeJobId = jobId;

      const outcome = await pollJobUntilDone(jobId);
      if (outcome.kind === 'aborted') return;

      if (outcome.kind === 'done') {
        await loadAll({ silent: true });
        if (outcome.job.status === 'succeeded') {
          const headline =
            state.latest && state.latest.briefing && typeof state.latest.briefing.headline === 'string'
              ? state.latest.briefing.headline
              : '';
          // 通知失败不影响刷新结果展示。
          safeCall(() => api.notifyReady(headline ? { headline } : {}));
          showToast('简报已更新', 'success');
        } else {
          const reason = outcome.job.error || '生成任务失败';
          showToast(`生成失败：${reason}`, 'error');
        }
        return;
      }

      if (outcome.kind === 'timeout') {
        showToast('生成超时，请稍后重试', 'warn');
        await loadAll({ silent: true });
        return;
      }

      if (outcome.kind === 'error') {
        if (isBackendDownError(outcome.error)) {
          enterFatalFromError(outcome.error);
        } else {
          showToast(`查询生成进度失败：${(outcome.error && outcome.error.message) || '未知错误'}`, 'error');
          await loadAll({ silent: true });
        }
      }
    } finally {
      state.generating = false;
      state.activeJobId = null;
      renderAll();
      manageAutoPoll();
    }
  }

  async function pollJobUntilDone(jobId) {
    const deadline = Date.now() + POLL_TIMEOUT_MS;
    for (;;) {
      if (!state.generating) return { kind: 'aborted' };
      if (Date.now() >= deadline) return { kind: 'timeout' };

      const res = await safeCall(() => api.getJob(jobId));
      if (!state.generating) return { kind: 'aborted' };
      if (!res.ok) return { kind: 'error', error: res.error || { code: 'UNKNOWN', message: '查询任务失败' } };

      const job = res.data;
      if (!job || typeof job !== 'object') {
        return { kind: 'error', error: { code: 'INVALID_RESPONSE', message: '后端返回了无效的任务数据' } };
      }
      if (job.status === 'succeeded' || job.status === 'failed') {
        return { kind: 'done', job };
      }
      await delay(POLL_INTERVAL_MS);
    }
  }

  async function handleOpenExternal(url) {
    const res = await safeCall(() => api.openExternal(url));
    if (!res.ok) {
      showToast((res.error && res.error.message) || '无法打开链接', 'error');
    }
  }

  // -------------------------------------------------------------------------
  // 待办
  // -------------------------------------------------------------------------

  function clearTodoError() {
    clearTimeout(todoErrorTimer);
    todoErrorTimer = null;
    show(els.todoError, false);
    els.todoErrorText.textContent = '';
    show(els.todoErrorRetry, false);
  }

  function showTodoError(message, options) {
    const opts = options || {};
    clearTimeout(todoErrorTimer);
    todoErrorTimer = null;
    els.todoErrorText.textContent = message;
    show(els.todoError, true);
    show(els.todoErrorRetry, Boolean(opts.retry));
    if (!opts.retry) {
      const ttl = Number.isFinite(opts.duration) ? opts.duration : TODO_ERROR_DURATION_MS;
      todoErrorTimer = setTimeout(() => {
        show(els.todoError, false);
        els.todoErrorText.textContent = '';
      }, ttl);
    }
  }

  function clearFormError() {
    clearTimeout(formErrorTimer);
    formErrorTimer = null;
    show(els.todoFormError, false);
    els.todoFormError.textContent = '';
    els.todoInput.classList.remove('invalid');
    els.todoInput.removeAttribute('aria-invalid');
  }

  function showFormError(message) {
    clearTimeout(formErrorTimer);
    els.todoFormError.textContent = message;
    show(els.todoFormError, true);
    els.todoInput.classList.add('invalid');
    els.todoInput.setAttribute('aria-invalid', 'true');
    formErrorTimer = setTimeout(() => {
      show(els.todoFormError, false);
      els.todoInput.classList.remove('invalid');
      els.todoInput.removeAttribute('aria-invalid');
    }, FORM_ERROR_DURATION_MS);
  }

  function replaceTodo(updated) {
    if (!updated || typeof updated !== 'object') return;
    let found = false;
    state.todos = state.todos.map((todo) => {
      if (todo.id === updated.id) {
        found = true;
        return updated;
      }
      return todo;
    });
    if (!found) state.todos = [...state.todos, updated];
  }

  function syncEditingTodo() {
    if (state.editingTodoId === null) return;
    if (!state.todos.some((todo) => todo.id === state.editingTodoId)) {
      state.editingTodoId = null;
      state.editingDraft = null;
      state.focusEditId = null;
    }
  }

  function handleMutationFailure(error, prefix) {
    if (isBackendDownError(error)) {
      enterFatalFromError(error);
      return true;
    }
    showTodoError(`${prefix}：${(error && error.message) || '未知错误'}`);
    return false;
  }

  function updateAddButton() {
    els.todoAdd.disabled = state.creatingTodo;
    els.todoAddLabel.textContent = state.creatingTodo ? '添加中…' : '添加';
  }

  async function handleAddTodo(event) {
    if (event) event.preventDefault();
    if (state.creatingTodo) return;
    if (!state.backendReady || state.fatal) return;

    const text = els.todoInput.value.trim();
    clearTodoError();
    if (!text) {
      showFormError('请输入待办内容');
      els.todoInput.focus();
      return;
    }
    clearFormError();

    state.creatingTodo = true;
    updateAddButton();

    const res = await safeCall(() => api.createTodo({ text }));

    state.creatingTodo = false;
    updateAddButton();

    if (!res.ok) {
      handleMutationFailure(res.error, '添加待办失败');
      return;
    }
    if (res.data && typeof res.data === 'object' && !Array.isArray(res.data)) {
      state.todos = [...state.todos, res.data];
      state.todosLoaded = true;
      state.todosError = null;
    } else {
      await loadTodosOnly();
    }
    els.todoInput.value = '';
    renderTodos();
    if (!els.todoInput.disabled) els.todoInput.focus();
  }

  async function handleToggleTodo(todo, nextDone) {
    if (state.pendingTodoIds.has(todo.id)) return;
    clearTodoError();

    const previous = state.todos.find((item) => item.id === todo.id) || todo;
    replaceTodo({ ...previous, done: nextDone });
    state.pendingTodoIds.add(todo.id);
    renderTodos();

    const res = await safeCall(() => api.updateTodo(todo.id, { done: nextDone }));
    state.pendingTodoIds.delete(todo.id);

    if (res.ok && res.data && typeof res.data === 'object' && !Array.isArray(res.data)) {
      replaceTodo(res.data);
      renderTodos();
      return;
    }
    replaceTodo(previous);
    renderTodos();
    if (!res.ok) handleMutationFailure(res.error, '更新待办失败');
  }

  function startTodoEdit(id) {
    const todo = state.todos.find((item) => item.id === id);
    if (!todo) return;
    clearTodoError();
    state.editingTodoId = id;
    state.editingDraft = todo.text;
    state.focusEditId = id;
    renderTodos();
  }

  function cancelTodoEdit() {
    if (state.editingTodoId === null) return;
    state.editingTodoId = null;
    state.editingDraft = null;
    state.focusEditId = null;
    renderTodos();
  }

  async function saveTodoEdit(todo, input) {
    if (state.pendingTodoIds.has(todo.id)) return;
    const text = input.value.trim();
    clearTodoError();
    if (!text) {
      showTodoError('待办内容不能为空，请输入内容或取消编辑。');
      input.focus();
      return;
    }
    if (text === todo.text) {
      cancelTodoEdit();
      return;
    }
    state.editingDraft = input.value;
    state.pendingTodoIds.add(todo.id);
    renderTodos();

    const res = await safeCall(() => api.updateTodo(todo.id, { text }));
    state.pendingTodoIds.delete(todo.id);

    if (res.ok && res.data && typeof res.data === 'object' && !Array.isArray(res.data)) {
      replaceTodo(res.data);
      state.editingTodoId = null;
      state.editingDraft = null;
      state.focusEditId = null;
      renderTodos();
      return;
    }
    renderTodos();
    if (!res.ok) {
      const fatal = handleMutationFailure(res.error, '保存待办失败');
      if (!fatal) {
        const nextInput = els.todoList.querySelector('.todo-edit-input');
        if (nextInput) {
          nextInput.focus();
          const end = nextInput.value.length;
          try {
            nextInput.setSelectionRange(end, end);
          } catch {
            /* ignore */
          }
        }
      }
    }
  }

  async function deleteTodoItem(todo) {
    if (state.pendingTodoIds.has(todo.id)) return;
    clearTodoError();
    state.pendingTodoIds.add(todo.id);
    renderTodos();

    const res = await safeCall(() => api.deleteTodo(todo.id));
    state.pendingTodoIds.delete(todo.id);

    if (res.ok) {
      state.todos = state.todos.filter((item) => item.id !== todo.id);
      if (state.editingTodoId === todo.id) {
        state.editingTodoId = null;
        state.editingDraft = null;
        state.focusEditId = null;
      }
      renderTodos();
      return;
    }
    renderTodos();
    handleMutationFailure(res.error, '删除待办失败');
  }

  function renderTodoItem(todo) {
    const li = createEl('li', 'todo-item');
    li.dataset.testid = 'todo-item';
    li.dataset.todoId = String(todo.id);
    li.dataset.done = todo.done ? 'true' : 'false';
    const pending = state.pendingTodoIds.has(todo.id);
    if (pending) li.classList.add('pending');
    if (todo.done) li.classList.add('done');

    // 编辑模式
    if (state.editingTodoId === todo.id) {
      li.classList.add('editing');
      const input = document.createElement('input');
      input.type = 'text';
      input.className = 'todo-edit-input';
      input.dataset.testid = 'todo-edit-input';
      input.maxLength = 500;
      input.value = state.editingDraft !== null && state.editingDraft !== undefined ? state.editingDraft : todo.text;
      input.disabled = pending;
      input.setAttribute('aria-label', '编辑待办内容');
      input.addEventListener('input', () => {
        state.editingDraft = input.value;
      });
      input.addEventListener('keydown', (event) => {
        if (event.key === 'Enter') {
          event.preventDefault();
          event.stopPropagation();
          saveTodoEdit(todo, input);
        } else if (event.key === 'Escape') {
          event.preventDefault();
          event.stopPropagation();
          cancelTodoEdit();
        }
      });

      const row = createEl('div', 'todo-edit-row');
      const actions = createEl('div', 'todo-edit-actions');
      const saveBtn = createEl('button', 'button primary', '保存');
      saveBtn.type = 'button';
      saveBtn.dataset.testid = 'todo-save';
      saveBtn.disabled = pending;
      saveBtn.addEventListener('click', () => saveTodoEdit(todo, input));
      const cancelBtn = createEl('button', 'button', '取消');
      cancelBtn.type = 'button';
      cancelBtn.dataset.testid = 'todo-cancel';
      cancelBtn.disabled = pending;
      cancelBtn.addEventListener('click', () => cancelTodoEdit());
      actions.append(saveBtn, cancelBtn);
      row.append(input, actions);
      li.append(row);

      if (state.focusEditId === todo.id) {
        state.focusEditId = null;
        queueMicrotask(() => {
          if (input.isConnected) {
            input.focus();
            input.select();
          }
        });
      }
      return li;
    }

    // 展示模式
    const check = document.createElement('input');
    check.type = 'checkbox';
    check.className = 'todo-check';
    check.dataset.testid = 'todo-checkbox';
    check.checked = Boolean(todo.done);
    check.disabled = pending;
    check.setAttribute('aria-label', `待办：${todo.text}（${todo.done ? '已完成' : '未完成'}）`);
    check.addEventListener('change', () => {
      handleToggleTodo(todo, check.checked);
    });

    const body = createEl('div', 'todo-body');
    const text = createEl('span', 'todo-text', todo.text);
    text.dataset.testid = 'todo-text';
    body.append(text);
    if (todo.due_date) {
      const due = createEl('span', 'todo-due');
      due.append(createIcon('clock'), document.createTextNode(`截止 ${todo.due_date}`));
      body.append(due);
    }

    const actions = createEl('div', 'todo-actions');
    const editBtn = createEl('button', 'icon-button');
    editBtn.type = 'button';
    editBtn.title = '编辑';
    editBtn.dataset.testid = 'todo-edit';
    editBtn.setAttribute('aria-label', `编辑待办：${todo.text}`);
    editBtn.disabled = pending;
    editBtn.append(createIcon('edit'));
    editBtn.addEventListener('click', () => startTodoEdit(todo.id));

    const delBtn = createEl('button', 'icon-button danger');
    delBtn.type = 'button';
    delBtn.title = '删除';
    delBtn.dataset.testid = 'todo-delete';
    delBtn.setAttribute('aria-label', `删除待办：${todo.text}`);
    delBtn.disabled = pending;
    delBtn.append(createIcon('trash'));
    delBtn.addEventListener('click', () => deleteTodoItem(todo));

    actions.append(editBtn, delBtn);
    li.append(check, body, actions);
    return li;
  }

  function renderTodos() {
    renderEveningReminder();
    const total = state.todos.length;
    const unfinished = F.countUnfinished(state.todos);
    els.todosCount.textContent = total === 0 ? '' : `${unfinished} 项未完成 · 共 ${total} 项`;
    updateAddButton();

    const loadingFirst = state.todosLoading && !state.todosLoaded;
    const fragment = document.createDocumentFragment();
    if (!loadingFirst) {
      for (const todo of state.todos) {
        if (todo && typeof todo === 'object') fragment.append(renderTodoItem(todo));
      }
    }
    els.todoList.replaceChildren(fragment);
    show(els.todoLoading, loadingFirst);
    show(els.todoEmpty, !loadingFirst && state.todosLoaded && total === 0 && !state.todosError);

    if (state.todosError) {
      showTodoError(`待办加载失败：${state.todosError.message || '未知错误'}`, { retry: true });
    }
  }

  // -------------------------------------------------------------------------
  // 窗口重新显示时静默刷新
  // -------------------------------------------------------------------------

  function maybeReloadOnShow() {
    if (!state.backendReady || state.fatal || state.generating || !state.loadedOnce) return;
    if (Date.now() - state.lastLoadAt < SILENT_RELOAD_MIN_INTERVAL_MS) return;
    loadAll({ silent: true });
  }

  // -------------------------------------------------------------------------
  // 初始化
  // -------------------------------------------------------------------------

  function cacheElements() {
    els.app = byId('app');
    els.preferencesButton = byId('preferences-button');
    els.hideButton = byId('hide-button');
    els.headerSubtitle = byId('header-subtitle');
    els.content = byId('content');
    els.startupState = byId('startup-state');
    els.startupDetail = byId('startup-detail');
    els.fatalState = byId('fatal-state');
    els.fatalDetail = byId('fatal-detail');
    els.retryBackendButton = byId('retry-backend-button');
    els.openLogsButton = byId('open-logs-button');
    els.workspace = byId('workspace');

    els.briefingLoading = byId('briefing-loading');
    els.briefingError = byId('briefing-error');
    els.briefingErrorText = byId('briefing-error-text');
    els.briefingErrorRetry = byId('briefing-error-retry');
    els.briefingView = byId('briefing-view');
    els.staleBanner = byId('stale-banner');
    els.staleDetail = byId('stale-detail');
    els.staleTime = byId('stale-time');
    els.refreshingBanner = byId('refreshing-banner');
    els.refreshingTitle = byId('refreshing-title');
    els.refreshingDetail = byId('refreshing-detail');
    els.briefingDate = byId('briefing-date');
    els.briefingSlot = byId('briefing-slot');
    els.briefingGenerated = byId('briefing-generated');
    els.weatherPanel = byId('weather-panel');
    els.briefingHeading = byId('briefing-heading');
    els.eveningReminder = byId('evening-todo-reminder');
    els.eveningReminderText = byId('evening-todo-reminder-text');
    els.eveningReminderIcon = byId('evening-todo-reminder-icon');
    els.newsCount = byId('news-count');
    els.newsList = byId('news-list');
    els.newsEmpty = byId('news-empty');
    els.sourcesCount = byId('sources-count');
    els.sourcesList = byId('sources-list');
    els.sourcesEmpty = byId('sources-empty');

    els.emptyView = byId('empty-view');
    els.emptyIcon = byId('empty-icon');
    els.emptyTitle = byId('empty-title');
    els.emptyDetail = byId('empty-detail');
    els.emptyError = byId('empty-error');
    els.emptyGenerating = byId('empty-generating');
    els.emptyGeneratingText = byId('empty-generating-text');

    els.todosCount = byId('todos-count');
    els.todoForm = byId('todo-form');
    els.todoInput = byId('todo-input');
    els.todoAdd = byId('todo-add');
    els.todoAddLabel = byId('todo-add-label');
    els.todoFormError = byId('todo-form-error');
    els.todoError = byId('todo-error');
    els.todoErrorText = byId('todo-error-text');
    els.todoErrorRetry = byId('todo-error-retry');
    els.todoLoading = byId('todo-loading');
    els.todoList = byId('todo-list');
    els.todoEmpty = byId('todo-empty');

    els.footerDot = byId('footer-dot');
    els.footerStatusText = byId('footer-status-text');
    els.refreshButton = byId('refresh-button');
    els.refreshSpinner = byId('refresh-spinner');
    els.refreshIcon = byId('refresh-icon');
    els.refreshLabel = byId('refresh-label');
    els.toastRegion = byId('toast-region');
    els.preferencesModal = byId('preferences-modal');
    els.preferencesOptions = byId('preferences-options');
    els.preferencesError = byId('preferences-error');
    els.preferencesSave = byId('preferences-save');
    els.preferencesCancel = byId('preferences-cancel');
  }

  function bindEvents() {
    els.refreshButton.addEventListener('click', handleRefreshClick);
    els.retryBackendButton.addEventListener('click', handleRetryBackend);
    els.openLogsButton.addEventListener('click', handleOpenLogs);
    els.briefingErrorRetry.addEventListener('click', () => {
      if (state.backendReady && !state.fatal) loadAll({ silent: false });
    });
    els.todoErrorRetry.addEventListener('click', () => {
      if (state.backendReady && !state.fatal) loadTodosOnly();
    });
    els.todoForm.addEventListener('submit', handleAddTodo);
    els.todoInput.addEventListener('input', () => {
      if (els.todoInput.value.trim().length > 0 && els.todoInput.classList.contains('invalid')) {
        clearFormError();
      }
    });
    els.hideButton.addEventListener('click', () => {
      safeCall(() => api.hideWindow());
    });
    els.preferencesButton.addEventListener('click', handlePreferencesButtonClick);
    els.preferencesSave.addEventListener('click', handleSavePreferences);
    els.preferencesCancel.addEventListener('click', handlePreferencesCancel);
    document.addEventListener('keydown', (event) => {
      if (state.preferences.open) {
        if (event.key === 'Escape' && !state.preferences.required) {
          event.preventDefault();
          closePreferencesModal();
        }
        return;
      }
      if (event.key !== 'Escape') return;
      if (state.editingTodoId !== null) {
        cancelTodoEdit();
        return;
      }
      const active = document.activeElement;
      if (active && (active.tagName === 'INPUT' || active.tagName === 'TEXTAREA')) {
        active.blur();
        return;
      }
      if (state.backendReady) safeCall(() => api.hideWindow());
    });
  }

  function init() {
    try {
      cacheElements();
    } catch (err) {
      console.error('[renderer] 界面初始化失败', err);
      return;
    }

    if (!F || !api || typeof api.getLatestBriefing !== 'function') {
      show(els.startupState, false);
      show(els.workspace, false);
      show(els.fatalState, true);
      els.fatalDetail.textContent = '界面初始化失败：preload 桥接不可用，请重启应用。';
      els.retryBackendButton.disabled = true;
      return;
    }

    bindEvents();
    renderAll();
    loadPreferences();

    api.onBackendStatus((status) => applyBackendStatus(status));
    api.onWindowShown(() => maybeReloadOnShow());

    safeCall(() => api.getBackendStatus()).then((res) => {
      if (res.ok && res.data) {
        applyBackendStatus(res.data);
      } else if (state.backendSeq === null) {
        state.fatal = { message: (res.error && res.error.message) || '无法获取本地服务状态' };
        renderAll();
      }
      document.documentElement.dataset.bootstrapped = 'true';
    });
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
})();
