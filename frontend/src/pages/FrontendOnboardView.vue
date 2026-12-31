<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from '../element'
import { useProjectStore } from '../store/project'
import { getMockClientConfig, getMockClientSdk } from '../api/mockClient'
import { describeApiError } from '../api/client'
import {
  CONFIG_FILE_NAME,
  DEFAULT_REAL_BACKEND,
  HELP_LINKS,
  ONBOARD_ROUTES,
  PRODUCTION_NOTE,
  SDK_FRAMEWORKS,
  buildMockConfig,
  classifySdkVersion,
  entrySnippet,
  fieldRows,
  formatMockConfig,
  frameworkTemplate,
  generateCommand,
  installCommand,
  onboardingChecklist,
  scaffoldCommand,
  statusSnippet,
  tsSnippet,
  viteSnippet
} from '../utils/frontendOnboard'
import {
  diffMockConfig,
  formatNormalizedConfig,
  importSummary,
  validateMockConfigText
} from '../utils/mockConfigImport'
import PageHeader from '../components/ui/PageHeader.vue'
import PtBadge from '../components/ui/PtBadge.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import LoadingSkeleton from '../components/ui/LoadingSkeleton.vue'

const store = useProjectStore()
const route = useRoute()
const router = useRouter()

const loading = ref(false)
const loadError = ref('')
const loadDetail = ref('')
const platformAnswer = ref(null)

const onboardRoute = ref('sdk')
const realBackend = ref(DEFAULT_REAL_BACKEND)
const sdkPath = ref('')
const configToken = ref('')
const framework = ref('vite')
const localSdkVersion = ref('')
const sdkRelease = ref(null)
const sdkLoading = ref(false)
const sdkError = ref('')

const project = computed(() => store.currentProject)
const envCode = computed(() => store.currentEnvironmentCode || '')
const isSdkRoute = computed(() => onboardRoute.value === 'sdk')
const platformOrigin = typeof window !== 'undefined' ? window.location.origin : ''

const built = computed(() =>
  buildMockConfig({
    projectCode: project.value?.code,
    envCode: envCode.value,
    answer: platformAnswer.value,
    configToken: configToken.value
  })
)
const configText = computed(() => formatMockConfig(built.value.config))
const rejectedCatchAll = computed(() => built.value.rejectedCatchAll)
const pathCount = computed(() => built.value.config.paths.length)
const snippets = computed(() => ({
  vite: viteSnippet({ route: onboardRoute.value, realBackend: realBackend.value }),
  entry: entrySnippet(),
  ts: tsSnippet(),
  status: statusSnippet()
}))
const install = computed(() => installCommand(sdkPath.value))
const steps = computed(() =>
  onboardingChecklist({
    projectCode: project.value?.code,
    envCode: envCode.value,
    route: onboardRoute.value,
    pathCount: pathCount.value,
    realBackend: realBackend.value,
    sdkPath: sdkPath.value,
    configToken: configToken.value
  })
)
const rows = computed(() => fieldRows({ config: built.value.config, platformOrigin }))
const activeTab = ref('config')

const scaffoldCmd = computed(() =>
  scaffoldCommand({
    projectCode: project.value?.code,
    envCode: envCode.value,
    framework: framework.value,
    route: onboardRoute.value
  })
)
const scaffoldTemplate = computed(() => frameworkTemplate(framework.value))
const sdkSummary = computed(() => classifySdkVersion(localSdkVersion.value, sdkRelease.value))
const sdkFeatures = computed(() => sdkRelease.value?.features || [])

// 平台答案就是 SDK 会拿到的答案：把它的状态原样摊开，接入者不用猜。
const platformState = computed(() => {
  const answer = platformAnswer.value
  if (!answer) return null
  if (answer.enabled) {
    return { tone: 'ok', label: 'enabled=true', hint: '平台已下发该环境的 mock 路径' }
  }
  return {
    tone: 'warn',
    label: 'enabled=false',
    hint: answer.message || '平台对该项目/环境关闭 mock（生产环境或规则未启用都是这个答案）'
  }
})

function sectionPath(section) {
  return route.meta.scoped
    ? `/p/${route.params.projectCode}/e/${route.params.envCode}/${section}`
    : '/http-rules'
}

