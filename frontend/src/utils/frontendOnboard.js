/**
 * 前端接入页的生成逻辑（纯函数，可在 node 环境直接测试）。
 *
 * 这些片段必须与两样东西保持一致：
 *   1. mock-frontend-sdk 的字段名与默认值（src/config.js 的 DEFAULT_CONFIG / validateConfig）；
 *   2. bin/mockctl frontend init 打印的片段（同一条接入链路的命令行版本）。
 * 一致性由 src/utils/frontendOnboard.test.js 断言，而不是靠人肉对齐文案。
 */

export const SDK_PACKAGE_NAME = 'mock-frontend-sdk'
export const CONFIG_FILE_NAME = 'mock.config.json'
export const VIRTUAL_CONFIG_MODULE = 'virtual:mock-platform/config'

/** 两条接入路线：SDK 路线（推荐）与纯插件代理路线。 */
export const ONBOARD_ROUTES = [
  {
    key: 'sdk',
    label: 'SDK 路线（推荐）',
    summary: '平台实时下发路径，新规则不用改前端文件；MISS 自动回退真实后端。',
    needsEntry: true
  },
  {
    key: 'plugin',
    label: '插件路线（零业务代码改动）',
    summary: 'Vite 插件按 mock.config.json 的 paths 建代理；新增规则要改文件或等 watch 生效。',
    needsEntry: false
  }
]

export const HELP_LINKS = Object.freeze({
  errorIndex: 'docs/mock-client-errors.md',
  sdkReadme: 'mock-frontend-sdk/README.md',
  example: 'mock-frontend-sdk/examples/basic-vite/README.md',
  userGuide: 'docs/USER_GUIDE.md'
})

const DEFAULT_REAL_BACKEND = 'http://127.0.0.1:8080'
const DEFAULT_PLATFORM_ORIGIN = 'http://127.0.0.1:8081'

function cleanText(value) {
  return typeof value === 'string' ? value.trim() : ''
}

/** 与 SDK 的 isCatchAllPath 同义：根级 * / ** / {var} 会连开发服务器自身一起拦截。 */
export function isRootCatchAll(entry) {
  const path = cleanText(entry)
  if (!path) return false
  const normalized = path.startsWith('/') ? path : `/${path}`
  const segments = normalized.split('/').filter(Boolean)
  if (!segments.length) return true
  const first = segments[0]
  return first === '*' || first === '**' || /^\{[^{}]*\}$/.test(first)
}

/** 平台答案里的 paths（字面量）与 patterns（通配）合并成一份本地兜底白名单。 */
export function mergeRulePaths(answer = {}) {
  const seen = new Set()
  const accepted = []
  const rejected = []
  for (const raw of [...(answer?.paths || []), ...(answer?.patterns || [])]) {
    const text = cleanText(raw)
    if (!text) continue
    // 接口只下发绝对路径；相对值按 SDK normalizePathList 的做法补前导斜杠。
    const path = text.startsWith('/') ? text : `/${text}`
    if (isRootCatchAll(path)) {
      rejected.push(path)
    } else if (!seen.has(path)) {
      seen.add(path)
      accepted.push(path)
    }
  }
  return { accepted, rejected }
}

/**
 * 生成可直接落盘的 mock.config.json 内容。字段顺序与 SDK README 的字段表一致，
 * 默认值全部取「安全一侧」：platformBase 同源、fallbackOn404 开、devGuards 开、不转发敏感头。
 */
export function buildMockConfig({
  projectCode,
  envCode,
  answer,
  configToken,
  refreshIntervalMs = 30000,
  readyTimeoutMs = 1500
} = {}) {
  const merged = mergeRulePaths(answer)
  const config = {
    enabled: true,
    projectCode: cleanText(projectCode),
    envCode: cleanText(envCode),
    caseName: '',
    platformBase: '',
    paths: merged.accepted,
    excludePaths: [],
    refreshIntervalMs,
    fallbackOn404: true,
    devGuards: true,
    waitForPlatform: true,
    readyTimeoutMs
  }
  const token = cleanText(configToken)
  if (token) config.configToken = token
  return { config, rejectedCatchAll: merged.rejected }
}

