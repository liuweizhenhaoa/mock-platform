#!/usr/bin/env node
/**
 * mock-frontend-sdk 一键接入 CLI（零依赖，Node >= 18，随包分发）。
 *
 *   npx mock-frontend-sdk init  [dir] --project <projectCode> --env <envCode> [选项]
 *   npx mock-frontend-sdk check [dir] [--sdk-version 1.1.0] [选项]
 *
 * 退出码：0 成功；1 check 校验失败（或 --strict 下 SDK 需升级）；2 用法 / 平台鉴权 / 读写错误。
 * 平台不可达时 init 回退到 --paths（缺省 /api/**），check 只跳过升级检查，不误报「已是最新」。
 */
import { existsSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { CONFIG_FILE_NAME, DEFAULT_PLATFORM_BASE, isCatchAllPath, validateConfig } from '../src/config.js';
import { loadConfigFile } from '../src/config-file.js';
import {
  DEFAULT_FALLBACK_PATHS,
  SCAFFOLD_FRAMEWORKS,
  SCAFFOLD_ROUTES,
  buildScaffoldConfig,
  mergePlatformPaths,
  nextSteps,
  normalizeFramework,
  normalizeRoute,
  parsePathsOption,
  scaffoldFiles
} from '../src/scaffold.js';
import { classifySdkVersion } from '../src/sdk-version.js';
import { SDK_VERSION } from '../src/version.js';

const BOOLEAN_FLAGS = new Set(['offline', 'force', 'json', 'strict', 'help', 'version']);
const VALUE_FLAGS = new Set([
  'project', 'project-code', 'env', 'env-code', 'platform', 'framework', 'route', 'paths',
  'token', 'config-token', 'config', 'sdk-version'
]);
const ALIASES = { 'project-code': 'project', 'env-code': 'env', 'config-token': 'token' };

class CliError extends Error {
  constructor(message, exitCode = 2) {
    super(message);
    this.exitCode = exitCode;
  }
}

function parseArgs(argv) {
  const options = {};
  const positionals = [];
  for (let index = 0; index < argv.length; index += 1) {
    const token = argv[index];
    if (token === '-h') {
      options.help = true;
      continue;
    }
    if (token === '-v') {
      options.version = true;
      continue;
    }
    if (!token.startsWith('--')) {
      positionals.push(token);
      continue;
    }
    const eq = token.indexOf('=');
    const rawName = eq >= 0 ? token.slice(2, eq) : token.slice(2);
    const name = ALIASES[rawName] || rawName;
    if (BOOLEAN_FLAGS.has(name)) {
      if (eq >= 0) {
        throw new CliError(`--${rawName} 是开关参数，不接受取值`);
      }
      options[name] = true;
      continue;
    }
    if (!VALUE_FLAGS.has(name)) {
      throw new CliError(`未知参数 --${rawName}（--help 查看用法）`);
    }
    let value;
    if (eq >= 0) {
      value = token.slice(eq + 1);
    } else {
      value = argv[index + 1];
      if (value === undefined || value.startsWith('--')) {
        throw new CliError(`--${rawName} 缺少取值`);
      }
      index += 1;
    }
    options[name] = value;
  }
  return { options, positionals };
}

function usage() {
  return `mock-frontend-sdk ${SDK_VERSION} —— Mock 平台前端一键接入脚手架

用法：
  npx mock-frontend-sdk init  [dir] --project <code> --env <code> [选项]
  npx mock-frontend-sdk check [dir] [选项]
  npx mock-frontend-sdk --version | --help

init 选项：
  --project, --project-code <code>   项目编码（必填）
  --env, --env-code <code>           环境编码（必填）
  --framework vite|next|webpack      代理模板类型（默认 vite）
  --route sdk|plugin                 vite 路线：sdk=浏览器改写（默认），plugin=插件代理
  --platform <url>                   平台地址（默认 ${DEFAULT_PLATFORM_BASE}）
  --paths /a/**,/b                   平台不可达或 enabled=false 时的本地兜底路径（也是离线必填项）
  --token, --config-token <token>    认证模式下的只读配置 token（写进 mock.config.json）
  --offline                          不访问平台，直接用 --paths（或默认 /api/**）
  --force                            覆盖已存在且内容不同的文件
  --json                             输出机器可读 JSON

check 选项：
  --sdk-version <x.y.z>              显式指定当前已安装的 SDK 版本（默认读 node_modules）
  --platform <url>                   平台地址（用于对比最新 SDK 版本）
  --offline                          不访问平台（跳过升级检查）
  --strict                           SDK 过期或低于最低支持版本时以退出码 1 结束
  --config <file>                    指定配置文件（默认 <dir>/${CONFIG_FILE_NAME}）
  --json

生成文件：
  mock.config.json                   唯一需要提交/本地维护的配置文件（带 configToken 时不要提交）
  mock.vite.config.mjs               Vite 代理模板（vite）
  mock.proxy.mjs + mock.next.config.mjs  Next.js rewrites 代理模板（next）
  mock.webpack.proxy.cjs             Webpack devServer.proxy 模板（webpack）
`;
}

function clean(value) {
  return typeof value === 'string' ? value.trim() : '';
}

function resolveDirectory(rawDir) {
  const dir = path.resolve(rawDir || '.');
  if (!existsSync(dir) || !statSync(dir).isDirectory()) {
    throw new CliError(`目录不存在：${dir}`);
  }
  return dir;
}

async function fetchJson(url, { token = '', timeoutMs = 3000 } = {}) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const headers = { Accept: 'application/json' };
    if (token) {
      headers['X-Mock-Client-Token'] = token;
    }
    const response = await fetch(url, { headers, signal: controller.signal });
    let body = null;
    try {
      body = await response.json();
    } catch {
      body = null;
    }
    return { ok: response.ok, status: response.status, body, error: '' };
  } catch (error) {
    return {
      ok: false,
      status: 0,
      body: null,
      error: error && error.name === 'AbortError' ? `请求超时（${timeoutMs}ms）` : String(error && error.message || error)
    };
  } finally {
    clearTimeout(timer);
  }
}

