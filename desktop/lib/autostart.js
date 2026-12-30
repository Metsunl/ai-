'use strict';

/**
 * 开机自启动（Electron 登录项）封装。
 *
 * - 打包版注册应用可执行文件；开发期使用 electron.exe + 应用目录。
 * - 仅 Windows/macOS 支持；其他平台由调用方禁用入口。
 * - 所有 Electron API 都通过参数注入，便于 Node 单测。
 */

const path = require('node:path');

const LOGIN_ITEM_NAME = 'AI Briefing';
const DEV_LOGIN_ITEM_NAME = 'AI Briefing (Dev)';

function isAutoStartSupported(platform) {
  return platform === 'win32' || platform === 'darwin';
}

function loginItemName(isPackaged) {
  return isPackaged ? LOGIN_ITEM_NAME : DEV_LOGIN_ITEM_NAME;
}

function buildLoginItemSettings(context, openAtLogin) {
  const { isPackaged, platform, execPath, appPath } = context;
  const settings = { openAtLogin: Boolean(openAtLogin) };
  if (platform === 'win32') {
    settings.name = loginItemName(isPackaged);
    settings.path = execPath;
    if (!isPackaged) settings.args = [appPath];
  }
  return settings;
}

function buildLoginItemQuery(context) {
  const { isPackaged, platform, execPath, appPath } = context;
  const query = {};
  if (platform === 'win32') {
    query.path = execPath;
    if (!isPackaged) query.args = [appPath];
  }
  return query;
}

function samePath(left, right) {
  if (typeof left !== 'string' || typeof right !== 'string') return false;
  return path.win32.normalize(left).toLowerCase() === path.win32.normalize(right).toLowerCase();
}

/**
 * Windows 上以 launchItems 为准：Electron 45 在已写入登录项时仍可能返回
 * openAtLogin=false，且开发模式的 launchItems[].args 在部分版本上会返回空数组。
 * name 已经区分打包版/开发版，因此只按 name/path 匹配，并尊重任务管理器中的禁用状态。
 */
function findWindowsLoginItem(result, context) {
  if (!result || !Array.isArray(result.launchItems)) return false;
  const expected = buildLoginItemSettings(context, true);
  return result.launchItems.some((item) => {
    if (!item || item.enabled === false) return false;
    return item.name === expected.name && samePath(item.path, expected.path);
  });
}

function getAutoStart(appLike, context) {
  if (!isAutoStartSupported(context.platform)) return false;
  try {
    const result = appLike.getLoginItemSettings(buildLoginItemQuery(context));
    if (!result) return false;
    if (context.platform === 'win32') return findWindowsLoginItem(result, context);
    return Boolean(result.openAtLogin);
  } catch {
    return false;
  }
}

function setAutoStart(appLike, context, enabled) {
  if (!isAutoStartSupported(context.platform)) {
    return { ok: false, error: '当前平台不支持开机自启动' };
  }
  try {
    appLike.setLoginItemSettings(buildLoginItemSettings(context, enabled));
  } catch {
    return { ok: false, error: '设置开机自启动失败' };
  }
  const actual = getAutoStart(appLike, context);
  if (actual !== Boolean(enabled)) {
    return { ok: false, error: '开机自启动设置未生效' };
  }
  return { ok: true, enabled: actual };
}

module.exports = {
  LOGIN_ITEM_NAME,
  DEV_LOGIN_ITEM_NAME,
  isAutoStartSupported,
  buildLoginItemSettings,
  buildLoginItemQuery,
  getAutoStart,
  setAutoStart,
};