export function formatMockConfig(config) {
  return `${JSON.stringify(config, null, 2)}\n`
}

/** SDK 目前只随仓库分发（没有 npm 发布），所以安装命令默认走 file: 本地路径。 */
export function installCommand(sdkPath) {
  const local = cleanText(sdkPath)
  return local ? `npm i -D file:${local.replace(/\/+$/, '')}` : `npm i -D ${SDK_PACKAGE_NAME}`
}

/**
 * vite.config.js 片段。两条路线只差一个选项：proxyRulePaths:false 把业务路径交给 SDK。
 */
export function viteSnippet({ route = 'sdk', realBackend = DEFAULT_REAL_BACKEND } = {}) {
  const target = cleanText(realBackend) || DEFAULT_REAL_BACKEND
  const pluginArgs = route === 'sdk' ? '{ proxyRulePaths: false }' : ''
  const pluginComment = route === 'sdk'
    ? '// SDK 路线：插件只代理 /mock 与配置接口，业务路径由 SDK 按平台答案改写'
    : '// 插件路线：按 mock.config.json 的 paths 建 dev 代理，业务代码一行都不用改'
  return `// vite.config.js（需要 package.json 有 "type": "module"，或把本文件改名为 vite.config.mjs）
import { defineConfig } from 'vite';
import { mockPlatformPlugin } from '${SDK_PACKAGE_NAME}/vite';   // dev 代理 + 生产剔除

export default defineConfig({
  ${pluginComment}
  plugins: [mockPlatformPlugin(${pluginArgs})],
  server: {
    // 未被 mock 命中的请求继续打到你自己的后端。
    proxy: { '/api': { target: '${target}', changeOrigin: true } },
  },
});
`
}

/** 入口片段：只在 SDK 路线需要，必须早于第一个业务请求。 */
export function entrySnippet() {
  return `// src/main.js —— 必须在第一个业务请求之前、且只调一次
import { installMockClient } from '${SDK_PACKAGE_NAME}';
import mockConfig from '${VIRTUAL_CONFIG_MODULE}';   // 与 dev 代理读同一份 ${CONFIG_FILE_NAME}

const handle = installMockClient(mockConfig);
window.__mockHandle = handle;   // 排障：handle.getStatus() / await handle.ready
await handle.ready;             // 等平台答案到齐再发业务请求，避免 ready 之前绕过 mock
`
}

/** TypeScript 项目少一行就会报「找不到模块 virtual:mock-platform/config」。 */
export function tsSnippet() {
  return `// tsconfig.json → compilerOptions.include 追加（否则虚拟模块没有类型）：
//   "node_modules/${SDK_PACKAGE_NAME}/types/virtual-config.d.ts"
`
}

export function statusSnippet() {
  return `// 浏览器控制台自检
await window.__mockHandle.ready
window.__mockHandle.getStatus()
// 期望：enabled=true、source=platform、paths 与本页一致；异常看 blockedReason / devReason / lastError

// 切 Case（只影响当前标签页，业务代码不用写任何 header）
window.__mock.case()                              // 看当前选择与来源
window.__mock.case('declined')                    // 全局切
window.__mock.case('POST /api/pay', 'declined')   // 只钉一个接口
window.__mock.clear()                             // 回到 ${CONFIG_FILE_NAME} 的取值
`
}

export function selfCheckCommand(projectCode, envCode, configToken) {
  const base = `bin/mockctl frontend check ${cleanText(projectCode) || '<projectCode>'} --env ${cleanText(envCode) || '<envCode>'}`
  return cleanText(configToken) ? `${base} --config-token <token>` : base
}

export function generateCommand(projectCode, envCode, outDir = '.') {
  return `bin/mockctl frontend init ${cleanText(projectCode) || '<projectCode>'} --env ${cleanText(envCode) || '<envCode>'} --out ${cleanText(outDir) || '.'}`
}

