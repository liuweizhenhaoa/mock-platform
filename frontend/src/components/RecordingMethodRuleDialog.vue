<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from '../element'
import { commitRecordingMethodRule, previewRecordingMethodRule } from '../api/recordings'
import { newIdempotencyKey } from '../utils/recordingsToRules'

function errorText(error, fallback) {
  return error?.response?.data?.message || error?.message || fallback
}

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  projectId: { type: Number, default: null },
  recording: { type: Object, default: null },
  environment: { type: Object, default: null }
})
const emit = defineEmits(['update:modelValue', 'done'])

const visible = computed({
  get: () => props.modelValue,
  set: (value) => emit('update:modelValue', value)
})

const step = ref(0)
const form = reactive({
  className: '',
  methodName: '',
  argMatchType: 'NONE',
  argMatchValue: '',
  paramTypes: '',
  priority: 0
})
const idempotencyKey = ref('')
const preview = ref(null)
const previewError = ref('')
const previewLoading = ref(false)
const commitLoading = ref(false)
const commitError = ref('')
const result = ref(null)

const envId = computed(() => props.environment?.id ?? null)
const isProduction = computed(() => Boolean(props.environment?.production))
const hasBody = computed(() =>
  !props.recording?.responseSkipped && Boolean(props.recording?.responseBody)
)
const canPreview = computed(() =>
  form.className.trim() && form.methodName.trim() && hasBody.value && !isProduction.value
)

const ARG_MATCH_OPTIONS = [
  { value: 'NONE', label: '不匹配参数（任意重载）' },
  { value: 'EQUALS', label: '参数等于指定值' },
  { value: 'CONTAINS', label: '参数包含指定值' },
  { value: 'REGEX', label: '参数匹配正则' }
]

watch(
  () => props.modelValue,
  (open) => {
    if (open) reset()
  }
)

function reset() {
  step.value = 0
  form.className = ''
  form.methodName = ''
  form.argMatchType = 'NONE'
  form.argMatchValue = ''
  form.paramTypes = ''
  form.priority = 0
  idempotencyKey.value = newIdempotencyKey()
  preview.value = null
  previewError.value = ''
  previewLoading.value = false
  commitLoading.value = false
  commitError.value = ''
  result.value = null
}

function validateLocal() {
  const className = form.className.trim()
  const methodName = form.methodName.trim()
  if (!className) return '请填写类名（如 com.demo.OrderService）'
  if (!methodName) return '请填写方法名'
  if (!hasBody.value) return '该录制没有可用响应体（已跳过或为空），无法转为方法规则'
  if (isProduction.value) return '生产环境不允许录制转方法规则'
  const matchType = form.argMatchType
  if (matchType !== 'NONE' && !form.argMatchValue.trim()) {
    return '选择了参数匹配类型时必须填写参数匹配值'
  }
  if (matchType === 'REGEX') {
    try {
      new RegExp(form.argMatchValue.trim())
    } catch {
      return '参数匹配值不是合法正则'
    }
  }
  return ''
}

async function doPreview() {
  const localError = validateLocal()
  if (localError) {
    previewError.value = localError
    return
  }
  previewLoading.value = true
  previewError.value = ''
  try {
    const { data } = await previewRecordingMethodRule(props.projectId, props.recording.id, payload())
    preview.value = data
    step.value = 1
  } catch (error) {
    previewError.value = errorText(error, '预检失败')
  } finally {
    previewLoading.value = false
  }
}

async function doCommit() {
  commitLoading.value = true
  commitError.value = ''
  try {
    const { data } = await commitRecordingMethodRule(props.projectId, props.recording.id, payload())
    result.value = data
    step.value = 2
    emit('done', { ruleId: data.ruleId, idempotentReplay: Boolean(data.idempotentReplay) })
  } catch (error) {
    commitError.value = errorText(error, '提交失败')
  } finally {
    commitLoading.value = false
  }
}

