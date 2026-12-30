import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const {
  ALLOWED_EXTERNAL_PROTOCOLS,
  MAX_URL_LENGTH,
  checkExternalUrl,
  isAllowedExternalUrl,
} = require('../lib/url-policy.js');

test('url-policy: 只允许 http 与 https 协议', () => {
  assert.deepEqual([...ALLOWED_EXTERNAL_PROTOCOLS], ['http:', 'https:']);
});

test('url-policy: 允许 http/https 链接并规范化', () => {
  const okUrls = [
    'https://example.com/news/desktop-notes',
    'http://example.com',
    'http://example.com:8080/path?x=1&y=2#frag',
    'HTTPS://EXAMPLE.COM/Path',
    '  https://example.com/trimmed  ',
    'https://sub.domain.example.co.uk/a/b',
  ];
  for (const url of okUrls) {
    assert.equal(isAllowedExternalUrl(url), true, `应允许 ${url}`);
    const checked = checkExternalUrl(url);
    assert.equal(checked.ok, true, `应允许 ${url}`);
    assert.match(checked.href, /^https?:\/\//);
  }
  assert.equal(checkExternalUrl('HTTPS://EXAMPLE.COM/Path').href, 'https://example.com/Path');
});

test('url-policy: 拒绝所有非 http/https 协议', () => {
  const blocked = [
    'javascript:alert(1)',
    'JavaScript:alert(1)',
    '  javascript:alert(1)',
    'java\tscript:alert(1)',
    'data:text/html,<script>alert(1)</script>',
    'file:///C:/Windows/System32/calc.exe',
    'file://server/share/file',
    'ftp://example.com/file',
    'mailto:someone@example.com',
    'tel:+8612345678',
    'sms:12345',
    'ms-msdt:/id PCWDiagnostic',
    'search-ms:query=test',
    'vbscript:msgbox(1)',
    'about:blank',
    'chrome://settings',
    'blob:https://example.com/123',
    'shell:startup',
    'briefing:latest',
    '//example.com/no-scheme',
    'example.com/no-scheme',
  ];
  for (const url of blocked) {
    assert.equal(isAllowedExternalUrl(url), false, `应拒绝 ${JSON.stringify(url)}`);
    const checked = checkExternalUrl(url);
    assert.equal(checked.ok, false, `应拒绝 ${JSON.stringify(url)}`);
    assert.equal(typeof checked.reason, 'string');
  }
});

test('url-policy: 拒绝空值、非字符串与畸形链接', () => {
  const invalid = [
    '',
    '   ',
    null,
    undefined,
    123,
    true,
    {},
    ['https://example.com'],
    'http://',
    'https://',
    'https://exa mple.com',
    'https://example.com/\nnext',
    'https://example.com/\u0000',
    `https://example.com/${'a'.repeat(MAX_URL_LENGTH + 10)}`,
  ];
  for (const value of invalid) {
    const checked = checkExternalUrl(value);
    assert.equal(checked.ok, false, `应拒绝 ${String(value).slice(0, 40)}`);
    assert.equal(isAllowedExternalUrl(value), false);
  }
});