/**
 * 字段表：名字与默认值必须能在 SDK 里找到，测试用例逐条比对 DEFAULT_CONFIG。
 */
export const CONFIG_FIELDS = Object.freeze([
  { name: 'enabled', default: false, note: '总开关。页面生成 true，但仍受 dev 守卫约束：生产构建与非开发域名不会拦截。' },
  { name: 'projectCode', default: "''", note: '项目编码，与本页选中的项目一致；拼错时平台统一回「项目或环境不存在」。' },
  { name: 'envCode', default: "''", note: '环境编码。换环境只改这里，dev server 不用重启。' },
  { name: 'caseName', default: "''", note: '本地选中的 Case（同一接口的第几个响应）。留空＝平台默认兜底；改这一行只影响你自己。' },
  { name: 'cases', default: '{}', note: '按接口指定 Case：{"POST /api/pay": "card-declined"}，优先于 caseName。生成页面不写，按需手加。' },
  { name: 'platformBase', default: "''", note: '留空＝同源，由 Vite 插件代理配置接口与 /mock，浏览器不跨域、不受 CORS 影响。' },
  { name: 'paths', default: '[]', note: '本地兜底白名单，页面按平台真实规则填；不支持根级通配 * / ** / {var}。' },
  { name: 'excludePaths', default: '[]', note: '白名单里的例外，命中即直通真实后端。' },
  { name: 'refreshIntervalMs', default: 30000, note: '重新拉配置的周期；>0 表示路径以平台为准，新规则不用改前端文件。' },
  { name: 'fallbackOn404', default: true, note: 'MISS（404 或 X-Mock-Result: MISS）自动回退真实后端，条件规则不会误伤同路径。' },
  { name: 'devGuards', default: true, note: '开发许可守卫；关掉等于放弃误上线的保护，只在本机实验时临时用。' },
  { name: 'allowedHosts', default: '[]', note: '额外允许拦截的页面 host（loopback 无需填写）。' },
  { name: 'allowedOrigins', default: '[]', note: '额外允许改写的跨域绝对 URL origin，默认只改写同源。' },
  { name: 'forwardSensitiveHeaders', default: false, note: '默认剥离 authorization / cookie / api key 等敏感头，不把真实凭证发给 mock 平台。' },
  { name: 'configToken', default: "''", note: '认证模式下的只读配置令牌；只写进本地配置文件，别打进 bundle。' },
  { name: 'waitForPlatform', default: true, note: '首个业务请求前等待平台答案，避免 ready 之前绕过 mock。' },
  { name: 'readyTimeoutMs', default: 1500, note: 'ready 等待上限（毫秒，最大 10000），超时后按现有状态继续并记录 lastError。' }
])

/**
 * 字段表：SDK 默认值 + 本页实际生成的值，两列并排，接入者才知道哪些是护栏、哪些要改。
 * `platformBaseNote` 用当前平台的 origin 说清「同源」到底同源到哪。
 */
export function fieldRows({ config = {}, platformOrigin = DEFAULT_PLATFORM_ORIGIN } = {}) {
  const generated = {
    enabled: 'true',
    projectCode: `"${config.projectCode ?? ''}"`,
    envCode: `"${config.envCode ?? ''}"`,
    caseName: `"${config.caseName ?? ''}"（想固定本地 Case 改这一行）`,
    cases: '未生成（按接口覆盖时手加）',
    platformBase: "'' 同源（由插件代理）",
    paths: `${(config.paths || []).length} 条`,
    excludePaths: '[]',
    refreshIntervalMs: String(config.refreshIntervalMs ?? 30000),
    fallbackOn404: 'true',
    devGuards: 'true',
    allowedHosts: '[]',
    allowedOrigins: '[]',
    forwardSensitiveHeaders: 'false（默认剥离敏感头）',
    configToken: config.configToken ? '已填写（该文件别提交）' : "'' 本机模式留空即可",
    waitForPlatform: 'true',
    readyTimeoutMs: String(config.readyTimeoutMs ?? 1500)
  }
  return CONFIG_FIELDS.map((field) => ({
    ...field,
    default: typeof field.default === 'string' ? field.default : JSON.stringify(field.default),
    generated: generated[field.name] ?? '—',
    note: field.name === 'platformBase' && platformOrigin
      ? `${field.note} 插件代理目标＝${platformOrigin}。`
      : field.note
  }))
}

