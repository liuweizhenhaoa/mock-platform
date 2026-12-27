<script setup>
import { computed } from 'vue'
import { ElMessage } from '../element'
import PtBadge from './ui/PtBadge.vue'
import PtIcon from './ui/PtIcon.vue'
import StatusTag from './ui/StatusTag.vue'
import { actorLabel } from '../utils/actor'
import { extractBatchNo } from '../utils/deepLink'
import { mockBaseUrl } from '../utils/endpoint'
import { buildCurlCommand, faultBadgeTitle, faultFromLog } from '../utils/faultLog'
import { missReasonText } from '../utils/missReason'
import { formatDateTime } from '../utils/time'

const props = defineProps({
  log: { type: Object, default: null },
  loading: { type: Boolean, default: false },
  error: { type: String, default: '' },
  projectCode: { type: String, default: '' }
})

const emit = defineEmits(['close', 'retry'])

const method = computed(() => String(props.log?.httpMethod || 'GET').toUpperCase())

const statusCode = computed(() => {
  const match = String(props.log?.responseSummary || '').trim().match(/^(\d{3})\b/)
  return match ? match[1] : ''
})

/** 故障注入记录：徽标说人话（超时 / 断连），不再让新手直面 000。 */
const fault = computed(() => faultFromLog(props.log))
const faultTitle = computed(() => faultBadgeTitle(fault.value))

const batchNo = computed(() => extractBatchNo({
  tradeBatch: props.log?.tradeBatch,
  headerText: props.log?.requestHeaders,
  body: props.log?.requestBody || props.log?.responseSummary
}))

const headerEntries = computed(() => {
  const lines = String(props.log?.requestHeaders || '').split('\n').filter(Boolean)
  return lines.map((line, index) => {
    const separator = line.indexOf(':')
    const name = separator < 0 ? '' : line.slice(0, separator).trim()
    const value = separator < 0 ? line : line.slice(separator + 1).trim()
    return { key: `${index}-${name}`, name, value }
  })
})

const diagnostics = computed(() => {
  if (!props.log?.diagnostics) return null
  try {
    return JSON.parse(props.log.diagnostics)
  } catch (error) {
    return null
  }
})

const candidates = computed(() => diagnostics.value?.candidates || [])

const requestUrl = computed(() => {
  if (!props.log || !props.projectCode) return ''
  const rawPath = props.log.requestPath || props.log.target || '/'
  const path = rawPath.startsWith('/') ? rawPath : `/${rawPath}`
  const query = props.log.requestQuery ? `?${props.log.requestQuery}` : ''
  return `${mockBaseUrl(props.projectCode)}${path}${query}`
})

const requestBody = computed(() => prettyJson(props.log?.requestBody))
const responseSummary = computed(() => String(props.log?.responseSummary || '').trim())

function prettyJson(value) {
  const text = String(value || '').trim()
  if (!text) return ''
  try {
    return JSON.stringify(JSON.parse(text), null, 2)
  } catch (error) {
    return text
  }
}

function formatTime(value) {
  return value ? formatDateTime(value, '-') : '-'
}

function ruleLabel(log) {
  if (!log?.ruleId) return '未关联规则'
  return `#${log.ruleId}${log.ruleName ? ` ${log.ruleName}` : ''}`
}

async function copyCurl() {
  if (!requestUrl.value) {
    ElMessage.warning('缺少项目信息，无法拼出 curl')
    return
  }
  const command = buildCurlCommand({
    method: method.value,
    url: requestUrl.value,
    headersText: props.log?.requestHeaders || '',
    body: props.log?.requestBody || ''
  })
  try {
    await navigator.clipboard.writeText(command)
    ElMessage.success('curl 已复制（敏感请求头已脱敏为 ***）')
  } catch (error) {
    ElMessage.warning('复制失败，请手动选择 Mock 地址')
  }
}
</script>

