'use strict';

/**
 * 外链协议白名单。
 *
 * 渲染进程只能把 URL 交给主进程，由主进程在这里解析校验后才调用
 * shell.openExternal。只允许 http: / https:，其余协议（javascript:、file:、
 * ms-msdt:、smb:、mailto: 等）一律拒绝。
 */

const ALLOWED_EXTERNAL_PROTOCOLS = Object.freeze(['http:', 'https:']);
const MAX_URL_LENGTH = 2048;
const CONTROL_CHAR_RE = /[\u0000-\u001f\u007f]/;

/**
 * @param {unknown} input
 * @returns {{ok: true, href: string} | {ok: false, reason: string, protocol?: string}}
 */
function checkExternalUrl(input) {
  if (typeof input !== 'string') {
    return { ok: false, reason: '链接必须是字符串' };
  }
  const raw = input.trim();
  if (raw.length === 0) {
    return { ok: false, reason: '链接不能为空' };
  }
  if (raw.length > MAX_URL_LENGTH) {
    return { ok: false, reason: '链接过长' };
  }
  if (CONTROL_CHAR_RE.test(raw)) {
    return { ok: false, reason: '链接包含非法控制字符' };
  }

  let parsed;
  try {
    parsed = new URL(raw);
  } catch {
    return { ok: false, reason: '链接格式无效' };
  }

  if (!ALLOWED_EXTERNAL_PROTOCOLS.includes(parsed.protocol)) {
    return { ok: false, reason: '仅支持打开 http 或 https 链接', protocol: parsed.protocol };
  }
  if (!parsed.hostname) {
    return { ok: false, reason: '链接缺少主机名' };
  }
  return { ok: true, href: parsed.href };
}

/**
 * @param {unknown} input
 * @returns {boolean}
 */
function isAllowedExternalUrl(input) {
  return checkExternalUrl(input).ok;
}

module.exports = {
  ALLOWED_EXTERNAL_PROTOCOLS,
  MAX_URL_LENGTH,
  checkExternalUrl,
  isAllowedExternalUrl,
};