function payload() {
  const body = {
    environmentId: envId.value,
    className: form.className.trim(),
    methodName: form.methodName.trim(),
    argMatchType: form.argMatchType,
    priority: Number(form.priority) || 0
  }
  if (form.argMatchType !== 'NONE') body.argMatchValue = form.argMatchValue.trim()
  if (form.paramTypes.trim()) body.paramTypes = form.paramTypes.trim()
  if (idempotencyKey.value) body.idempotencyKey = idempotencyKey.value
  return body
}

function backToForm() {
  step.value = 0
  preview.value = null
  commitError.value = ''
}

function close() {
  visible.value = false
}
</script>

<template>
  <el-dialog
    v-model="visible"
    title="录制转方法规则（探针）"
    width="min(720px, 94vw)"
    append-to-body
    destroy-on-close
    data-testid="method-rule-dialog"
  >
    <el-alert
      v-if="step === 0"
      type="info"
      :closable="false"
      show-icon
      class="mr-dialog-tip"
    >
      把这条录制的响应体变成一条 JVM 方法级规则草稿：类名/方法名由你指定（录制只有 HTTP 语义，
      平台无法推断调用点），生成的规则 source=RECORDING、默认停用，等探针校验类/方法存在后再启用。
    </el-alert>

    <el-alert
      v-if="isProduction"
      type="warning"
      :closable="false"
      show-icon
      title="生产环境不允许录制转方法规则"
      class="mr-dialog-tip"
    />

    <!-- 第 1 步：目标方法与参数 -->
    <div v-if="step === 0" class="mr-form" data-testid="mr-form">
      <div v-if="previewError" class="mr-error" data-testid="mr-error">{{ previewError }}</div>
      <div class="mr-recording mono" data-testid="mr-recording">
        {{ recording?.method }} {{ recording?.path }} → {{ recording?.targetHost || '未知目标服务' }}
        <span v-if="recording?.responseStatus">（{{ recording.responseStatus }}）</span>
      </div>
      <el-form label-width="110px" label-position="left">
        <el-form-item label="类名" required>
          <el-input
            v-model="form.className"
            class="mono"
            placeholder="com.demo.OrderService"
            data-testid="mr-className"
          />
        </el-form-item>
        <el-form-item label="方法名" required>
          <el-input
            v-model="form.methodName"
            class="mono"
            placeholder="queryOrder"
            data-testid="mr-methodName"
          />
        </el-form-item>
        <el-form-item label="参数匹配">
          <el-select v-model="form.argMatchType" data-testid="mr-argMatchType" style="width: 100%">
            <el-option
              v-for="option in ARG_MATCH_OPTIONS"
              :key="option.value"
              :value="option.value"
              :label="option.label"
            />
          </el-select>
        </el-form-item>
        <el-form-item v-if="form.argMatchType !== 'NONE'" label="参数匹配值" required>
          <el-input
            v-model="form.argMatchValue"
            class="mono"
            placeholder="参数值或正则"
            data-testid="mr-argMatchValue"
          />
        </el-form-item>
        <el-form-item label="参数类型">
          <el-input
            v-model="form.paramTypes"
            class="mono"
            placeholder="可选，逗号分隔，如 java.lang.String,int；留空表示任意重载"
            data-testid="mr-paramTypes"
          />
        </el-form-item>
        <el-form-item label="优先级">
          <el-input-number v-model="form.priority" :min="0" data-testid="mr-priority" />
        </el-form-item>
      </el-form>
      <div class="mr-dialog-foot">
        <el-button @click="close">取消</el-button>
        <el-button
          type="primary"
          :loading="previewLoading"
          :disabled="!canPreview"
          data-testid="mr-preview"
          @click="doPreview"
        >预检（不落库）</el-button>
      </div>
    </div>

    <!-- 第 2 步：预检结果 -->
    <div v-else-if="step === 1" class="mr-form" data-testid="mr-preview">
      <div class="mr-recording mono">{{ recording?.method }} {{ recording?.path }}</div>
      <el-alert
        v-if="preview?.conflict?.conflict"
        type="warning"
        :closable="false"
        show-icon
        class="mr-dialog-tip"
        data-testid="mr-conflict"
      >
        同环境已存在同目标方法规则（ruleId {{ preview.conflict.existingRuleId }}）；
        提交时若该规则创建者与当前用户不同将被拒绝。
      </el-alert>
      <el-alert
        v-else
        type="success"
        :closable="false"
        show-icon
        class="mr-dialog-tip"
        data-testid="mr-ok"
      >
        {{ preview?.message }}
      </el-alert>
      <dl class="mr-fields">
        <div><dt>目标方法</dt><dd class="mono">{{ preview?.draft?.className }}#{{ preview?.draft?.methodName }}</dd></div>
        <div><dt>参数匹配</dt><dd class="mono">{{ preview?.draft?.argMatchType }}<template v-if="preview?.draft?.argMatchValue"> · {{ preview.draft.argMatchValue }}</template></dd></div>
        <div><dt>参数类型</dt><dd class="mono">{{ preview?.draft?.paramTypes || '任意重载' }}</dd></div>
        <div><dt>优先级</dt><dd>{{ preview?.draft?.priority }}</dd></div>
        <div><dt>响应体</dt><dd>{{ preview?.draft?.returnJsonChars }} 字符（取自录制，入库时已脱敏）</dd></div>
        <div><dt>生成结果</dt><dd>source=RECORDING 的停用规则草稿，等待探针校验</dd></div>
      </dl>
      <pre class="code-block" data-testid="mr-body-preview">{{ preview?.draft?.returnJsonPreview }}</pre>
      <div v-if="commitError" class="mr-error" data-testid="mr-commit-error">{{ commitError }}</div>
      <div class="mr-dialog-foot">
        <el-button data-testid="mr-back" @click="backToForm">返回修改</el-button>
        <el-button type="primary" :loading="commitLoading" data-testid="mr-commit" @click="doCommit">
          确认生成（幂等键 {{ idempotencyKey.slice(0, 8) }}…）
        </el-button>
      </div>
    </div>

    <!-- 第 3 步：结果 -->
    <div v-else class="mr-form" data-testid="mr-result">
      <el-alert
        v-if="result?.idempotentReplay"
        type="info"
        :closable="false"
        show-icon
        class="mr-dialog-tip"
      >
        幂等命中（键 {{ result.idempotencyKey }}）：同一提交不会重复生成规则，下面回放的是上次的结果。
      </el-alert>
      <el-alert
        v-else
        type="success"
        :closable="false"
        show-icon
        title="已生成方法规则草稿"
        class="mr-dialog-tip"
      />
      <dl class="mr-fields">
        <div><dt>规则 ID</dt><dd>#{{ result?.ruleId }}</dd></div>
        <div><dt>目标方法</dt><dd class="mono">{{ result?.className }}#{{ result?.methodName }}</dd></div>
        <div><dt>状态</dt><dd>默认停用 · 等待探针校验类/方法存在</dd></div>
      </dl>
      <div class="mr-dialog-foot">
        <el-button @click="close">完成</el-button>
      </div>
    </div>
  </el-dialog>
</template>

<style scoped>
.mr-dialog-tip {
  margin-bottom: 12px;
}

.mr-form {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.mr-recording {
  padding: 8px 10px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-surface-2);
  font-size: 12px;
  color: var(--pt-text);
  word-break: break-all;
}

.mr-error {
  padding: 8px 10px;
  border: 1px solid var(--pt-danger);
  border-radius: var(--pt-r-md);
  background: var(--pt-surface-2);
  color: var(--pt-danger);
  font-size: 12px;
}

.mr-fields {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 6px 16px;
  margin: 0;
  font-size: 12px;
}

.mr-fields > div {
  display: flex;
  gap: 8px;
}

.mr-fields dt {
  flex: none;
  color: var(--pt-muted);
}

.mr-fields dd {
  margin: 0;
  word-break: break-all;
}

.mr-dialog-foot {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 4px;
}

.code-block {
  max-height: 220px;
  overflow: auto;
  padding: 10px 12px;
  margin: 0;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-surface-2);
  font-size: 12px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-all;
  color: var(--pt-text);
}
</style>