<template>
  <aside class="log-detail-panel" aria-label="调用记录详情" tabindex="-1">
    <header class="log-detail-head">
      <div class="log-detail-nav">
        <button type="button" class="log-detail-back" @click="emit('close')">
          <PtIcon name="chev" :size="12" class="log-back-icon" />
          <span>最近调用</span>
        </button>
        <button type="button" class="log-detail-close" aria-label="关闭详情" @click="emit('close')">
          <PtIcon name="x" :size="16" />
        </button>
      </div>

      <template v-if="log">
        <div class="log-detail-title">
          <span class="log-method mono">{{ method }}</span>
          <code class="log-path mono" :title="log.requestPath || log.target">{{ log.requestPath || log.target || '-' }}</code>
        </div>
        <div class="log-detail-badges">
          <StatusTag
            :status="log.matched ? 'success' : 'danger'"
            :label="log.matched ? '命中规则' : '未命中'"
          />
          <PtBadge v-if="fault" tone="danger" :title="faultTitle">故障 · {{ fault.label }}</PtBadge>
          <PtBadge v-else-if="statusCode" tone="neutral">{{ statusCode }}</PtBadge>
          <span class="log-id mono">#{{ log.id }}</span>
        </div>
        <p class="log-detail-sub">
          {{ formatTime(log.createdAt) }} · {{ log.durationMs ?? 0 }} ms
          <template v-if="log.environment"> · {{ log.environment }}</template>
        </p>
      </template>
      <div v-else class="log-detail-title">
        <span class="log-kicker">调用记录</span>
      </div>
    </header>

    <div class="log-detail-body">
      <div v-if="loading && !log" class="log-detail-state">加载中…</div>
      <div v-else-if="error && !log" class="log-detail-state is-error">
        <p>{{ error }}</p>
        <el-button size="small" @click="emit('retry')">重试</el-button>
      </div>
      <template v-else-if="log">
        <div v-if="loading" class="log-detail-note">正在加载完整详情…</div>
        <div v-if="error" class="log-detail-note is-error">
          {{ error }}
          <button type="button" class="log-inline-link" @click="emit('retry')">重试</button>
        </div>

        <section class="log-section">
          <h4>命中与规则</h4>
          <dl class="log-kv">
            <div>
              <dt>命中结果</dt>
              <dd>
                <StatusTag
                  :status="log.matched ? 'success' : 'danger'"
                  :label="log.matched ? '命中规则' : '未命中'"
                />
              </dd>
            </div>
            <div v-if="!log.matched">
              <dt>未命中原因</dt>
              <dd>{{ missReasonText(log.missReason) || '-' }}</dd>
            </div>
            <div>
              <dt>规则</dt>
              <dd class="break">{{ ruleLabel(log) }}</dd>
            </div>
            <div v-if="log.ruleOwner">
              <dt>规则所有者</dt>
              <dd>{{ actorLabel(log.ruleOwner) }}</dd>
            </div>
            <div>
              <dt>环境</dt>
              <dd>{{ log.environment || '项目级' }}</dd>
            </div>
            <div v-if="log.instanceId">
              <dt>实例</dt>
              <dd class="mono break">{{ log.instanceId }}</dd>
            </div>
            <div v-if="log.remoteIp">
              <dt>来源 IP</dt>
              <dd class="mono break">{{ log.remoteIp }}</dd>
            </div>
            <div>
              <dt>耗时</dt>
              <dd class="mono">{{ log.durationMs ?? 0 }} ms</dd>
            </div>
          </dl>
        </section>

        <section class="log-section">
          <h4>Trace</h4>
          <dl class="log-kv">
            <div>
              <dt>Trace ID</dt>
              <dd class="mono break">{{ log.traceId || '-' }}</dd>
            </div>
            <div v-if="log.clientTraceId">
              <dt>客户端 Trace ID</dt>
              <dd class="mono break">{{ log.clientTraceId }}</dd>
            </div>
            <div v-if="batchNo">
              <dt>批次号</dt>
              <dd class="mono break">{{ batchNo }}</dd>
            </div>
          </dl>
        </section>

        <section class="log-section">
          <h4 class="log-title-row">
            <span>请求</span>
            <button type="button" class="log-inline-link" data-testid="log-copy-curl" @click="copyCurl">
              复制 curl
            </button>
          </h4>
          <dl class="log-kv">
            <div>
              <dt>方法 / 路径</dt>
              <dd class="mono break">{{ method }} {{ log.requestPath || log.target || '-' }}</dd>
            </div>
            <div v-if="requestUrl">
              <dt>Mock 地址</dt>
              <dd class="mono break">{{ requestUrl }}</dd>
            </div>
            <div v-if="log.requestQuery">
              <dt>查询参数</dt>
              <dd class="mono break">{{ log.requestQuery }}</dd>
            </div>
            <div v-if="log.requestSummary">
              <dt>请求摘要</dt>
              <dd class="break">{{ log.requestSummary }}</dd>
            </div>
          </dl>

          <div class="log-block">
            <div class="log-block-head">
              <span>请求头</span>
              <small>{{ headerEntries.length }} 项 · 敏感值脱敏</small>
            </div>
            <div v-if="headerEntries.length" class="log-headers">
              <div v-for="entry in headerEntries" :key="entry.key" class="log-header-row">
                <span class="log-header-name mono">{{ entry.name || '（无名称）' }}</span>
                <span class="log-header-value mono">{{ entry.value || '-' }}</span>
              </div>
            </div>
            <p v-else class="log-empty">无请求头</p>
          </div>

          <div class="log-block">
            <div class="log-block-head">
              <span>请求体</span>
              <small v-if="requestBody">{{ requestBody.length }} 字符</small>
            </div>
            <pre class="log-code">{{ requestBody || '（空）' }}</pre>
          </div>
        </section>

        <section class="log-section">
          <h4>响应</h4>
          <div v-if="statusCode" class="log-status-line">
            <span class="log-kicker">{{ fault ? '故障效果' : '状态码' }}</span>
            <template v-if="fault">
              <b>{{ fault.label }}</b>
              <small class="log-fault-note">
                响应头已发出，响应体（{{ fault.promisedBytes }} 字节）未返回<span v-if="fault.holdMs">，先挂起 {{ fault.holdMs }} ms</span><span v-else>，立即断开</span>
              </small>
            </template>
            <b v-else class="mono">{{ statusCode }}</b>
          </div>
          <div class="log-block">
            <div class="log-block-head">
              <span>响应摘要</span>
              <small v-if="responseSummary">{{ responseSummary.length }} 字符</small>
            </div>
            <pre class="log-code">{{ responseSummary || '（空）' }}</pre>
          </div>
        </section>

        <section v-if="candidates.length" class="log-section">
          <h4>
            候选规则与失败条件
            <small>{{ candidates.length }} 条候选</small>
          </h4>
          <div
            v-for="candidate in candidates"
            :key="candidate.ruleId"
            class="log-candidate"
            :class="{ 'is-matched': candidate.matched }"
          >
            <div class="log-candidate-head">
              <span class="mono">#{{ candidate.ruleId }}</span>
              <span class="log-candidate-name">{{ candidate.ruleName }}</span>
              <StatusTag
                :status="candidate.matched ? 'success' : 'danger'"
                :label="candidate.matched ? '命中' : '未命中'"
              />
            </div>
            <div v-if="candidate.failedConditions?.length" class="log-conditions">
              <div v-for="(condition, index) in candidate.failedConditions" :key="index" class="log-condition">
                <div class="log-condition-head">
                  <PtBadge tone="warn">{{ condition.type }}</PtBadge>
                  <code>{{ condition.key }}</code>
                </div>
                <p>{{ condition.message }}</p>
                <div class="log-condition-compare">
                  <span>期望 <code>{{ condition.expected ?? '-' }}</code></span>
                  <span>实际 <code>{{ condition.actual ?? '-' }}</code></span>
                </div>
              </div>
            </div>
            <div v-else class="log-candidate-ok">没有失败条件</div>
          </div>
        </section>
      </template>
    </div>
  </aside>
