<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useProjectStore } from '../store/project'
import {
  createMethodRule,
  deleteMethodRule,
  listMethodRules,
  updateMethodRule
} from '../api/methodRules'

const store = useProjectStore()
const rules = ref([])
const loading = ref(false)
const dialogVisible = ref(false)
const editingId = ref(null)

const form = reactive({
  className: '',
  methodName: '',
  argMatchType: 'NONE',
  argMatchValue: '',
  returnJson: '{\n  "ok": true\n}',
  priority: 0,
  enabled: true
})

const project = computed(() => store.currentProject)

watch(
  () => store.currentId,
  async (id) => {
    rules.value = []
    if (id) await loadRules()
  },
  { immediate: true }
)

async function loadRules() {
  if (!store.currentId) return
  loading.value = true
  try {
    const { data } = await listMethodRules(store.currentId)
    rules.value = data
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editingId.value = null
  Object.assign(form, {
    className: 'com.example.demo.UserService',
    methodName: 'getUser',
    argMatchType: 'EQUALS',
    argMatchValue: '1',
    returnJson: '{\n  "id": "1",\n  "name": "Mocked Alice"\n}',
    priority: 0,
    enabled: true
  })
  dialogVisible.value = true
}

function openEdit(rule) {
  editingId.value = rule.id
  Object.assign(form, {
    className: rule.className,
    methodName: rule.methodName,
    argMatchType: rule.argMatchType,
    argMatchValue: rule.argMatchValue || '',
    returnJson: rule.returnJson,
    priority: rule.priority,
    enabled: rule.enabled
  })
  dialogVisible.value = true
}

async function save() {
  if (!form.className || !form.methodName) {
    ElMessage.warning('请填写类名和方法名')
    return
  }
  if (form.argMatchType !== 'NONE' && !form.argMatchValue) {
    ElMessage.warning('匹配方式不是 NONE 时必须填写匹配值')
    return
  }
  try {
    JSON.parse(form.returnJson)
  } catch (error) {
    ElMessage.error('返回 JSON 不合法；返回字符串时需写成 "Hello"（带双引号）')
    return
  }
  const payload = {
    ...form,
    argMatchValue: form.argMatchType === 'NONE' ? null : form.argMatchValue
  }
  if (editingId.value) {
    await updateMethodRule(editingId.value, payload)
  } else {
    await createMethodRule(store.currentId, payload)
  }
  dialogVisible.value = false
  await loadRules()
  ElMessage.success('保存成功')
}

async function remove(rule) {
  await ElMessageBox.confirm(
    `确定删除方法规则 ${rule.className}#${rule.methodName} 吗？`,
    '删除规则',
    { type: 'warning' }
  )
  await deleteMethodRule(rule.id)
  await loadRules()
  ElMessage.success('已删除')
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <h2 class="page-title">方法 Mock <small>Java Agent 按类名 + 方法名 + 参数匹配</small></h2>
      <div class="toolbar">
        <el-button @click="loadRules">刷新</el-button>
        <el-button type="primary" :disabled="!project" @click="openCreate">新建规则</el-button>
      </div>
    </div>

    <el-alert
      v-if="!project"
      type="info"
      :closable="false"
      title="请先在「项目 / 环境」中选择或创建项目"
      style="margin-bottom: 16px"
    />
    <el-alert
      v-else
      type="info"
      :closable="false"
      title="Agent 启动参数示例：-javaagent:mock-agent.jar=server=http://localhost:8081,projectCode=PROJECT_CODE,token=<项目 Agent Token>（Token 在「项目 / 环境」页查看）"
      style="margin-bottom: 16px"
    />

    <el-table v-if="project" :data="rules" v-loading="loading" border>
      <el-table-column label="类名" min-width="220">
        <template #default="{ row }"><span class="mono">{{ row.className }}</span></template>
      </el-table-column>
      <el-table-column label="方法名" min-width="120">
        <template #default="{ row }"><span class="mono">{{ row.methodName }}</span></template>
      </el-table-column>
      <el-table-column label="参数匹配" width="180">
        <template #default="{ row }">
          <el-tag size="small" :type="row.argMatchType === 'NONE' ? 'info' : 'warning'">{{ row.argMatchType }}</el-tag>
          <span v-if="row.argMatchValue" class="mono" style="margin-left: 6px">{{ row.argMatchValue }}</span>
        </template>
      </el-table-column>
      <el-table-column label="返回 JSON" min-width="240">
        <template #default="{ row }">
          <span class="mono" style="display: block; max-height: 44px; overflow: hidden">{{ row.returnJson }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="priority" label="优先级" width="80" />
      <el-table-column label="启用" width="80">
        <template #default="{ row }">
          <el-tag :type="row.enabled ? 'success' : 'info'" size="small">{{ row.enabled ? '是' : '否' }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="160">
        <template #default="{ row }">
          <el-button size="small" @click="openEdit(row)">编辑</el-button>
          <el-button size="small" type="danger" plain @click="remove(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="dialogVisible" :title="editingId ? '编辑方法规则' : '新建方法规则'" width="680px">
      <el-form label-width="110px">
        <el-form-item label="类名" required>
          <el-input v-model="form.className" placeholder="com.example.demo.UserService" />
        </el-form-item>
        <el-form-item label="方法名" required>
          <el-input v-model="form.methodName" placeholder="getUser" />
          <div class="muted">同一方法的所有重载都会被拦截，再按参数匹配筛选。新增类名后需重启被测应用。</div>
        </el-form-item>
        <el-row :gutter="12">
          <el-col :span="10">
            <el-form-item label="参数匹配">
              <el-select v-model="form.argMatchType" style="width: 100%">
                <el-option label="不限制" value="NONE" />
                <el-option label="等于" value="EQUALS" />
                <el-option label="包含" value="CONTAINS" />
                <el-option label="正则" value="REGEX" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="14">
            <el-form-item label="匹配值">
              <el-input v-model="form.argMatchValue" :disabled="form.argMatchType === 'NONE'" placeholder="单个参数比较其字符串值，多参数比较 JSON 数组" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="返回 JSON" required>
          <el-input v-model="form.returnJson" type="textarea" :rows="7" class="mono" />
          <div class="muted">Agent 用 Jackson 转为方法返回类型；返回字符串时必须带双引号，例如 "Hello"。</div>
        </el-form-item>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="优先级">
              <el-input-number v-model="form.priority" :min="-9999" :max="9999" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="启用">
              <el-switch v-model="form.enabled" />
            </el-form-item>
          </el-col>
        </el-row>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>
