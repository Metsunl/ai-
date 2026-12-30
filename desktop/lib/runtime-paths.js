'use strict';

/**
 * 运行时资源路径解析（开发期 vs electron-builder 打包期）。
 *
 * 打包后（app.isPackaged=true）process.resourcesPath 下布局：
 *   resources/server/briefing-server-0.1.0.jar
 *   resources/data/fixtures/
 *   resources/prompts/morning.txt
 *   resources/jre/bin/java.exe
 *
 * 优先级：
 * - server jar：BRIEFING_SERVER_JAR > bundled > dev
 * - fixtures：BRIEFING_FIXTURES_DIR > bundled > dev
 * - prompt：BRIEFING_LLM_PROMPT_PATH > bundled > dev
 * - java：BRIEFING_JAVA > bundled JRE（仅打包期且存在）> PATH 中的 `java`
 * - cwd：打包期 resourcesPath（绝不指向 app.asar）；开发期仓库根
 */

const path = require('node:path');

const SERVER_JAR_NAME = 'briefing-server-0.1.0.jar';

function nonEmpty(value) {
  return typeof value === 'string' && value.trim().length > 0 ? value.trim() : null;
}

/**
 * @param {object} options
 * @param {boolean} [options.isPackaged]
 * @param {string|null} [options.resourcesPath]
 * @param {string} [options.devRoot]              开发期仓库根（desktop/..）
 * @param {Record<string, string|undefined>} [options.env]
 * @param {(path: string) => boolean} [options.existsSync]
 */
function resolveRuntimePaths(options = {}) {
  const isPackaged = Boolean(options.isPackaged);
  const devRoot = options.devRoot || path.resolve(__dirname, '..', '..');
  const resourcesPath =
    typeof options.resourcesPath === 'string' && options.resourcesPath.trim().length > 0
      ? options.resourcesPath
      : null;
  const env = options.env || {};
  const existsSync = typeof options.existsSync === 'function' ? options.existsSync : () => false;
  const bundled = isPackaged && resourcesPath !== null;
  const baseDir = bundled ? resourcesPath : devRoot;

  const explicitJar = nonEmpty(env.BRIEFING_SERVER_JAR);
  const explicitFixtures = nonEmpty(env.BRIEFING_FIXTURES_DIR);
  const explicitPrompt = nonEmpty(env.BRIEFING_LLM_PROMPT_PATH);
  const explicitJava = nonEmpty(env.BRIEFING_JAVA);

  const serverJar = explicitJar
    ? path.resolve(explicitJar)
    : bundled
      ? path.join(resourcesPath, 'server', SERVER_JAR_NAME)
      : path.join(devRoot, 'server', 'target', SERVER_JAR_NAME);

  const fixturesDir = explicitFixtures
    ? path.resolve(explicitFixtures)
    : bundled
      ? path.join(resourcesPath, 'data', 'fixtures')
      : path.join(devRoot, 'data', 'fixtures');

  // 显式 env > bundled 路径（打包期）> dev 路径（开发期）。
  const promptPath = explicitPrompt
    ? path.resolve(explicitPrompt)
    : path.join(baseDir, 'prompts', 'morning.txt');

  let javaPath = 'java';
  let bundledJava = null;
  if (explicitJava) {
    javaPath = explicitJava;
  } else if (bundled) {
    const candidate = path.join(resourcesPath, 'jre', 'bin', 'java.exe');
    if (existsSync(candidate)) {
      bundledJava = candidate;
      javaPath = candidate;
    }
  }

  const cwd = bundled ? resourcesPath : devRoot;

  return {
    isPackaged,
    resourcesPath,
    bundled,
    serverJar,
    fixturesDir,
    promptPath,
    javaPath,
    bundledJava,
    cwd,
  };
}

module.exports = { SERVER_JAR_NAME, resolveRuntimePaths };