</template>

<style scoped>
.log-detail-panel {
  position: sticky;
  top: 16px;
  display: flex;
  flex-direction: column;
  flex: 1;
  min-width: 0;
  min-height: 0;
  max-height: calc(100vh - 96px);
  overflow: hidden;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel);
  box-shadow: var(--pt-shadow-card);
}

.log-detail-panel:focus {
  outline: none;
}

.log-detail-head {
  flex: none;
  padding: 10px 12px 10px;
  border-bottom: 1px solid var(--pt-line-soft);
}

.log-detail-nav {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 8px;
}

.log-detail-back {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 2px 4px;
  margin-left: -4px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--pt-accent-text);
  font-size: 11px;
  cursor: pointer;
}

.log-detail-back:hover {
  background: var(--pt-accent-soft);
}

.log-back-icon {
  transform: rotate(180deg);
}

.log-detail-close {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 24px;
  height: 24px;
  padding: 0;
  border: 1px solid var(--pt-line-soft);
  border-radius: 6px;
  background: var(--pt-panel);
  color: var(--pt-muted);
  cursor: pointer;
}

.log-detail-close:hover {
  color: var(--pt-text);
  background: var(--pt-panel-2);
}

.log-detail-title {
  display: flex;
  align-items: baseline;
  gap: 6px;
  min-width: 0;
}