function platformUrl(platformBase, pathname) {
  return `${String(platformBase || DEFAULT_PLATFORM_BASE).replace(/\/+$/, '')}${pathname}`;
}

async function fetchRelease(platformBase) {
  const answer = await fetchJson(platformUrl(platformBase, '/api/mock-client/sdk'));
  if (answer.ok && answer.body && typeof answer.body === 'object') {
    return { release: answer.body, error: '' };
  }
  return { release: null, error: answer.error || `HTTP ${answer.status}` };
}

function stripCatchAll(paths) {
  const accepted = [];
  const rejected = [];
  for (const entry of paths) {
    if (isCatchAllPath(entry)) {
      if (!rejected.includes(entry)) {
        rejected.push(entry);
      }
    } else if (!accepted.includes(entry)) {
      accepted.push(entry);
    }
  }
  return { accepted, rejected };
}

async function resolvePaths({ projectCode, envCode, platformBase, token, offline, rawPaths, warnings }) {
  const fallback = stripCatchAll(parsePathsOption(rawPaths));
  if (rawPaths) {
    fallback.rejected.forEach((entry) => {
      warnings.push(`--paths 里的根级通配 ${entry} 已剔除（会连开发服务器自身请求一起拦截），请改用具体前缀`);
    });
  }
  if (!offline) {
    const url = platformUrl(platformBase, `/api/mock-client/config?projectCode=${encodeURIComponent(projectCode)}&envCode=${encodeURIComponent(envCode)}`);
    const answer = await fetchJson(url, { token });
    if (answer.status === 401 || answer.status === 403) {
      const body = answer.body || {};
      const detail = [body.message, body.hint].filter(Boolean).join('；');
      throw new CliError(`平台拒绝读取配置（HTTP ${answer.status}${body.code ? ` ${body.code}` : ''}）${detail ? `：${detail}` : ''}`);
    }
    if (!answer.ok) {
      warnings.push(`平台不可达（${answer.error || `HTTP ${answer.status}`}），回退到本地路径`);
    } else if (answer.body && answer.body.enabled === true) {
      const merged = mergePlatformPaths(answer.body);
      merged.rejected.forEach((entry) => {
        warnings.push(`平台答案里的根级通配 ${entry} 已剔除`);
      });
      if (merged.paths.length > 0) {
        return { paths: merged.paths, source: 'platform', platformMessage: '' };
      }
      warnings.push('平台答案 enabled=true 但没有可用路径，回退到本地路径');
    } else {
      warnings.push(`平台返回 enabled=false${answer.body && answer.body.message ? `：${answer.body.message}` : ''}；使用本地回退路径`);
    }
  }
  if (rawPaths) {
    return { paths: fallback.accepted, source: 'fallback', platformMessage: '' };
  }
  warnings.push(`未提供 --paths，使用默认兜底路径 ${DEFAULT_FALLBACK_PATHS.join(',')}，请按项目实际接口调整`);
  return { paths: [...DEFAULT_FALLBACK_PATHS], source: 'default', platformMessage: '' };
}

