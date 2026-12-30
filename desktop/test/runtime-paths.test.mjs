import test from 'node:test';
import assert from 'node:assert/strict';
import path from 'node:path';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const { resolveRuntimePaths, SERVER_JAR_NAME } = require('../lib/runtime-paths.js');

const DEV_ROOT = path.join('C:', 'repo');
const RESOURCES = path.join('C:', 'Program Files', 'AI Briefing', 'resources');
const BUNDLED_JAVA = path.join(RESOURCES, 'jre', 'bin', 'java.exe');

test('runtime-paths: 开发期保持仓库路径与 PATH 中的 java 默认行为', () => {
  const result = resolveRuntimePaths({
    isPackaged: false,
    resourcesPath: path.join('C:', 'electron', 'resources'),
    devRoot: DEV_ROOT,
    env: {},
    // 开发期即使存在 bundled JRE 候选路径也不能切换，仍使用 PATH 中的 java
    existsSync: () => true,
  });
  assert.equal(result.isPackaged, false);
  assert.equal(result.bundled, false);
  assert.equal(result.serverJar, path.join(DEV_ROOT, 'server', 'target', SERVER_JAR_NAME));
  assert.equal(result.fixturesDir, path.join(DEV_ROOT, 'data', 'fixtures'));
  assert.equal(result.promptPath, path.join(DEV_ROOT, 'prompts', 'morning.txt'));
  assert.equal(result.javaPath, 'java');
  assert.equal(result.bundledJava, null);
  assert.equal(result.cwd, DEV_ROOT);
});

test('runtime-paths: 打包期使用 resources 下的 bundled server/fixtures/prompts/JRE', () => {
  const result = resolveRuntimePaths({
    isPackaged: true,
    resourcesPath: RESOURCES,
    devRoot: DEV_ROOT,
    env: {},
    existsSync: (p) => p === BUNDLED_JAVA,
  });
  assert.equal(result.isPackaged, true);
  assert.equal(result.bundled, true);
  assert.equal(result.resourcesPath, RESOURCES);
  assert.equal(result.serverJar, path.join(RESOURCES, 'server', SERVER_JAR_NAME));
  assert.equal(result.fixturesDir, path.join(RESOURCES, 'data', 'fixtures'));
  assert.equal(result.promptPath, path.join(RESOURCES, 'prompts', 'morning.txt'));
  assert.equal(result.javaPath, BUNDLED_JAVA);
  assert.equal(result.bundledJava, BUNDLED_JAVA);
  // cwd 必须是 resourcesPath，不能指向 app.asar 内部（asar 内不是真实工作目录）
  assert.equal(result.cwd, RESOURCES);
  assert.equal(result.cwd.includes('app.asar'), false);
  assert.equal(SERVER_JAR_NAME, 'briefing-server-0.1.0.jar');
});

test('runtime-paths: 打包期 bundled JRE 不存在时回退系统 java，其余仍用 bundled 资源', () => {
  const result = resolveRuntimePaths({
    isPackaged: true,
    resourcesPath: RESOURCES,
    devRoot: DEV_ROOT,
    env: {},
    existsSync: () => false,
  });
  assert.equal(result.javaPath, 'java');
  assert.equal(result.bundledJava, null);
  assert.equal(result.serverJar, path.join(RESOURCES, 'server', SERVER_JAR_NAME));
  assert.equal(result.fixturesDir, path.join(RESOURCES, 'data', 'fixtures'));
  assert.equal(result.promptPath, path.join(RESOURCES, 'prompts', 'morning.txt'));
  assert.equal(result.cwd, RESOURCES);
});

test('runtime-paths: 显式环境变量优先于 bundled 与 dev 默认值', () => {
  const env = {
    BRIEFING_SERVER_JAR: path.join('D:', 'custom', 'server.jar'),
    BRIEFING_FIXTURES_DIR: path.join('D:', 'custom', 'fixtures'),
    BRIEFING_LLM_PROMPT_PATH: path.join('D:', 'custom', 'prompt.txt'),
    BRIEFING_JAVA: path.join('D:', 'custom jre', 'bin', 'java.exe'),
  };
  const packaged = resolveRuntimePaths({
    isPackaged: true,
    resourcesPath: RESOURCES,
    devRoot: DEV_ROOT,
    env,
    existsSync: () => true,
  });
  assert.equal(packaged.serverJar, path.resolve(env.BRIEFING_SERVER_JAR));
  assert.equal(packaged.fixturesDir, path.resolve(env.BRIEFING_FIXTURES_DIR));
  assert.equal(packaged.promptPath, path.resolve(env.BRIEFING_LLM_PROMPT_PATH));
  assert.equal(packaged.javaPath, env.BRIEFING_JAVA);
  assert.equal(packaged.bundledJava, null);
  assert.equal(packaged.cwd, RESOURCES);

  const dev = resolveRuntimePaths({
    isPackaged: false,
    devRoot: DEV_ROOT,
    env,
    existsSync: () => false,
  });
  assert.equal(dev.serverJar, path.resolve(env.BRIEFING_SERVER_JAR));
  assert.equal(dev.fixturesDir, path.resolve(env.BRIEFING_FIXTURES_DIR));
  assert.equal(dev.promptPath, path.resolve(env.BRIEFING_LLM_PROMPT_PATH));
  assert.equal(dev.javaPath, env.BRIEFING_JAVA);
  assert.equal(dev.cwd, DEV_ROOT);

  // 显式 BRIEFING_JAVA 为命令名（非绝对路径）时保持原样
  const commandJava = resolveRuntimePaths({
    isPackaged: true,
    resourcesPath: RESOURCES,
    devRoot: DEV_ROOT,
    env: { BRIEFING_JAVA: 'custom-java' },
    existsSync: () => true,
  });
  assert.equal(commandJava.javaPath, 'custom-java');

  // 相对 BRIEFING_LLM_PROMPT_PATH 在打包期/开发期都解析为绝对路径（作为唯一来源传给 BackendManager）
  const relativePromptEnv = path.join('relative', 'prompt.txt');
  for (const isPackaged of [true, false]) {
    const rel = resolveRuntimePaths({
      isPackaged,
      resourcesPath: RESOURCES,
      devRoot: DEV_ROOT,
      env: { BRIEFING_LLM_PROMPT_PATH: relativePromptEnv },
      existsSync: () => true,
    });
    assert.equal(rel.promptPath, path.resolve(relativePromptEnv));
    assert.equal(path.isAbsolute(rel.promptPath), true);
  }
});

test('runtime-paths: 空白环境变量视为未设置，回退默认路径', () => {
  const result = resolveRuntimePaths({
    isPackaged: true,
    resourcesPath: RESOURCES,
    devRoot: DEV_ROOT,
    env: {
      BRIEFING_SERVER_JAR: '   ',
      BRIEFING_FIXTURES_DIR: '',
      BRIEFING_LLM_PROMPT_PATH: ' \t ',
      BRIEFING_JAVA: '',
    },
    existsSync: (p) => p === BUNDLED_JAVA,
  });
  assert.equal(result.serverJar, path.join(RESOURCES, 'server', SERVER_JAR_NAME));
  assert.equal(result.fixturesDir, path.join(RESOURCES, 'data', 'fixtures'));
  assert.equal(result.promptPath, path.join(RESOURCES, 'prompts', 'morning.txt'));
  assert.equal(result.javaPath, BUNDLED_JAVA);
});