.log-method {
  flex: none;
  font-size: 11px;
  font-weight: 700;
  color: var(--pt-text);
}

.log-path {
  min-width: 0;
  overflow-wrap: anywhere;
  font-size: 12px;
  font-weight: 600;
  color: var(--pt-text);
}

.log-kicker {
  font-size: 9.5px;
  font-weight: 700;
  letter-spacing: 0.1em;
  color: var(--pt-faint);
}

.log-detail-badges {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 5px;
  margin-top: 6px;
}

.log-id {
  font-size: 10px;
  color: var(--pt-faint);
}

.log-detail-sub {
  margin: 5px 0 0;
  font-size: 10.5px;
  line-height: 1.5;
  color: var(--pt-muted);
}

.log-detail-body {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: 4px 12px 14px;
}

.log-detail-state {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  padding: 28px 8px;
  font-size: 11px;
  color: var(--pt-muted);
  text-align: center;
}

.log-detail-state.is-error {
  color: var(--pt-danger);
}

.log-detail-state p {
  margin: 0;
}

.log-detail-note {
  margin: 8px 0 0;
  padding: 6px 8px;
  border-radius: 6px;
  background: var(--pt-surface-2);
  font-size: 10.5px;
  color: var(--pt-muted);
}

.log-detail-note.is-error {
  background: var(--pt-danger-soft, var(--pt-surface-2));
  color: var(--pt-danger);
}

.log-inline-link {
  margin-left: 4px;
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--pt-accent-text);
  font-size: inherit;
  cursor: pointer;
  text-decoration: underline;
}

.log-section {
  padding-top: 10px;
  margin-top: 10px;
  border-top: 1px solid var(--pt-line-soft);
}

.log-section:first-of-type {
  margin-top: 4px;
  border-top: none;
}

.log-section h4 {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  margin: 0 0 7px;
  font-size: 11px;
  font-weight: 700;
  color: var(--pt-text);
}

.log-section h4 small {
  font-size: 10px;
  font-weight: 400;
  color: var(--pt-faint);
}

.log-kv {
  display: flex;
  flex-direction: column;
  gap: 5px;
  margin: 0;
}