function copyAll() {
  const blocks = [
    `# ${project.value?.code || '-'} / ${envCode || '-'} —— mock 前端接入（${ONBOARD_ROUTES.find((r) => r.key === onboardRoute.value)?.label}）`,
    ...steps.value.map((step) => `\n[${step.index}] ${step.title}\n${step.detail}\n${step.command ? `    $ ${step.command}` : ''}`.trimEnd()),
    '',
    `## ${CONFIG_FILE_NAME}`,
    configText.value,
    '## vite.config.js',
    snippets.value.vite,
    isSdkRoute.value ? ['## 入口（早于首个业务请求）', snippets.value.entry].join('\n') : ''
  ]
  return copyText(blocks.filter(Boolean).join('\n'), '整段接入说明')
}

async function copyText(text, label) {
  if (await writeClipboard(text)) {
    ElMessage.success(`${label}已复制`)
  } else {
    ElMessage.warning('复制失败，请手动选择文本')
  }
}

/**
 * navigator.clipboard 只在安全上下文存在，所以用 http://<内网IP> 访问管理台（很常见的部署）时，
 * 异步 API 会直接 reject。这里退回选区复制，避免每个「复制」按钮在那种环境下都走进死路。
 */
async function writeClipboard(text) {
  if (navigator.clipboard?.writeText) {
    try {
      await navigator.clipboard.writeText(text)
      return true
    } catch (error) {
      // 非安全上下文 / 文档未聚焦 / 权限被拒：继续走下面的兜底。
    }
  }
  const area = document.createElement('textarea')
  area.value = text
  area.setAttribute('readonly', '')
  area.style.cssText = 'position:fixed;top:0;left:0;opacity:0;'
  document.body.appendChild(area)
  area.select()
  let copied = false
  try {
    copied = document.execCommand('copy')
  } catch (error) {
    copied = false
  }
  area.remove()
  return copied
}