/**
 * 5 步接入清单。步骤内容随所选路线变化：插件路线没有「改入口代码」这一步，改成给两条护栏说明。
 */
export function onboardingChecklist({
  projectCode,
  envCode,
  route = 'sdk',
  pathCount = 0,
  realBackend = DEFAULT_REAL_BACKEND,
  sdkPath = '',
  configToken = ''
} = {}) {
  const sdkRoute = route === 'sdk'
  const steps = [
    {
      key: 'config',
      title: `把 ${CONFIG_FILE_NAME} 放到前端项目根目录`,
      detail: `生成对象：${projectCode || '<projectCode>'} / ${envCode || '<envCode>'}，`
        + `白名单 ${pathCount} 条（来自平台已启用且未过期的 HTTP 规则）。`
        + (pathCount ? '' : '当前是空的：先在「HTTP Mock」页给这个环境加规则，否则所有请求都会直通真实后端。'),
      command: generateCommand(projectCode, envCode, '.')
    },
    {
      key: 'install',
      title: '安装 SDK（本地包，走 file: 路径）',
      detail: sdkPath
        ? 'SDK 随仓库分发，没有 npm 发布；file: 路径指向上层 mock-frontend-sdk 目录即可。'
        : '留空时按包名安装：需要先发布或自行 link。',
      command: installCommand(sdkPath)
    },
    {
      key: 'vite',
      title: sdkRoute ? 'vite.config.js 加插件（替掉手写 server.proxy）' : 'vite.config.js 加插件',
      detail: sdkRoute
        ? `proxyRulePaths:false 让插件只代理 /mock 与配置接口；未命中的 /api 继续打到 ${realBackend || DEFAULT_REAL_BACKEND}。`
        : `插件路线按 paths 生成代理，业务代码零改动；代价是新增规则要改文件或等 watch 生效。目标真实后端 ${realBackend || DEFAULT_REAL_BACKEND}。`,
      command: ''
    },
    sdkRoute
      ? {
          key: 'entry',
          title: '入口最早处安装 SDK（早于首个业务请求）',
          detail: 'installMockClient 只调一次；await handle.ready 后 status.enabled 才是平台答案。',
          command: ''
        }
      : {
          key: 'entry',
          title: '业务代码不用改',
          detail: 'fetch/axios 仍写真实路径，由 dev 代理决定这条路径走 mock 还是真实后端；paths 之外的路径天然直通。',
          command: ''
        },
    {
      key: 'verify',
      title: '自检：页面控制台 + 命令行各一次',
      detail: sdkRoute
        ? '浏览器里看 window.__mockHandle.getStatus()，命令行里看 mockctl frontend check 的原始答案（含 code/hint）。'
        : 'Network 里命中的请求路径带 /mock/<projectCode> 前缀、响应头有 X-Mock-Result；未命中的保持原样。',
      command: selfCheckCommand(projectCode, envCode, configToken)
    }
  ]
  return steps.map((step, index) => ({ ...step, index: index + 1 }))
}

/** 框架代理模板：npx 脚手架按所选框架生成对应文件（vite 的同时支持 plugin 路线）。 */
export const SDK_FRAMEWORKS = Object.freeze([
  { key: 'vite', label: 'Vite', template: 'mock.vite.config.mjs' },
  { key: 'next', label: 'Next.js', template: 'mock.proxy.mjs + mock.next.config.mjs' },
  { key: 'webpack', label: 'Webpack', template: 'mock.webpack.proxy.cjs' }
])

export function frameworkTemplate(framework = 'vite') {
  const found = SDK_FRAMEWORKS.find((item) => item.key === cleanText(framework))
  return found ? found.template : SDK_FRAMEWORKS[0].template
}

