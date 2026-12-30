'use strict';

/**
 * Preload：唯一向渲染进程暴露能力的桥。
 *
 * 安全约束：
 * - 渲染进程开启 contextIsolation、关闭 nodeIntegration；
 * - 这里只暴露有限的业务方法与两个事件订阅，不暴露 ipcRenderer、令牌、
 *   任意路径、任意 HTTP 或任意 IPC 通道；
 * - 所有方法都经 ipcRenderer.invoke 交给主进程处理与校验。
 */

const { contextBridge, ipcRenderer } = require('electron');

function invoke(channel, ...args) {
  return ipcRenderer.invoke(channel, ...args);
}

function subscribe(channel, callback) {
  if (typeof callback !== 'function') return () => {};
  const listener = (_event, payload) => {
    try {
      callback(payload);
    } catch {
      /* 渲染层回调异常不应影响主进程推送 */
    }
  };
  ipcRenderer.on(channel, listener);
  return () => {
    ipcRenderer.removeListener(channel, listener);
  };
}

const briefingApi = {
  // 简报与生成任务
  getLatestBriefing: () => invoke('briefing:latest'),
  refresh: () => invoke('briefing:generate'),
  getJob: (jobId) => invoke('briefing:job', jobId),

  // 待办
  listTodos: () => invoke('todos:list'),
  createTodo: (input) => invoke('todos:create', input),
  updateTodo: (id, patch) => invoke('todos:update', id, patch),
  deleteTodo: (id) => invoke('todos:delete', id),

  // 外链与系统通知（外链协议由主进程再校验一次）
  openExternal: (url) => invoke('shell:openExternal', url),
  notifyReady: (payload) => invoke('app:notifyReady', payload),

  // 后台状态、重试、日志与窗口
  getBackendStatus: () => invoke('app:getBackendStatus'),
  retryBackend: () => invoke('app:retryBackend'),
  openLogs: () => invoke('app:openLogs'),
  hideWindow: () => invoke('app:hide'),

  // 本地内容偏好与点击记录（仅写入本地数据目录）
  getPreferences: () => invoke('app:getPreferences'),
  savePreferences: (preferences) => invoke('app:savePreferences', preferences),
  recordNewsClick: (payload) => invoke('app:recordNewsClick', payload),

  // 主进程推送：后端状态变化（starting / ready / failed / stopped）
  onBackendStatus: (callback) => subscribe('backend:status', callback),
  // 主进程推送：窗口重新显示
  onWindowShown: (callback) => subscribe('app:shown', callback),
};

contextBridge.exposeInMainWorld('briefing', Object.freeze(briefingApi));
