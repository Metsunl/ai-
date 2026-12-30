import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { readFileSync, readdirSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const F = require('../renderer/format.js');

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const FIXTURES_DIR = path.resolve(__dirname, '..', '..', 'contract', 'fixtures');

function loadFixtureData(name) {
  const raw = readFileSync(path.join(FIXTURES_DIR, name), 'utf8');
  const envelope = JSON.parse(raw);
  assert.equal(envelope.schema_version, 1, `${name} 应为 v1 包络`);
  assert.equal(envelope.error, null, `${name} 应为成功包络`);
  return envelope.data;
}

test('slotLabel: morning/evening/manual 中文标签', () => {
  assert.equal(F.slotLabel('morning'), '晨报');
  assert.equal(F.slotLabel('evening'), '晚报');
  assert.equal(F.slotLabel(null), '手动刷新');
  assert.equal(F.slotLabel('manual'), '简报');
});

test('时间格式化按 +08:00 字面量展示，不随系统时区变化', () => {
  const iso = '2026-12-29T08:00:31+08:00';
  assert.equal(F.formatDateTime(iso), '2026-12-29 08:00');
  assert.equal(F.formatDateTime(iso, { seconds: true }), '2026-12-29 08:00:31');
  assert.equal(F.formatTime(iso), '08:00');
  assert.equal(F.formatTime(iso, { seconds: true }), '08:00:31');
  assert.equal(F.formatShortDate(iso), '12-29 08:00');
  assert.equal(F.formatDateCn('2026-12-29'), '2026年12月29日');
  // 带小数秒的时间戳
  assert.equal(F.formatDateTime('2026-12-29T19:05:02.123456+08:00', { seconds: true }), '2026-12-29 19:05:02');
  // 非法输入不抛异常
  assert.equal(F.formatDateTime(null), '—');
  assert.equal(F.formatTime('not-a-date'), '—');
  assert.equal(F.formatDateTime(''), '—');
});

test('weatherView: 正常天气包含高低温、降水与 AQI', () => {
  const view = F.weatherView(loadFixtureData('briefing-latest.ready.json').briefing.weather);
  assert.equal(view.available, true);
  assert.equal(view.city, '成都');
  assert.equal(view.tempText, '7°');
  assert.equal(view.highText, '最高 11°');
  assert.equal(view.lowText, '最低 4°');
  assert.equal(view.precipText, '降水 20%');
  assert.equal(view.aqiText, '62');
  assert.equal(view.aqiLabel, '良');
  assert.equal(view.aqiAvailable, true);
  assert.equal(view.updatedText, '08:00');
});

test('weatherView: weather=null 显示天气暂不可用', () => {
  const view = F.weatherView(loadFixtureData('briefing-latest.evening.json').briefing.weather);
  assert.equal(view.available, false);
  assert.equal(view.unavailableText, '天气暂不可用');
});

test('weatherView: AQI 不可用时显示“暂无”，绝不显示 0', () => {
  const staleWeather = loadFixtureData('briefing-latest.stale.json').briefing.weather;
  assert.equal(staleWeather.aqi, null);
  assert.equal(staleWeather.aqi_status, 'unavailable');
  const view = F.weatherView(staleWeather);
  assert.equal(view.available, true);
  assert.equal(view.aqiText, '暂无');
  assert.equal(view.aqiAvailable, false);
  assert.equal(view.aqiLabel, '');
  assert.notEqual(view.aqiText, '0');

  // 即使后端异常地把 aqi 写成 0，只要状态是 unavailable 也不能显示为 0
  const inconsistent = F.weatherView({ ...staleWeather, aqi: 0 });
  assert.equal(inconsistent.aqiText, '暂无');
  assert.equal(inconsistent.aqiAvailable, false);

  // 状态为 ok 且值为数字 0 是合法读数，应如实显示 0
  const zeroOk = F.weatherView({ ...staleWeather, aqi: 0, aqi_status: 'ok', aqi_updated_at: '2026-12-29T08:00:00+08:00' });
  assert.equal(zeroOk.aqiText, '0');
  assert.equal(zeroOk.aqiAvailable, true);
});

test('weatherView: 小数温度做适度取整且不产生 NaN', () => {
  const base = loadFixtureData('briefing-latest.ready.json').briefing.weather;
  const view = F.weatherView({ ...base, temp: 12.34, high: 14.06, low: -1.5, precip: 0 });
  assert.equal(view.tempText, '12.3°');
  assert.equal(view.highText, '最高 14.1°');
  assert.equal(view.lowText, '最低 -1.5°');
  assert.equal(view.precipText, '降水 0%');
  assert.equal(F.weatherView({ ...base, temp: 'warm' }).tempText, '—°');
});

test('sourceView: ok / empty / error 三态可区分', () => {
  const sources = loadFixtureData('briefing-latest.ready.json').briefing.sources;
  const ok = F.sourceView(sources[0]);
  assert.equal(ok.tone, 'ok');
  assert.equal(ok.text, '正常 · 5 条');
  assert.equal(F.sourceView(sources[2]).tone, 'empty');
  assert.equal(F.sourceView(sources[2]).text, '无内容');
  const error = F.sourceView(sources[3]);
  assert.equal(error.tone, 'error');
  assert.equal(error.text, '异常：timeout');
  assert.match(error.title, /TechCrunch AI/);
  // 三种状态的符号与颜色 tone 均不同
  assert.equal(new Set([ok.symbol, F.sourceView(sources[2]).symbol, error.symbol]).size, 3);
  assert.equal(new Set([ok.tone, F.sourceView(sources[2]).tone, error.tone]).size, 3);
});

test('briefingMode: 覆盖契约中全部 latest fixture 的展示状态', () => {
  const cases = {
    'briefing-latest.ready.json': 'ready',
    'briefing-latest.manual.json': 'ready',
    'briefing-latest.evening.json': 'ready',
    'briefing-latest.running.json': 'refreshing',
    'briefing-latest.stale.json': 'stale',
    'briefing-latest.empty.json': 'empty',
    'briefing-latest.failed-no-snapshot.json': 'first-failed',
    'briefing-latest.running-no-snapshot.json': 'generating',
  };
  for (const [file, expected] of Object.entries(cases)) {
    const data = loadFixtureData(file);
    const mode = F.briefingMode(data);
    assert.equal(mode.mode, expected, `${file} → ${expected}`);
  }

  // 所有 latest fixture 均被覆盖，新增 fixture 时提醒补测试
  const latestFixtures = readdirSync(FIXTURES_DIR).filter(
    (name) => name.startsWith('briefing-latest.') && name.endsWith('.json'),
  );
  assert.deepEqual([...latestFixtures].sort(), Object.keys(cases).sort());

  const stale = F.briefingMode(loadFixtureData('briefing-latest.stale.json'));
  assert.equal(stale.mode, 'stale');
  assert.equal(stale.active, false);

  const running = F.briefingMode(loadFixtureData('briefing-latest.running.json'));
  assert.equal(running.active, true);
  assert.equal(running.attemptStatus, 'running');

  const failed = F.briefingMode(loadFixtureData('briefing-latest.failed-no-snapshot.json'));
  assert.match(failed.error, /LLM/);

  // 无快照 + queued 也属于生成中
  assert.equal(
    F.briefingMode({ briefing: null, is_stale: false, last_attempt: { status: 'queued', finished_at: null, error: null } }).mode,
    'generating',
  );
  // 手动 fixture 的 slot 为 null
  assert.equal(F.slotLabel(loadFixtureData('briefing-latest.manual.json').briefing.slot), '手动刷新');
});

test('generationStatusText 与 countUnfinished', () => {
  assert.equal(F.generationStatusText('queued'), '排队中…');
  assert.equal(F.generationStatusText('running'), '正在生成…');
  assert.equal(F.countUnfinished([{ done: false }, { done: true }, { done: false }]), 2);
  assert.equal(F.countUnfinished([]), 0);
  assert.equal(F.countUnfinished(null), 0);
});

test('eveningTodoReminder: 晚报按未完成数量拼接本地提醒，非晚报/未加载/失败均隐藏', () => {
  const todos = loadFixtureData('todos.list.json'); // 契约 fixture：1 项未完成 + 1 项已完成
  assert.equal(F.countUnfinished(todos), 1);

  const evening = F.eveningTodoReminder({ slot: 'evening', todos, todosLoaded: true, todosError: null });
  assert.deepEqual(evening, { visible: true, text: '今日还有 1 项未完成', tone: 'pending', count: 1 });

  const twoPending = [{ done: false }, { done: false }, { done: true }];
  assert.equal(
    F.eveningTodoReminder({ slot: 'evening', todos: twoPending, todosLoaded: true, todosError: null }).text,
    '今日还有 2 项未完成',
  );

  for (const list of [[], [{ done: true }, { done: true }]]) {
    const done = F.eveningTodoReminder({ slot: 'evening', todos: list, todosLoaded: true, todosError: null });
    assert.deepEqual(done, { visible: true, text: '今日待办已全部完成', tone: 'done', count: 0 });
  }

  // 非晚报一律隐藏（即使有待办）
  for (const slot of ['morning', null, undefined, 'other']) {
    const result = F.eveningTodoReminder({ slot, todos, todosLoaded: true, todosError: null });
    assert.equal(result.visible, false);
    assert.equal(result.text, '');
  }

  // 待办尚未加载完成或加载失败：隐藏，不能误报“0 项未完成/已全部完成”
  for (const input of [
    { slot: 'evening', todos: [], todosLoaded: false, todosError: null },
    { slot: 'evening', todos, todosLoaded: false, todosError: null },
    { slot: 'evening', todos: [], todosLoaded: true, todosError: { code: 'BACKEND_UNAVAILABLE', message: 'x' } },
    { slot: 'evening', todos: [{ done: true }], todosLoaded: true, todosError: { code: 'X', message: 'y' } },
    { slot: 'evening', todos: [], todosLoaded: true, todosError: { code: 'X', message: 'y' } },
  ]) {
    const result = F.eveningTodoReminder(input);
    assert.equal(result.visible, false, JSON.stringify(input));
    assert.equal(result.text, '');
  }

  // 非法输入安全兜底
  assert.equal(F.eveningTodoReminder().visible, false);
  assert.equal(F.eveningTodoReminder({ slot: 'evening', todosLoaded: true }).text, '今日待办已全部完成');

  // 与晚报 fixture 的 slot 联动
  const eveningFixture = loadFixtureData('briefing-latest.evening.json');
  assert.equal(
    F.eveningTodoReminder({
      slot: eveningFixture.briefing.slot,
      todos,
      todosLoaded: true,
      todosError: null,
    }).text,
    '今日还有 1 项未完成',
  );
});
