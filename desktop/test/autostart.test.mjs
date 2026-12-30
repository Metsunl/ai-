import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const {
  LOGIN_ITEM_NAME,
  DEV_LOGIN_ITEM_NAME,
  isAutoStartSupported,
  buildLoginItemSettings,
  buildLoginItemQuery,
  getAutoStart,
  setAutoStart,
} = require('../lib/autostart.js');

const DEV_APP_PATH = 'C:\\AI-Briefing\\desktop';
const DEV_EXEC_PATH = 'C:\\AI-Briefing\\desktop\\node_modules\\electron\\dist\\electron.exe';
const PACKAGED_EXEC_PATH = 'C:\\Program Files\\AI Briefing\\AI-Briefing.exe';

const packagedContext = {
  isPackaged: true,
  platform: 'win32',
  execPath: PACKAGED_EXEC_PATH,
  appPath: 'C:\\Program Files\\AI Briefing\\resources\\app.asar',
};

const devContext = {
  isPackaged: false,
  platform: 'win32',
  execPath: DEV_EXEC_PATH,
  appPath: DEV_APP_PATH,
};

function fakeApp({ failSet = false, reportOpenAtLogin = null } = {}) {
  const state = { settings: null, query: null };
  return {
    state,
    setLoginItemSettings(settings) {
      if (failSet) throw new Error('registry write failed');
      state.settings = settings;
    },
    getLoginItemSettings(query) {
      state.query = query;
      if (reportOpenAtLogin !== null) {
        return { openAtLogin: reportOpenAtLogin, launchItems: [] };
      }
      const item =
        state.settings && state.settings.openAtLogin
          ? {
              name: state.settings.name,
              path: state.settings.path,
              // Electron 45.8.2 在 Windows 上实测 launchItems[].args 为空数组，
              // 即使 setLoginItemSettings 传入了开发期 args。
              args: [],
              scope: 'user',
              enabled: true,
            }
          : null;
      return {
        // Electron 45 在 Windows 上可能返回 openAtLogin=false 但 launchItems 包含已注册项。
        openAtLogin: false,
        launchItems: item ? [item] : [],
      };
    },
  };
}

test('autostart: 平台支持矩阵', () => {
  assert.equal(isAutoStartSupported('win32'), true);
  assert.equal(isAutoStartSupported('darwin'), true);
  assert.equal(isAutoStartSupported('linux'), false);
  assert.equal(isAutoStartSupported('freebsd'), false);
});

test('autostart: Windows 打包版注册应用可执行文件', () => {
  assert.deepEqual(buildLoginItemSettings(packagedContext, true), {
    openAtLogin: true,
    name: LOGIN_ITEM_NAME,
    path: PACKAGED_EXEC_PATH,
  });
  assert.deepEqual(buildLoginItemQuery(packagedContext), {
    path: PACKAGED_EXEC_PATH,
  });
});

test('autostart: 开发期注册 electron.exe 并传入应用目录', () => {
  assert.deepEqual(buildLoginItemSettings(devContext, true), {
    openAtLogin: true,
    name: DEV_LOGIN_ITEM_NAME,
    path: DEV_EXEC_PATH,
    args: [DEV_APP_PATH],
  });
  assert.deepEqual(buildLoginItemQuery(devContext), {
    path: DEV_EXEC_PATH,
    args: [DEV_APP_PATH],
  });
});

test('autostart: macOS 只使用登录项开关', () => {
  const mac = { ...packagedContext, platform: 'darwin' };
  assert.deepEqual(buildLoginItemSettings(mac, true), { openAtLogin: true });
  assert.deepEqual(buildLoginItemQuery(mac), {});
});

test('autostart: 读取当前登录项状态', () => {
  const app = fakeApp();
  assert.equal(getAutoStart(app, devContext), false);
  assert.deepEqual(app.state.query, buildLoginItemQuery(devContext));
  assert.equal(getAutoStart(app, { ...devContext, platform: 'linux' }), false);
});

test('autostart: Windows 通过 launchItems 识别自己的注册项', () => {
  const expected = buildLoginItemSettings(devContext, true);
  const makeApp = (item) => ({
    getLoginItemSettings: () => ({
      openAtLogin: false,
      launchItems: item ? [item] : [],
    }),
  });
  const matching = {
    name: expected.name,
    path: expected.path,
    args: [],
    scope: 'user',
    enabled: true,
  };

  assert.equal(getAutoStart(makeApp(matching), devContext), true);
  assert.equal(
    getAutoStart(makeApp({ ...matching, path: 'C:\\另一个\\electron.exe' }), devContext),
    false,
  );
  assert.equal(
    getAutoStart(makeApp({ ...matching, name: 'Another Entry' }), devContext),
    false,
  );
  assert.equal(getAutoStart(makeApp({ ...matching, enabled: false }), devContext), false);
});

test('autostart: Windows 开发模式 launchItems.args 为空时仍能识别并关闭', () => {
  const app = fakeApp();

  assert.deepEqual(setAutoStart(app, devContext, true), { ok: true, enabled: true });
  assert.equal(getAutoStart(app, devContext), true);

  assert.deepEqual(setAutoStart(app, devContext, false), { ok: true, enabled: false });
  assert.equal(getAutoStart(app, devContext), false);
});

test('autostart: macOS 使用 openAtLogin 状态', () => {
  const macContext = { ...packagedContext, platform: 'darwin' };
  const app = {
    getLoginItemSettings: () => ({ openAtLogin: true }),
  };
  assert.equal(getAutoStart(app, macContext), true);
});

test('autostart: 开启和关闭登录项时使用同一组查询参数', () => {
  const app = fakeApp();

  const enabled = setAutoStart(app, devContext, true);
  assert.deepEqual(enabled, { ok: true, enabled: true });
  assert.deepEqual(app.state.settings, buildLoginItemSettings(devContext, true));

  const disabled = setAutoStart(app, devContext, false);
  assert.deepEqual(disabled, { ok: true, enabled: false });
  assert.deepEqual(app.state.settings, buildLoginItemSettings(devContext, false));
  assert.deepEqual(app.state.query, buildLoginItemQuery(devContext));
});

test('autostart: 系统状态未同步时返回失败', () => {
  const app = fakeApp({ reportOpenAtLogin: false });
  assert.deepEqual(setAutoStart(app, devContext, true), {
    ok: false,
    error: '开机自启动设置未生效',
  });
});

test('autostart: 写入注册表失败时不抛出异常', () => {
  const app = fakeApp({ failSet: true });
  assert.deepEqual(setAutoStart(app, devContext, true), {
    ok: false,
    error: '设置开机自启动失败',
  });
});

test('autostart: 不支持平台拒绝写入', () => {
  let touched = false;
  const app = {
    setLoginItemSettings() {
      touched = true;
    },
    getLoginItemSettings() {
      touched = true;
      return { openAtLogin: false };
    },
  };
  assert.deepEqual(setAutoStart(app, { ...devContext, platform: 'linux' }, true), {
    ok: false,
    error: '当前平台不支持开机自启动',
  });
  assert.equal(touched, false);
});