/** npx 一键接入命令：与 mock-frontend-sdk/bin/cli.mjs 的参数名一一对应。 */
export function scaffoldCommand({
  projectCode,
  envCode,
  framework = 'vite',
  route = 'sdk',
  platformBase = ''
} = {}) {
  const code = cleanText(projectCode) || '<projectCode>'
  const env = cleanText(envCode) || '<envCode>'
  const key = SDK_FRAMEWORKS.some((item) => item.key === cleanText(framework)) ? cleanText(framework) : 'vite'
  const parts = [`npx ${SDK_PACKAGE_NAME} init`, `--project ${code}`, `--env ${env}`, `--framework ${key}`]
  if (key === 'vite') {
    parts.push(`--route ${route === 'plugin' ? 'plugin' : 'sdk'}`)
  }
  const platform = cleanText(platformBase)
  if (platform) {
    parts.push(`--platform ${platform}`)
  }
  return parts.join(' ')
}

function parseVersion(value) {
  const match = /^v?(\d+)\.(\d+)\.(\d+)(?:[-+].*)?$/.exec(cleanText(value))
  return match ? [Number(match[1]), Number(match[2]), Number(match[3])] : null
}

function compareVersions(a, b) {
  const left = parseVersion(a)
  const right = parseVersion(b)
  if (!left || !right) return null
  for (let index = 0; index < 3; index += 1) {
    if (left[index] !== right[index]) return left[index] < right[index] ? -1 : 1
  }
  return 0
}

/**
 * 本地 SDK 版本与平台声明对比，给出升级提示。规则与 mock-frontend-sdk/src/sdk-version.js 一致：
 * 平台不可达（release 为空）只能说「未读取」，绝不能误报「已是最新」。
 */
export function classifySdkVersion(installed, release) {
  const latest = cleanText(release?.latestVersion)
  const minimum = cleanText(release?.minimumVersion)
  const upgradeCommand = latest ? `npm i -D ${SDK_PACKAGE_NAME}@${latest}` : ''
  const base = { latestVersion: latest, minimumVersion: minimum, upgradeCommand }
  if (!latest) {
    return {
      ...base,
      status: 'unknown',
      tone: 'neutral',
      label: '未读取',
      message: '未读取到平台 SDK 版本声明（/api/mock-client/sdk），升级检查暂不可用'
    }
  }
  const current = cleanText(installed)
  if (!current) {
    return {
      ...base,
      status: 'unchecked',
      tone: 'neutral',
      label: '未填写本地版本',
      message: `平台最新 ${latest}；安装或升级命令：${upgradeCommand}`
    }
  }
  if (!parseVersion(current)) {
    return {
      ...base,
      status: 'unknown',
      tone: 'neutral',
      label: '版本号无法识别',
      message: `「${current}」不是 x.y.z 形式，无法与平台最新 ${latest} 比较`
    }
  }
  if (minimum && parseVersion(minimum) && compareVersions(current, minimum) === -1) {
    return {
      ...base,
      status: 'unsupported',
      tone: 'danger',
      label: '低于最低支持版本',
      message: `当前 ${current} 低于平台最低支持版本 ${minimum}，请升级：${upgradeCommand}`
    }
  }
  if (compareVersions(current, latest) === -1) {
    return {
      ...base,
      status: 'outdated',
      tone: 'warn',
      label: '建议升级',
      message: `当前 ${current}，平台最新 ${latest}，建议升级：${upgradeCommand}`
    }
  }
  return {
    ...base,
    status: 'up-to-date',
    tone: 'ok',
    label: '已是最新',
    message: `当前 ${current} 已是平台最新版本（${latest}）`
  }
}

/** 生产构建护栏一句话：接入者最容易漏的那条。 */
export const PRODUCTION_NOTE =
  'vite build 默认 productionStrategy:"strip"，产物里既没有拦截代码，也没有项目/环境编码和 mock 路径清单；'
  + '校验：npm run build && grep -RniE "platformDisabled|crossOriginSkipped|/mock/" dist || echo "clean"'

export { DEFAULT_REAL_BACKEND, DEFAULT_PLATFORM_ORIGIN }