function writeScaffoldFiles(dir, files, force) {
  const result = [];
  for (const file of files) {
    const target = path.join(dir, file.name);
    if (existsSync(target)) {
      const existing = readFileSync(target, 'utf8');
      if (existing === file.content) {
        result.push({ name: file.name, action: 'unchanged' });
        continue;
      }
      if (!force) {
        result.push({
          name: file.name,
          action: 'skipped',
          note: '已存在且内容不同，未覆盖（加 --force 覆盖）'
        });
        continue;
      }
      writeFileSync(target, file.content, 'utf8');
      result.push({ name: file.name, action: 'overwritten' });
      continue;
    }
    writeFileSync(target, file.content, 'utf8');
    result.push({ name: file.name, action: 'created' });
  }
  return result;
}

async function cmdInit(options, positionals) {
  const dir = resolveDirectory(positionals[0]);
  const projectCode = clean(options.project);
  const envCode = clean(options.env);
  if (!projectCode || !envCode) {
    throw new CliError('init 需要 --project <projectCode> 与 --env <envCode>（示例：npx mock-frontend-sdk init --project PAY --env dev）');
  }
  const frameworkRaw = options.framework === undefined ? 'vite' : options.framework;
  const framework = normalizeFramework(frameworkRaw);
  if (!framework) {
    throw new CliError(`不支持的 --framework "${frameworkRaw}"，可选：${SCAFFOLD_FRAMEWORKS.join(' / ')}`);
  }
  const routeRaw = options.route === undefined ? 'sdk' : options.route;
  const route = normalizeRoute(routeRaw);
  if (!route) {
    throw new CliError(`不支持的 --route "${routeRaw}"，可选：${SCAFFOLD_ROUTES.join(' / ')}`);
  }
  const platformBase = clean(options.platform) || DEFAULT_PLATFORM_BASE;
  const token = clean(options.token);
  const warnings = [];
  if (framework !== 'vite' && route === 'plugin') {
    warnings.push(`--route plugin 只对 vite 生效，${framework} 按 SDK 路线生成（rewrites/proxy 只代理 /mock 与 /api/mock-client）`);
  }
  const resolved = await resolvePaths({
    projectCode,
    envCode,
    platformBase,
    token,
    offline: Boolean(options.offline),
    rawPaths: options.paths,
    warnings
  });
  const config = buildScaffoldConfig({
    projectCode,
    envCode,
    platformBase: '',
    paths: resolved.paths,
    configToken: token
  });
  try {
    validateConfig(config);
  } catch (error) {
    throw new CliError(error.message, 1);
  }
  const files = scaffoldFiles({ framework, route, platformBase, config });
  const writes = writeScaffoldFiles(dir, files, Boolean(options.force));
  const steps = nextSteps({ framework, route, platformBase });

  let sdk = null;
  if (!options.offline) {
    const { release } = await fetchRelease(platformBase);
    if (release) {
      sdk = classifySdkVersion(SDK_VERSION, release);
    }
  }
  const payload = {
    ok: true,
    command: 'init',
    directory: dir,
    framework,
    route: framework === 'vite' ? route : 'sdk',
    projectCode,
    envCode,
    platformBase,
    paths: resolved.paths,
    pathsSource: resolved.source,
    tokenWritten: Boolean(token),
    files: writes,
    warnings,
    nextSteps: steps,
    sdk
  };

  if (options.json) {
    process.stdout.write(`${JSON.stringify(payload, null, 2)}\n`);
    return 0;
  }
  const lines = [];
  lines.push(`[mock-frontend-sdk] 接入脚手架：${projectCode} / ${envCode}（framework=${framework}，route=${payload.route}）`);
  lines.push(`目录：${dir}`);
  lines.push(`路径来源：${resolved.source === 'platform' ? `平台答案（${resolved.paths.length} 条）` : `本地回退（${resolved.paths.length} 条）`}`);
  for (const write of writes) {
    const actionLabel = {
      created: '已生成',
      unchanged: '已是最新',
      overwritten: '已覆盖',
      skipped: '跳过'
    }[write.action] || write.action;
    lines.push(`  - ${write.name}：${actionLabel}${write.note ? `（${write.note}）` : ''}`);
  }
  for (const warning of warnings) {
    lines.push(`[提示] ${warning}`);
  }
  lines.push('');
  lines.push('下一步：');
  steps.forEach((step, index) => lines.push(`  ${index + 1}. ${step}`));
  if (sdk && (sdk.status === 'outdated' || sdk.status === 'unsupported')) {
    lines.push('');
    lines.push(`[升级提示] ${sdk.message}`);
  }
  process.stdout.write(`${lines.join('\n')}\n`);
  return 0;
}