.log-kv > div {
  display: grid;
  grid-template-columns: 68px minmax(0, 1fr);
  gap: 8px;
  align-items: start;
}

.log-kv dt {
  font-size: 10.5px;
  line-height: 1.55;
  color: var(--pt-faint);
}

.log-kv dd {
  margin: 0;
  min-width: 0;
  font-size: 10.5px;
  line-height: 1.55;
  color: var(--pt-text);
}

.break {
  overflow-wrap: anywhere;
  word-break: break-word;
}

.log-block {
  margin-top: 9px;
}

.log-block-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 4px;
  font-size: 10.5px;
  color: var(--pt-muted);
}

.log-block-head small {
  font-size: 9.5px;
  color: var(--pt-faint);
}

.log-headers {
  border: 1px solid var(--pt-line-soft);
  border-radius: 6px;
  overflow: hidden;
  background: var(--pt-bg);
}

.log-header-row {
  display: grid;
  grid-template-columns: minmax(72px, 0.8fr) minmax(0, 1.2fr);
  gap: 8px;
  padding: 4px 6px;
  border-top: 1px solid var(--pt-line-soft);
  font-size: 10px;
  line-height: 1.45;
}

.log-header-row:first-child {
  border-top: none;
}

.log-header-name {
  color: var(--pt-muted);
  overflow-wrap: anywhere;
}

.log-header-value {
  color: var(--pt-text);
  overflow-wrap: anywhere;
  word-break: break-word;
}

.log-code {
  max-height: 180px;
  margin: 0;
  padding: 7px 8px;
  overflow: auto;
  border: 1px solid var(--pt-line-soft);
  border-radius: 6px;
  background: var(--pt-bg);
  font-family: var(--pt-font-mono);
  font-size: 10px;
  line-height: 1.55;
  white-space: pre-wrap;
  word-break: break-word;
  color: var(--pt-text);
}

.log-empty {
  margin: 0;
  font-size: 10.5px;
  color: var(--pt-faint);
}

.log-status-line {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 6px;
  margin-bottom: 4px;
  font-size: 11px;
}

.log-fault-note {
  color: var(--pt-muted, var(--pt-faint));
}

.log-title-row {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
}

.log-candidate {
  padding: 7px 8px;
  margin-top: 6px;
  border: 1px solid var(--pt-line-soft);
  border-radius: 6px;
  background: var(--pt-panel-2);
}

.log-candidate.is-matched {
  border-color: var(--pt-success-line, var(--pt-line));
}

.log-candidate-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 5px;
  font-size: 10.5px;
  color: var(--pt-text);
}

.log-candidate-name {
  flex: 1;
  min-width: 0;
  overflow-wrap: anywhere;
}

.log-conditions {
  margin-top: 5px;
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.log-condition {
  padding-top: 5px;
  border-top: 1px dashed var(--pt-line-soft);
  font-size: 10px;
  line-height: 1.5;
  color: var(--pt-muted);
}

.log-condition-head {
  display: flex;
  align-items: center;
  gap: 4px;
  min-width: 0;
}

.log-condition-head code {
  overflow-wrap: anywhere;
  color: var(--pt-text);
}

.log-condition p {
  margin: 3px 0 0;
}

.log-condition-compare {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 10px;
  margin-top: 2px;
  color: var(--pt-faint);
}

.log-condition-compare code {
  color: var(--pt-muted);
  overflow-wrap: anywhere;
}

.log-candidate-ok {
  margin-top: 4px;
  font-size: 10px;
  color: var(--pt-success);
}

@media (max-width: 1100px) {
  .log-detail-panel {
    position: fixed;
    top: 0;
    right: 0;
    bottom: 0;
    z-index: 1301;
    width: min(460px, 94vw);
    max-height: none;
    border: none;
    border-left: 1px solid var(--pt-line);
    border-radius: 0;
    box-shadow: -16px 0 42px var(--pt-drawer-shadow);
  }
}
</style>