function downloadConfig() {
  const blob = new Blob([configText.value], { type: 'application/json' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = CONFIG_FILE_NAME
  link.click()
  URL.revokeObjectURL(url)
  ElMessage.success(`${CONFIG_FILE_NAME} 已下载，放到前端项目根目录即可`)
}

async function load() {
  if (!project.value || !envCode.value) return
  loading.value = true
  loadError.value = ''
  loadDetail.value = ''
  try {
    const { data } = await getMockClientConfig(project.value.code, envCode.value)
    platformAnswer.value = data
  } catch (error) {
    platformAnswer.value = null
    const payload = error.response?.data
    loadError.value = describeApiError(error, '配置接口读取失败')
    loadDetail.value = payload?.code
      ? `${payload.code}${payload.message ? ` · ${payload.message}` : ''}${payload.hint ? ` · ${payload.hint}` : ''}`
      : error.message || ''
  } finally {
    loading.value = false
  }
}

async function loadSdk() {
  sdkLoading.value = true
  sdkError.value = ''
  try {
    const { data } = await getMockClientSdk()
    sdkRelease.value = data
  } catch (error) {
    sdkRelease.value = null
    sdkError.value = describeApiError(error, 'SDK 版本声明读取失败')
  } finally {
    sdkLoading.value = false
  }
}

const importText = ref('')
const importResult = ref(null)
const importDiff = computed(() =>
  importResult.value?.parsed
    ? diffMockConfig({
        config: importResult.value.normalized,
        platformAnswer: platformAnswer.value,
        projectCode: project.value?.code || '',
        envCode: envCode.value
      })
    : null
)
const importSummaryInfo = computed(() => importSummary(importResult.value, importDiff.value))
const importIssues = computed(() => importResult.value?.issues || [])
const importDiffRows = computed(() => importDiff.value?.rows || [])
const importNormalizedText = computed(() =>
  importResult.value?.parsed ? formatNormalizedConfig(importResult.value.normalized) : ''
)
const ISSUE_LEVEL_LABEL = { error: '错误', warn: '提醒', info: '说明' }
const DIFF_LEVEL_LABEL = { ok: '通过', error: '阻塞', warn: '提醒', info: '说明' }

function levelLabel(map, level) {
  return map[level] || level
}

function runImportCheck() {
  importResult.value = validateMockConfigText(importText.value)
}

function fillImportSample() {
  importText.value = configText.value
  runImportCheck()
  ElMessage.success(`已填入本页生成的 ${CONFIG_FILE_NAME}，可直接查看校验结果`)
}

function clearImport() {
  importText.value = ''
  importResult.value = null
}

async function onImportFile(event) {
  const file = event.target.files?.[0]
  if (!file) return
  try {
    importText.value = await file.text()
    runImportCheck()
    ElMessage.success(`已读取 ${file.name}`)
  } catch (error) {
    ElMessage.error(`读取文件失败：${error.message || error}`)
  } finally {
    event.target.value = ''
  }
}

function copyImportNormalized() {
  if (!importNormalizedText.value) return
  copyText(importNormalizedText.value, '规范化后的配置')
}

onMounted(() => {
  load()
  loadSdk()
})
watch(
  () => [route.params.projectCode, route.params.envCode, store.currentEnvironmentId],
  load
)
</script>

<template>
  <div class="page">
    <PageHeader
      title="前端接入"
      :subtitle="project
        ? `${project.name} (${project.code}) / ${envCode || '-'} —— 复制即用，业务代码里不写 mock 分支`
        : '选项目与环境后生成 mock.config.json、Vite 与入口片段'"
    >
      <template #actions>
        <el-button :loading="loading" @click="load">重新读取平台答案</el-button>
        <el-button type="primary" :disabled="!project" @click="copyAll">一键复制整段接入说明</el-button>
      </template>
    </PageHeader>

    <ErrorState
      v-if="loadError"
      title="配置接口 /api/mock-client/config 读取失败"
      :message="loadDetail ? `${loadError} · ${loadDetail}` : loadError"
      style="margin-bottom: 16px"
      @retry="load"
    />

    <el-alert
      v-if="store.isProduction"
      type="warning"
      :closable="false"
      show-icon
      title="当前环境被标记为生产环境"
      description="平台会对前端下发 enabled=false，SDK 不会拦截任何请求；这不是故障。请切到开发环境，或按错误码索引 H 条处理。"
      style="margin-bottom: 16px"
    />
    <el-alert
      v-else-if="platformAnswer && platformAnswer.enabled === false"
      type="info"
      :closable="false"
      show-icon
      title="平台当前对该项目/环境返回 enabled=false"
      :description="platformAnswer.message || '该环境没有可下发的 mock 路径'"
      style="margin-bottom: 16px"
    />
    <el-alert
      v-if="rejectedCatchAll.length"
      type="error"
      :closable="false"
      show-icon
      title="有根级通配路径不会写进配置"
      :description="`${rejectedCatchAll.join('、')} 会连开发服务器自身（/@vite、/src、静态资源）一起拦截，SDK 会直接拒绝启动。请把规则改成具体前缀，例如 /api/pay/**。`"
      style="margin-bottom: 16px"
    />

    <el-card shadow="never" class="section-card">
      <template #header>
        <div class="card-head">
          <b>生成参数</b>
          <span class="muted">顶栏切换项目 / 环境后，本页片段立即跟随重算</span>
        </div>
      </template>
      <el-form label-width="118px" label-position="left" class="params-form">
        <el-form-item label="接入路线">
          <el-radio-group v-model="onboardRoute" size="small" data-testid="onboard-route">
            <el-radio-button v-for="item in ONBOARD_ROUTES" :key="item.key" :value="item.key">
              {{ item.label }}
            </el-radio-button>
          </el-radio-group>
          <div class="muted route-hint">{{ ONBOARD_ROUTES.find((item) => item.key === onboardRoute.value)?.summary }}</div>
        </el-form-item>
        <el-form-item label="真实后端">
          <el-input v-model="realBackend" size="small" placeholder="http://127.0.0.1:8080" class="param-input" />
          <span class="muted field-hint">未被 mock 命中的请求代理到这里，保证业务链路不断。</span>
        </el-form-item>
        <el-form-item label="SDK 本地路径">
          <el-input
            v-model="sdkPath"
            size="small"
            placeholder="/absolute/path/to/mock-platform/mock-frontend-sdk"
            class="param-input"
          />
          <span class="muted field-hint">SDK 随仓库分发（无 npm 发布），留空则按包名安装。</span>
        </el-form-item>
        <el-form-item label="配置 token">
          <el-input
            v-model="configToken"
            size="small"
            show-password
            placeholder="认证模式下的只读 token；本机模式留空"
            class="param-input"
          />
          <span class="muted field-hint">只写进本地 {{ CONFIG_FILE_NAME }}，不要提交、不要打进 bundle。</span>
        </el-form-item>
      </el-form>
    </el-card>

    <el-card shadow="never" class="section-card" data-testid="onboard-scaffold-card">
      <template #header>
        <div class="card-head">
          <b>一键接入与 SDK 版本</b>
          <PtBadge :tone="sdkSummary.tone" data-testid="onboard-sdk-latest">
            {{ sdkSummary.latestVersion ? `平台最新 ${sdkSummary.latestVersion}` : '未读取' }}
          </PtBadge>
        </div>
      </template>
      <div class="scaffold-grid">
        <div class="scaffold-col">
          <div class="scaffold-label">npx 一键接入：生成 {{ CONFIG_FILE_NAME }} 与对应框架代理模板</div>
          <el-radio-group v-model="framework" size="small" data-testid="onboard-framework">
            <el-radio-button v-for="item in SDK_FRAMEWORKS" :key="item.key" :value="item.key">
              {{ item.label }}
            </el-radio-button>
          </el-radio-group>
          <pre class="command-box scaffold-cmd" data-testid="onboard-scaffold-cmd">{{ scaffoldCmd }}</pre>
          <div class="scaffold-actions">
            <el-button size="small" plain data-testid="onboard-scaffold-copy" @click="copyText(scaffoldCmd, '接入命令')">
              复制命令
            </el-button>
            <span class="muted">代理模板：<code class="mono" data-testid="onboard-scaffold-template">{{ scaffoldTemplate }}</code></span>
          </div>
          <div class="muted scaffold-note">
            平台可达时按平台真实规则生成 paths，不可达回退到 --paths（缺省 /api/**）；加 --offline 完全离线生成。
            生成后运行 <code class="mono">npx mock-frontend-sdk check</code> 自检并对比平台最新版本。
          </div>
        </div>
        <div class="scaffold-col">
          <div class="scaffold-label">SDK 升级提示</div>
          <div v-if="sdkError" class="sdk-error" data-testid="onboard-sdk-error">{{ sdkError }}</div>
          <div class="sdk-meta">
            <span class="muted">平台最新</span>
            <b data-testid="onboard-sdk-version">{{ sdkSummary.latestVersion || '—' }}</b>
            <span class="muted">最低支持</span>
            <b data-testid="onboard-sdk-minimum">{{ sdkSummary.minimumVersion || '—' }}</b>
            <span class="muted">升级命令</span>
            <code class="mono" data-testid="onboard-sdk-upgrade">{{ sdkSummary.upgradeCommand || '—' }}</code>
          </div>
          <div class="sdk-check-row">
            <el-input
              v-model="localSdkVersion"
              size="small"
              placeholder="本地已装版本，如 1.1.0"
              class="sdk-input"
              data-testid="onboard-local-sdk"
            />
            <PtBadge :tone="sdkSummary.tone" data-testid="onboard-sdk-status">{{ sdkSummary.label }}</PtBadge>
          </div>
          <div class="muted sdk-message" data-testid="onboard-sdk-message">{{ sdkSummary.message }}</div>
          <ul v-if="sdkFeatures.length" class="sdk-features" data-testid="onboard-sdk-features">
            <li v-for="item in sdkFeatures" :key="item.version + item.title" data-testid="onboard-sdk-feature">
              <code class="mono">{{ item.version }}</code>
              <b>{{ item.title }}</b>
              <span class="muted">{{ item.detail }}</span>
            </li>
          </ul>
        </div>
      </div>
    </el-card>

    <el-row :gutter="16">
      <el-col :xs="24" :md="15">
        <el-card shadow="never" class="section-card">
          <template #header>
            <div class="card-head">
              <b>5 步接入清单</b>
              <el-button size="small" plain @click="copyText(steps.map((step) => `[${step.index}] ${step.title}${step.command ? `\n    $ ${step.command}` : ''}`).join('\n'), '清单')">
                复制清单
              </el-button>
            </div>
          </template>
          <LoadingSkeleton v-if="loading && !platformAnswer" :rows="4" />
          <ol v-else class="step-list" data-testid="onboard-steps">
            <li v-for="step in steps" :key="step.key" class="step-item" data-testid="onboard-step">
              <span class="step-no">{{ step.index }}</span>
              <div class="step-body">
                <div class="step-title">{{ step.title }}</div>
                <div class="muted step-detail">{{ step.detail }}</div>
                <pre v-if="step.command" class="command-box">{{ step.command }}</pre>
              </div>
              <el-button
                v-if="step.command"
                class="step-copy"
                size="small"
                text
                @click="copyText(step.command, '命令')"
              >
                复制
              </el-button>
            </li>
          </ol>
          <div class="production-note">
            <b>上线护栏</b>：{{ PRODUCTION_NOTE }}
          </div>
        </el-card>
      </el-col>

      <el-col :xs="24" :md="9">
        <el-card shadow="never" class="section-card">
          <template #header>
            <div class="card-head">
              <b>平台当前答案</b>
              <PtBadge v-if="platformState" :tone="platformState.tone" data-testid="onboard-platform-state">{{ platformState.label }}</PtBadge>
              <PtBadge v-else tone="neutral">未读取</PtBadge>
            </div>
          </template>
          <LoadingSkeleton v-if="loading && !platformAnswer" :rows="3" />
          <template v-else>
            <div class="muted answer-hint">{{ platformState ? platformState.hint : '配置接口读取失败，下面按空路径生成，运行时仍以平台为准。' }}</div>
            <div class="path-head">
              写进配置的 paths
              <b>{{ pathCount }}</b>
              条
            </div>
            <div v-if="pathCount" class="path-chips" data-testid="onboard-paths">
              <code v-for="path in built.config.paths" :key="path" class="path-chip mono" data-testid="onboard-path-chip">{{ path }}</code>
            </div>
            <div v-else class="muted empty-paths" data-testid="onboard-empty-paths">
              该环境还没有「已启用且未过期」的 HTTP 规则，配置里的 paths 会留空。
              <el-link type="primary" :underline="false" @click="router.push(sectionPath('http-rules'))">去 HTTP Mock 页新增规则</el-link>
              ；refreshIntervalMs 已经开启，规则加好后前端不用改文件、dev server 也不用重启。
            </div>
            <div class="answer-row">
              <span class="muted">命令行走同样的接口</span>
              <el-button size="small" text @click="copyText(generateCommand(project?.code, envCode), '命令')">复制</el-button>
            </div>
            <pre class="command-box command-inline">{{ generateCommand(project?.code, envCode) }}</pre>
          </template>
        </el-card>

        <el-card shadow="never" class="section-card">
          <template #header>
            <div class="card-head"><b>排障与文档</b></div>
          </template>
          <pre class="command-box">{{ snippets.status }}</pre>
          <ul class="doc-list">
            <li>接入错误码索引：{{ HELP_LINKS.errorIndex }}</li>
            <li>
              覆盖
              <code class="mono">CORS_ORIGIN_NOT_ALLOWED</code>、token 401/403、enabled=false、SDK 守卫、插件配置报错，
              每条含现象 / 原因 / 处置
            </li>
            <li>SDK 字段表与拦截矩阵：{{ HELP_LINKS.sdkReadme }}</li>
            <li>最小可跑示例（3 条命令）：{{ HELP_LINKS.example }}</li>
          </ul>
        </el-card>
      </el-col>
    </el-row>

    <el-card shadow="never" class="section-card" data-testid="config-import-card">
      <template #header>
        <div class="card-head">
          <b>{{ CONFIG_FILE_NAME }} 校验与导入向导</b>
          <PtBadge :tone="importSummaryInfo.tone" data-testid="config-import-state">{{ importSummaryInfo.label }}</PtBadge>
        </div>
      </template>
      <div class="muted import-hint">
        粘贴或选择已有的 {{ CONFIG_FILE_NAME }}，按 SDK 同口径一次列出全部问题（SDK 只抛第一个错误），
        再与平台当前下发的路径、作用域对齐，确认这份配置放到前端项目里真的会命中。
      </div>
      <div class="import-toolbar">
        <label class="import-file-btn">
          <input type="file" accept=".json,application/json" data-testid="config-import-file" @change="onImportFile" />
          选择文件
        </label>
        <el-button size="small" plain data-testid="config-import-sample" @click="fillImportSample">
          填入本页生成的配置
        </el-button>
        <el-button size="small" type="primary" data-testid="config-import-validate" @click="runImportCheck">
          校验并对齐
        </el-button>
        <el-button size="small" text data-testid="config-import-clear" @click="clearImport">清空</el-button>
      </div>
      <el-input
        v-model="importText"
        type="textarea"
        :rows="9"
        class="import-textarea"
        data-testid="config-import-text"
        placeholder='把 mock.config.json 的内容粘到这里，例如 {"enabled":true,"projectCode":"shop","envCode":"dev","paths":["/api/pay/**"]}'
        @input="importResult = null"
      />
      <div class="import-summary" data-testid="config-import-summary">
        <PtBadge :tone="importSummaryInfo.tone" data-testid="config-import-summary-badge">{{ importSummaryInfo.label }}</PtBadge>
        <span class="muted" data-testid="config-import-summary-text">{{ importSummaryInfo.text }}</span>
      </div>

      <template v-if="importResult">
        <div v-if="importIssues.length" class="import-issues" data-testid="config-import-issues">
          <div
            v-for="(issue, index) in importIssues"
            :key="issue.code + issue.field + index"
            class="import-issue"
            :data-level="issue.level"
            data-testid="config-import-issue"
          >
            <span class="issue-level" :data-level="issue.level">{{ levelLabel(ISSUE_LEVEL_LABEL, issue.level) }}</span>
            <code class="mono issue-code">{{ issue.code }}</code>
            <span class="issue-text">{{ issue.message }}</span>
          </div>
        </div>
        <div v-else class="import-ok muted" data-testid="config-import-no-issues">没有任何校验问题，这份配置可直接被 SDK 加载。</div>

        <template v-if="importDiff">
          <div class="import-section-title">
            与平台当前答案对齐
            <span class="muted">平台路径 {{ importDiff.platformPathCount }} 条 · 配置路径 {{ importDiff.configPathCount }} 条</span>
          </div>
          <div class="import-diff" data-testid="config-import-diff">
            <div
              v-for="row in importDiffRows"
              :key="row.key"
              class="import-diff-row"
              :data-level="row.level"
              data-testid="config-import-diff-row"
              :data-key="row.key"
            >
              <span class="issue-level" :data-level="row.level">{{ levelLabel(DIFF_LEVEL_LABEL, row.level) }}</span>
              <b class="diff-title">{{ row.title }}</b>
              <span class="issue-text">{{ row.detail }}</span>
            </div>
          </div>
          <div v-if="importDiff.missingPaths.length" class="import-path-list" data-testid="config-import-missing">
            <span class="muted">未被本地 paths 覆盖的平台路径：</span>
            <code v-for="item in importDiff.missingPaths" :key="item" class="path-chip mono" data-testid="config-import-missing-path">{{ item }}</code>
          </div>
          <div v-if="importDiff.extraPaths.length" class="import-path-list" data-testid="config-import-extra">
            <span class="muted">平台当前没有对应规则的本地路径：</span>
            <code v-for="item in importDiff.extraPaths" :key="item" class="path-chip mono" data-testid="config-import-extra-path">{{ item }}</code>
          </div>
        </template>

        <template v-if="importNormalizedText">
          <div class="import-section-title">
            规范化后的配置（SDK 实际读取的值）
            <el-button size="small" text data-testid="config-import-copy" @click="copyImportNormalized">复制</el-button>
          </div>
          <pre class="command-box" data-testid="config-import-normalized">{{ importNormalizedText }}</pre>
        </template>
      </template>
    </el-card>

    <el-card shadow="never" class="section-card" data-testid="onboard-snippets">
      <template #header>
        <div class="card-head">
          <b>可复制片段</b>
          <span class="muted">与 <code class="mono">mock-frontend-sdk</code> 字段一致，粘上即可运行</span>
        </div>
      </template>
      <el-tabs v-model="activeTab">
        <el-tab-pane :label="CONFIG_FILE_NAME" name="config">
          <div class="snippet-actions">
            <el-button size="small" plain data-testid="onboard-copy-config" @click="copyText(configText, CONFIG_FILE_NAME)">复制配置</el-button>
            <el-button size="small" plain @click="downloadConfig">下载 {{ CONFIG_FILE_NAME }}</el-button>
            <span class="muted">放到前端项目根目录；换环境只改 envCode，dev server 不用重启。</span>
          </div>
          <pre class="command-box" data-testid="onboard-config-json">{{ configText }}</pre>
        </el-tab-pane>
        <el-tab-pane label="vite.config.js" name="vite">
          <div class="snippet-actions">
            <el-button size="small" plain @click="copyText(snippets.vite, 'vite.config.js')">复制</el-button>
            <span class="muted">已带上真实后端代理，替掉手写 server.proxy 即可。</span>
          </div>
          <pre class="command-box" data-testid="onboard-vite-snippet">{{ snippets.vite }}</pre>
        </el-tab-pane>
        <el-tab-pane :label="isSdkRoute ? '入口 src/main.js' : '入口（插件路线无需改）'" name="entry">
          <template v-if="isSdkRoute">
            <div class="snippet-actions">
              <el-button size="small" plain @click="copyText(snippets.entry, '入口片段')">复制</el-button>
              <span class="muted">必须在第一个业务请求之前，且只调一次。</span>
            </div>
            <pre class="command-box" data-testid="onboard-entry-snippet">{{ snippets.entry }}</pre>
            <div class="muted ts-note">
              {{ install }}
              <el-button size="small" text @click="copyText(install, '安装命令')">复制</el-button>
            </div>
          </template>
          <div v-else class="muted">
            插件路线不需要改业务代码：Vite dev 代理按 {{ CONFIG_FILE_NAME }} 的 paths 转发，
            fetch 仍写真实路径。代价是新增规则要改文件或等插件 watch 生效。
          </div>
        </el-tab-pane>
        <el-tab-pane label="TypeScript" name="ts">
          <pre class="command-box">{{ snippets.ts }}</pre>
        </el-tab-pane>
      </el-tabs>
    </el-card>

    <el-card shadow="never" class="section-card">
      <template #header>
        <div class="card-head">
          <b>字段对照</b>
          <span class="muted">默认值取自 SDK，「本页生成」是当前选定作用域的实际值</span>
        </div>
      </template>
      <el-table :data="rows" size="small" class="field-table" data-testid="onboard-field-table">
        <el-table-column prop="name" label="字段" width="190">
          <template #default="{ row }"><code class="mono">{{ row.name }}</code></template>
        </el-table-column>
        <el-table-column prop="default" label="SDK 默认" width="120" />
        <el-table-column prop="generated" label="本页生成" width="160" />
        <el-table-column prop="note" label="说明" min-width="320" />
      </el-table>
    </el-card>
  </div>
</template>

<style scoped>
.section-card {
  margin-bottom: 16px;
}

.card-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.command-box {
  margin: 0;
  padding: 12px;
  background: var(--pt-code-bg);
  color: var(--pt-code-text);
  border-radius: 6px;
  font-family: 'SFMono-Regular', Consolas, monospace;
  font-size: 12px;
  white-space: pre-wrap;
  /* break-all 会把 mockctl 命令行从单词中间切断（--e nv），这里只在必要处折行 */
  overflow-wrap: anywhere;
  word-break: normal;
}

.params-form {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(320px, 1fr));
  gap: 4px 24px;
}

