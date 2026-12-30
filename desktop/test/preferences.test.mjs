import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const {
  TOPIC_CATALOG,
  TOPIC_IDS,
  DEFAULT_TOPICS,
  PreferencesStore,
  normalizeTopics,
} = require('../lib/preferences.js');

function tempStore(options = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'briefing-preferences-'));
  const fixedNow = new Date('2026-12-30T01:02:03.000Z');
  const store = new PreferencesStore(dir, {
    now: () => fixedNow,
    ...options,
  });
  return { dir, store, fixedNow };
}

test('preferences: 首次读取返回默认话题并要求引导', () => {
  const { dir, store } = tempStore();
  try {
    const data = store.read();
    assert.equal(data.onboarded, false);
    assert.deepEqual(
      data.topics,
      [...DEFAULT_TOPICS],
    );
    assert.deepEqual(
      data.topicCatalog.map((topic) => topic.id),
      [...TOPIC_IDS],
    );
    assert.equal(TOPIC_CATALOG.length, 7);
    assert.deepEqual(data.topics, ['ai', 'dev', 'product']);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('preferences: 保存时过滤未知/重复话题并原子地标记已完成引导', () => {
  const { dir, store, fixedNow } = tempStore();
  try {
    const result = store.save({ topics: ['dev', 'unknown', 'dev', 'ai'] });
    assert.equal(result.ok, true);
    assert.equal(result.data.onboarded, true);
    assert.deepEqual(result.data.topics, ['dev', 'ai']);

    const file = JSON.parse(fs.readFileSync(path.join(dir, 'preferences.json'), 'utf8'));
    assert.deepEqual(file, {
      version: 1,
      onboarded: true,
      topics: ['dev', 'ai'],
      updated_at: fixedNow.toISOString(),
    });
    assert.equal(store.read().onboarded, true);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('preferences: 没有有效话题时拒绝保存', () => {
  const { dir, store } = tempStore();
  try {
    for (const input of [
      null,
      {},
      { topics: 'ai' },
      { topics: [] },
      { topics: ['unknown'] },
      { topics: [1, 'unknown'] },
    ]) {
      const result = store.save(input);
      assert.equal(result.ok, false, `应拒绝 ${JSON.stringify(input)}`);
      if (result.ok === false) assert.equal(result.error.code, 'INVALID_REQUEST');
    }
    // 唯一合法项仍应能保存
    assert.equal(store.save({ topics: [1, 'ai', 'unknown'] }).ok, true);
    assert.deepEqual(store.read().topics, ['ai']);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('preferences: 损坏的偏好文件回退到默认值', () => {
  const { dir, store } = tempStore();
  try {
    fs.mkdirSync(dir, { recursive: true });
    fs.writeFileSync(path.join(dir, 'preferences.json'), '{broken', 'utf8');
    const data = store.read();
    assert.equal(data.onboarded, false);
    assert.deepEqual(data.topics, ['ai', 'dev', 'product']);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('preferences: 记录新闻点击时只保留本地需要的字段', () => {
  const { dir, store, fixedNow } = tempStore();
  try {
    const result = store.recordClick({
      title: '  OpenAI 发布新模型 \u0000 ',
      summary: '一段摘要',
      source: 'Hacker News',
      url: 'https://example.com/should-not-be-stored',
      extra: 'ignored',
    });
    assert.equal(result.ok, true);
    const lines = fs.readFileSync(path.join(dir, 'interactions.jsonl'), 'utf8').trim().split('\n');
    assert.equal(lines.length, 1);
    const record = JSON.parse(lines[0]);
    assert.deepEqual(record, {
      at: fixedNow.toISOString(),
      title: 'OpenAI 发布新模型',
      summary: '一段摘要',
      source: 'Hacker News',
    });
    assert.equal(JSON.stringify(record).includes('example.com'), false);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('preferences: 点击记录拒绝空标题和非法结构', () => {
  const { dir, store } = tempStore();
  try {
    for (const input of [null, 'x', {}, { title: '  ' }, { title: 123 }]) {
      const result = store.recordClick(input);
      assert.equal(result.ok, false, `应拒绝 ${JSON.stringify(input)}`);
      if (result.ok === false) assert.equal(result.error.code, 'INVALID_REQUEST');
    }
    assert.equal(fs.existsSync(path.join(dir, 'interactions.jsonl')), false);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('preferences: 忽略未知版本的偏好文件', () => {
  const { dir, store } = tempStore();
  try {
    fs.writeFileSync(
      path.join(dir, 'preferences.json'),
      JSON.stringify({ version: 99, onboarded: true, topics: ['science'] }),
      'utf8',
    );
    const data = store.read();
    assert.equal(data.onboarded, false);
    assert.deepEqual(data.topics, [...DEFAULT_TOPICS]);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('preferences: 文本按 code point 截断，不切开 emoji', () => {
  const { dir, store } = tempStore();
  try {
    // 299 个 a + 1 个 emoji：按 UTF-16 slice(0, 300) 会留下半个代理对。
    const title = 'a'.repeat(299) + '😀' + 'b';
    assert.equal(store.recordClick({ title }).ok, true);
    const line = fs.readFileSync(path.join(dir, 'interactions.jsonl'), 'utf8').trim();
    const record = JSON.parse(line);
    assert.equal(record.title, 'a'.repeat(299) + '😀');
    assert.equal([...record.title].length, 300);
    assert.equal(record.title.length, 301);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('preferences: 点击日志超过阈值时只保留最近 N 条', () => {
  const { dir, store } = tempStore({ maxInteractionBytes: 1, maxInteractionEvents: 3 });
  try {
    for (let index = 0; index < 5; index += 1) {
      assert.equal(store.recordClick({ title: `点击 ${index}` }).ok, true);
    }
    const lines = fs.readFileSync(path.join(dir, 'interactions.jsonl'), 'utf8').trim().split('\n');
    assert.equal(lines.length, 3);
    assert.equal(JSON.parse(lines[0]).title, '点击 2');
    assert.equal(JSON.parse(lines[2]).title, '点击 4');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('preferences: normalizeTopics 去重并保持已知话题顺序', () => {
  assert.deepEqual(normalizeTopics(['life', 'ai', 'life', 'unknown', null, 2]), ['life', 'ai']);
  assert.deepEqual(normalizeTopics('ai'), []);
  assert.deepEqual(normalizeTopics(undefined), []);
});