function readJsonFile(file) {
  const text = readFileSync(file, 'utf8');
  try {
    return JSON.parse(text);
  } catch (error) {
    throw new CliError(`配置文件不是合法 JSON（${file}）：${error.message}`, 1);
  }
}

function detectInstalledSdkVersion(dir, explicit) {
  const fromFlag = clean(explicit);
  if (fromFlag) {
    return { version: fromFlag, source: '--sdk-version' };
  }
  let current = dir;
  for (let depth = 0; depth < 4; depth += 1) {
    const candidate = path.join(current, 'node_modules', 'mock-frontend-sdk', 'package.json');
    if (existsSync(candidate)) {
      try {
        const pkg = JSON.parse(readFileSync(candidate, 'utf8'));
        if (pkg && typeof pkg.version === 'string') {
          return { version: pkg.version, source: candidate };
        }
      } catch {
        // 损坏的 package.json 当作没检测到，继续向上找
      }
    }
    const parent = path.dirname(current);
    if (parent === current) {
      break;
    }
    current = parent;
  }
  return { version: '', source: '' };
}

function inspectProjectType(dir) {
  const pkgPath = path.join(dir, 'package.json');
  if (!existsSync(pkgPath)) {
    return { hasPackageJson: false, isEsm: null };
  }
  try {
    const pkg = JSON.parse(readFileSync(pkgPath, 'utf8'));
    return { hasPackageJson: true, isEsm: pkg.type === 'module' };
  } catch {
    return { hasPackageJson: true, isEsm: null };
  }
}

