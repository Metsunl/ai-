/*
 * 纯展示逻辑（无 DOM 依赖）：供渲染进程与 Node 单测共用。
 * 所有时间按后端给定的 +08:00 字面量展示，不依赖操作系统时区。
 */
(function (root, factory) {
  const api = factory();
  if (typeof module === 'object' && module.exports) {
    module.exports = api;
  }
  if (root) {
    root.BriefingFormat = api;
  }
})(typeof globalThis !== 'undefined' ? globalThis : this, function () {
  'use strict';

  function slotLabel(slot) {
    if (slot === 'morning') return '晨报';
    if (slot === 'evening') return '晚报';
    if (slot === null || slot === undefined) return '手动刷新';
    return '简报';
  }

  function parseIsoParts(iso) {
    if (typeof iso !== 'string') return null;
    const match = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})(?::(\d{2}))?/.exec(iso);
    if (!match) return null;
    return {
      year: match[1],
      month: match[2],
      day: match[3],
      hour: match[4],
      minute: match[5],
      second: match[6] || '00',
    };
  }

  function formatDateTime(iso, options) {
    const seconds = Boolean(options && options.seconds);
    const parts = parseIsoParts(iso);
    if (!parts) return typeof iso === 'string' && iso ? iso : '—';
    return `${parts.year}-${parts.month}-${parts.day} ${parts.hour}:${parts.minute}${
      seconds ? `:${parts.second}` : ''
    }`;
  }

  function formatTime(iso, options) {
    const seconds = Boolean(options && options.seconds);
    const parts = parseIsoParts(iso);
    if (!parts) return '—';
    return `${parts.hour}:${parts.minute}${seconds ? `:${parts.second}` : ''}`;
  }

  function formatShortDate(iso) {
    const parts = parseIsoParts(iso);
    if (!parts) return '';
    return `${parts.month}-${parts.day} ${parts.hour}:${parts.minute}`;
  }

  function formatDateCn(date) {
    if (typeof date !== 'string') return '—';
    const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(date);
    if (!match) return date;
    return `${match[1]}年${Number(match[2])}月${Number(match[3])}日`;
  }

  function formatNumber(value) {
    if (typeof value !== 'number' || !Number.isFinite(value)) return '—';
    return Number.isInteger(value) ? String(value) : String(Math.round(value * 10) / 10);
  }

  function aqiLevel(aqi) {
    if (typeof aqi !== 'number' || !Number.isFinite(aqi)) return { text: '', tone: 'muted' };
    if (aqi <= 50) return { text: '优', tone: 'good' };
    if (aqi <= 100) return { text: '良', tone: 'fair' };
    if (aqi <= 150) return { text: '轻度污染', tone: 'warn' };
    if (aqi <= 200) return { text: '中度污染', tone: 'warn' };
    return { text: '重度污染', tone: 'bad' };
  }

  /**
   * 天气视图模型。
   * 规则：weather 为 null → “天气暂不可用”；
   *       aqi_status !== 'ok' 或 aqi 非数字（含 null）→ AQI “暂无”，绝不显示 0；
   *       aqi_status === 'ok' 且 aqi 为数字（包括合法的 0）→ 显示数值。
   */
  function weatherView(weather) {
    if (!weather || typeof weather !== 'object') {
      return {
        available: false,
        unavailableText: '天气暂不可用',
        hint: '天气数据源暂时无法获取，稍后刷新重试。',
      };
    }
    const city = typeof weather.city === 'string' && weather.city.trim() ? weather.city.trim() : '本地';
    const aqiOk =
      weather.aqi_status === 'ok' &&
      typeof weather.aqi === 'number' &&
      Number.isFinite(weather.aqi);
    const aqiInfo = aqiOk ? aqiLevel(weather.aqi) : { text: '', tone: 'muted' };
    return {
      available: true,
      city,
      tempText: `${formatNumber(weather.temp)}°`,
      highText: `最高 ${formatNumber(weather.high)}°`,
      lowText: `最低 ${formatNumber(weather.low)}°`,
      precipText: `降水 ${formatNumber(weather.precip)}%`,
      aqiText: aqiOk ? formatNumber(weather.aqi) : '暂无',
      aqiLabel: aqiOk ? aqiInfo.text : '',
      aqiTone: aqiOk ? aqiInfo.tone : 'muted',
      aqiAvailable: aqiOk,
      updatedText: formatTime(weather.updated_at),
    };
  }

  function sourceView(source) {
    const name = source && typeof source.name === 'string' && source.name.trim() ? source.name.trim() : '未知来源';
    const status = source && source.status;
    if (status === 'ok') {
      const items = source && typeof source.items === 'number' ? source.items : 0;
      return {
        tone: 'ok',
        symbol: '●',
        text: `正常 · ${items} 条`,
        title: `${name}：正常，${items} 条`,
      };
    }
    if (status === 'empty') {
      return {
        tone: 'empty',
        symbol: '○',
        text: '无内容',
        title: `${name}：来源正常，暂无符合条件的内容`,
      };
    }
    if (status === 'error') {
      const error =
        source && typeof source.error === 'string' && source.error.trim() ? source.error.trim() : '未知错误';
      return {
        tone: 'error',
        symbol: '!',
        text: `异常：${error}`,
        title: `${name}：异常，${error}`,
      };
    }
    return {
      tone: 'empty',
      symbol: '○',
      text: '状态未知',
      title: `${name}：状态未知`,
    };
  }

  /**
   * 由 /api/briefing/latest 数据推导展示模式：
   * ready / stale / refreshing / empty / first-failed / generating
   */
  function briefingMode(latest) {
    if (!latest || typeof latest !== 'object') return { mode: 'error' };
    const briefing = latest.briefing || null;
    const isStale = latest.is_stale === true;
    const lastAttempt = latest.last_attempt || null;
    const attemptStatus = lastAttempt ? lastAttempt.status : null;
    const active = attemptStatus === 'queued' || attemptStatus === 'running';

    if (briefing) {
      if (isStale) return { mode: 'stale', active: false };
      if (active) return { mode: 'refreshing', active: true, attemptStatus };
      return { mode: 'ready', active: false };
    }
    if (!lastAttempt) return { mode: 'empty', active: false };
    if (attemptStatus === 'failed') {
      return { mode: 'first-failed', active: false, error: lastAttempt.error || '' };
    }
    if (active) return { mode: 'generating', active: true, attemptStatus };
    // 契约禁止“无快照但最近尝试成功”，这里按暂无简报兜底。
    return { mode: 'empty', active: false };
  }

  function generationStatusText(attemptStatus) {
    return attemptStatus === 'queued' ? '排队中…' : '正在生成…';
  }

  function countUnfinished(todos) {
    if (!Array.isArray(todos)) return 0;
    return todos.filter((todo) => todo && !todo.done).length;
  }

  /**
   * 晚报待办提醒（本地模板拼接，不写入简报 payload、不调用模型）：
   * - 仅当 slot === 'evening' 且待办已成功加载时显示；
   * - 未完成数 N > 0 → “今日还有 N 项未完成”；N = 0 → “今日待办已全部完成”；
   * - 非晚报、待办尚未加载完成或加载失败 → 隐藏（避免误报 0 项）。
   */
  function eveningTodoReminder(input) {
    const opts = input && typeof input === 'object' ? input : {};
    const hidden = { visible: false, text: '', tone: 'none', count: null };
    if (opts.slot !== 'evening') return hidden;
    if (!opts.todosLoaded || opts.todosError) return hidden;
    const unfinished = countUnfinished(opts.todos);
    if (unfinished > 0) {
      return {
        visible: true,
        text: `今日还有 ${unfinished} 项未完成`,
        tone: 'pending',
        count: unfinished,
      };
    }
    return { visible: true, text: '今日待办已全部完成', tone: 'done', count: 0 };
  }

  return {
    slotLabel,
    parseIsoParts,
    formatDateTime,
    formatTime,
    formatShortDate,
    formatDateCn,
    formatNumber,
    aqiLevel,
    weatherView,
    sourceView,
    briefingMode,
    generationStatusText,
    countUnfinished,
    eveningTodoReminder,
  };
});