.param-input {
  max-width: 380px;
}

.route-hint,
.field-hint {
  font-size: 12px;
  line-height: 1.6;
}

.route-hint {
  margin-left: 12px;
}

.field-hint {
  margin-left: 12px;
}

.step-list {
  list-style: none;
  margin: 0;
  padding: 0;
}

.step-item {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 10px 0;
  border-bottom: 1px dashed var(--pt-line-soft);
}

.step-item:last-child {
  border-bottom: none;
}

.step-no {
  flex: none;
  width: 22px;
  height: 22px;
  border-radius: 50%;
  background: var(--pt-accent-soft, rgba(59, 130, 246, 0.12));
  color: var(--pt-accent, #2563eb);
  font-size: 12px;
  font-weight: 600;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.step-body {
  flex: 1;
  min-width: 0;
}

.step-title {
  font-weight: 600;
  margin-bottom: 2px;
}

.step-detail {
  font-size: 12px;
  line-height: 1.6;
  margin-bottom: 6px;
}

.step-copy {
  flex: none;
}

/* 右栏窄，命令行横向滚动比从 --env 中间断行好读 */
.command-inline {
  overflow-x: auto;
  white-space: pre;
  word-break: normal;
  overflow-wrap: normal;
}

.production-note {
  margin-top: 12px;
  padding: 10px 12px;
  border-radius: 6px;
  background: var(--pt-bg-soft, rgba(0, 0, 0, 0.03));
  font-size: 12px;
  line-height: 1.7;
}

.answer-hint {
  font-size: 12px;
  line-height: 1.6;
  margin-bottom: 10px;
}

.path-head {
  font-size: 12px;
  margin-bottom: 6px;
}

.path-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-bottom: 12px;
}

.path-chip {
  font-size: 11px;
  padding: 2px 6px;
  border-radius: 4px;
  background: var(--pt-code-bg);
  color: var(--pt-code-text);
}

.empty-paths {
  font-size: 12px;
  line-height: 1.7;
  margin-bottom: 12px;
}

.answer-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
  margin-bottom: 6px;
}