async function cmdCheck(options, positionals) {
  const dir = resolveDirectory(positionals[0]);
  const configPath = clean(options.config)
    ? path.resolve(clean(options.config))
    : path.join(dir, CONFIG_FILE_NAME);
  if (!existsSync(configPath)) {
    throw new CliError(`未找到 ${configPath}；先在项目根目录运行 npx mock-frontend-sdk init --project <code> --env <code>`, 1);
  }
  let normalized;
  try {
    normalized = validateConfig(loadConfigFile(configPath, dir).config);
  } catch (error) {
    throw new CliError(error.message, 1);
  }
  const warnings = [];
  const infos = [];
  if (normalized.configToken) {
    infos.push('配置包含 configToken：只留本地，确认已加入 .gitignore');
  }
  if (normalized.paths.length === 0 && normalized.refreshIntervalMs > 0) {
    infos.push('paths 为空：路径由平台按 refreshIntervalMs 周期下发（确认 /api/mock-client/config 可达）');
  }
  const project = inspectProjectType(dir);
  if (project.hasPackageJson && project.isEsm === false) {
    warnings.push('项目 package.json 没有 "type": "module"：SDK 仅 ESM，vite 配置请改名为 vite.config.mjs');
  }
  const installed = detectInstalledSdkVersion(dir, options['sdk-version']);
  const platformBase = clean(options.platform) || DEFAULT_PLATFORM_BASE;
  let sdk;
  let release = null;
  if (options.offline) {
    sdk = {
      ...classifySdkVersion(installed.version, {}),
      status: installed.version ? 'unknown' : 'missing',
      message: installed.version
        ? `当前 SDK ${installed.version}；--offline 跳过平台版本对比`
        : '未检测到已安装的 mock-frontend-sdk（node_modules 里没有，或未传 --sdk-version）'
    };
  } else {
    const fetched = await fetchRelease(platformBase);
    release = fetched.release;
    if (!release) {
      sdk = {
        ...classifySdkVersion(installed.version, {}),
        status: installed.version ? 'unknown' : 'missing',
        message: installed.version
          ? `当前 SDK ${installed.version}；平台不可达（${fetched.error}），未检查升级`
          : `未检测到已安装的 mock-frontend-sdk；平台不可达（${fetched.error}），无法给出最新版本`
      };
    } else {
      sdk = classifySdkVersion(installed.version, release);
      if (sdk.status === 'missing' && release.latestVersion) {
        sdk = {
          ...sdk,
          upgradeCommand: `npm i -D mock-frontend-sdk@${release.latestVersion}`
        };
      }
    }
  }
  const needsUpgrade = sdk.status === 'outdated' || sdk.status === 'unsupported';
  const payload = {
    ok: true,
    command: 'check',
    directory: dir,
    configPath,
    projectCode: normalized.projectCode,
    envCode: normalized.envCode,
    enabled: normalized.enabled,
    paths: normalized.paths,
    excludePaths: normalized.excludePaths,
    refreshIntervalMs: normalized.refreshIntervalMs,
    installedSdkVersion: installed.version,
    installedSdkSource: installed.source,
    sdk,
    warnings,
    infos,
    release: release ? {
      packageName: release.packageName,
      latestVersion: release.latestVersion,
      minimumVersion: release.minimumVersion
    } : null
  };

  if (options.json) {
    process.stdout.write(`${JSON.stringify(payload, null, 2)}\n`);
  } else {
    const lines = [];
    lines.push(`[mock-frontend-sdk] 配置校验通过：${configPath}`);
    lines.push(`  project=${normalized.projectCode} env=${normalized.envCode} enabled=${normalized.enabled} paths=${normalized.paths.length} 条`);
    for (const info of infos) {
      lines.push(`[说明] ${info}`);
    }
    for (const warning of warnings) {
      lines.push(`[提示] ${warning}`);
    }
    lines.push(`[SDK 版本] ${sdk.status}：${sdk.message}`);
    process.stdout.write(`${lines.join('\n')}\n`);
  }
  if (needsUpgrade && !options.json) {
    process.stderr.write(`[升级提示] ${sdk.message}\n`);
  }
  return options.strict && needsUpgrade ? 1 : 0;
}

async function main() {
  const argv = process.argv.slice(2);
  let parsed;
  try {
    parsed = parseArgs(argv);
  } catch (error) {
    process.stderr.write(`error: ${error.message}\n`);
    return error instanceof CliError ? error.exitCode : 2;
  }
  const { options, positionals } = parsed;
  if (options.version) {
    process.stdout.write(`mock-frontend-sdk ${SDK_VERSION}\n`);
    return 0;
  }
  if (options.help || positionals.length === 0) {
    process.stdout.write(usage());
    return options.help ? 0 : 2;
  }
  const command = positionals.shift();
  try {
    if (command === 'init') {
      return await cmdInit(options, positionals);
    }
    if (command === 'check') {
      return await cmdCheck(options, positionals);
    }
    throw new CliError(`未知子命令 "${command}"（支持 init / check，--help 查看用法）`);
  } catch (error) {
    if (error instanceof CliError) {
      if (options.json) {
        process.stdout.write(`${JSON.stringify({ ok: false, error: error.message }, null, 2)}\n`);
      } else {
        process.stderr.write(`error: ${error.message}\n`);
      }
      return error.exitCode;
    }
    process.stderr.write(`error: ${error && error.stack ? error.stack : error}\n`);
    return 2;
  }
}

process.exitCode = await main();