.doc-list {
  margin: 10px 0 0;
  padding-left: 18px;
  font-size: 12px;
  line-height: 1.9;
}

.snippet-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 10px;
  font-size: 12px;
}

.ts-note {
  margin-top: 10px;
  font-size: 12px;
}

.field-table {
  font-size: 12px;
}

.scaffold-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.05fr) minmax(0, 1fr);
  gap: 16px 28px;
}

.scaffold-col {
  min-width: 0;
}

.scaffold-label {
  font-size: 12px;
  font-weight: 600;
  margin-bottom: 8px;
}

.scaffold-cmd {
  margin-top: 8px;
}

.scaffold-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-top: 8px;
  font-size: 12px;
}

.scaffold-note {
  margin-top: 8px;
  font-size: 12px;
  line-height: 1.7;
}

.sdk-meta {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr);
  gap: 4px 10px;
  align-items: baseline;
  font-size: 12px;
}

.sdk-meta code {
  overflow-wrap: anywhere;
}

.sdk-check-row {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 10px 0 6px;
}

.sdk-input {
  max-width: 200px;
}

.sdk-message {
  font-size: 12px;
  line-height: 1.6;
}

.sdk-error {
  margin-bottom: 8px;
  font-size: 12px;
  color: var(--el-color-danger, #dc2626);
}

.sdk-features {
  margin: 10px 0 0;
  padding-left: 18px;
  font-size: 12px;
  line-height: 1.7;
}

.sdk-features li {
  margin-bottom: 4px;
}

@media (max-width: 960px) {
  .scaffold-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}

.import-hint {
  line-height: 1.6;
  margin-bottom: 10px;
}

.import-toolbar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}

.import-file-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 24px;
  padding: 0 10px;
  border: 1px solid var(--el-border-color);
  border-radius: 4px;
  font-size: 12px;
  color: var(--el-text-color-regular);
  background: var(--el-fill-color-blank);
  cursor: pointer;
}

.import-file-btn:hover {
  color: var(--el-color-primary);
  border-color: var(--el-color-primary);
}

.import-file-btn input[type='file'] {
  max-width: 150px;
  font-size: 12px;
}

.import-textarea :deep(.el-textarea__inner) {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12px;
  line-height: 1.55;
}

.import-summary {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 10px 0;
  flex-wrap: wrap;
}

.import-issues,
.import-diff {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-bottom: 8px;
}

.import-issue,
.import-diff-row {
  display: flex;
  align-items: baseline;
  gap: 8px;
  padding: 6px 10px;
  border-radius: 4px;
  border: 1px solid var(--el-border-color-lighter);
  font-size: 13px;
  line-height: 1.55;
  flex-wrap: wrap;
}

.import-issue[data-level='error'],
.import-diff-row[data-level='error'] {
  border-color: var(--el-color-danger-light-5);
  background: var(--el-color-danger-light-9);
}

.import-issue[data-level='warn'],
.import-diff-row[data-level='warn'] {
  border-color: var(--el-color-warning-light-5);
  background: var(--el-color-warning-light-9);
}

.import-diff-row[data-level='ok'] {
  border-color: var(--el-color-success-light-5);
  background: var(--el-color-success-light-9);
}

.issue-level {
  flex: none;
  padding: 0 6px;
  border-radius: 3px;
  font-size: 12px;
  font-weight: 600;
  color: #fff;
  background: var(--el-color-info);
}

.issue-level[data-level='error'] {
  background: var(--el-color-danger);
}

.issue-level[data-level='warn'] {
  background: var(--el-color-warning);
}

.issue-level[data-level='ok'] {
  background: var(--el-color-success);
}

.issue-level[data-level='info'] {
  background: var(--el-color-info);
}

.issue-code {
  flex: none;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.diff-title {
  flex: none;
}

.issue-text {
  flex: 1 1 320px;
  color: var(--el-text-color-regular);
  word-break: break-word;
}

.import-ok {
  margin-bottom: 8px;
  font-size: 13px;
}

.import-section-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-weight: 600;
  font-size: 13px;
  margin: 12px 0 8px;
  flex-wrap: wrap;
}

.import-path-list {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  margin-bottom: 8px;
  font-size: 12px;
}

</style>
