// Pure helpers for the「一键迁移」wizard in the environment detail panel (backlog #8 / R10b).
// The backend endpoint (POST /api/environments/{id}/migrate) already refuses production targets and
// self targets; these helpers mirror that gating in the UI so the operator sees the reason before
// pressing anything, and turn the dryRun payload into dialog rows.

const CODE_PATTERN = /^[A-Za-z0-9_-]+$/
const PRODUCTION_CODES = ['prod', 'production']

// Blocking reason for the target code ('' when it may be previewed/executed).
export function migrateTargetError(targetCode, sourceCode) {
  const code = (targetCode || '').trim()
  if (!code) return '填写目标环境编码后点击「预览迁移清单」'
  if (!CODE_PATTERN.test(code)) return '编码只能包含字母、数字、下划线和中划线'
  if (sourceCode && code.toLowerCase() === String(sourceCode).toLowerCase()) {
    return '目标编码不能与当前环境相同'
  }
  if (PRODUCTION_CODES.includes(code.toLowerCase())) {
    return '生产环境不接受规则迁移，请换一个编码'
  }
  return ''
}

// Non-blocking notice: the target already exists, so the preview will list shadow conflicts.
export function migrateTargetNotice(targetCode, existingCodes = []) {
  const code = (targetCode || '').trim().toLowerCase()
  if (!code) return ''
  return (existingCodes || []).some((c) => String(c).toLowerCase() === code)
    ? '该编码已存在：预览会列出与目标环境现有规则的遮蔽冲突'
    : ''
}

// Turns the dryRun payload into three dialog sections: what moves, what stays, what conflicts.
export function previewSections(preview) {
  if (!preview) return { move: [], keep: [], conflicts: [] }
  const move = []
  if (Number(preview.migratedHttp) > 0) {
    move.push({ kind: 'HTTP', text: `手工 HTTP 规则 ${preview.migratedHttp} 条：改挂到目标环境，启停与配置不变` })
  }
  if (Number(preview.migratedMethod) > 0) {
    move.push({ kind: 'METHOD', text: `手工方法规则 ${preview.migratedMethod} 条：改挂到目标环境，启停与配置不变` })
  }
  const excluded = preview.excluded || {}
  const keep = []
  if (Number(excluded.annotationMethodRules) > 0) {
    keep.push({ kind: 'ANNOTATION', text: `注解规则 ${excluded.annotationMethodRules} 条留在原环境（跟随探针自身的绑定环境）` })
  }
  if (Number(excluded.mqRules) > 0) {
    keep.push({ kind: 'MQ', text: `MQ 规则 ${excluded.mqRules} 条留在原环境（Topic 是项目级容器）` })
  }
  if (Number(excluded.cacheEntries) > 0) {
    keep.push({ kind: 'CACHE', text: `缓存值 ${excluded.cacheEntries} 项留在原环境（按环境隔离，不随迁移改变）` })
  }
  const conflicts = (preview.conflicts || []).map((row) => ({
    kind: row.type,
    text: `${row.name}（${row.target}）`,
    note: row.note || '目标环境已有同接口规则，迁移后按优先级共存，注意遮蔽'
  }))
  return { move, keep, conflicts }
}

// Gate for the「执行迁移」button: needs a fresh preview that actually has something to move, a
// valid non-production target, and never a self target. `previewed` records which source/target the
// preview was taken for, so editing the code after previewing invalidates the button until re-preview.
export function canRunMigrate({ targetCode, sourceCode, preview, previewed, submitting }) {
  if (submitting) return { ok: false, reason: '正在提交，请稍候' }
  if (!preview || !previewed) return { ok: false, reason: '先预览迁移清单' }
  if (previewed.sourceCode !== sourceCode || previewed.targetCode !== (targetCode || '').trim()) {
    return { ok: false, reason: '目标编码已改动，请重新预览后再执行' }
  }
  const error = migrateTargetError(targetCode, sourceCode)
  if (error) return { ok: false, reason: error }
  if (Number(preview.migratedTotal) === 0) {
    return { ok: false, reason: '当前环境没有可迁移的手工规则' }
  }
  return { ok: true, reason: '' }
}

// One-line confirmation text shown before the move. Rules are never deleted here — only the
// environment ownership switches, and it can be moved back from the new environment.
export function migrateConfirmText(source, preview) {
  const sections = previewSections(preview)
  const kept = sections.keep.map((row) => row.text)
  return `把环境「${source.name} (${source.code})」的 ${preview.migratedTotal} 条手工规则迁往「${preview.targetCode}` +
    `${preview.targetExists ? '' : '（将新建）'}` +
    `」？${kept.length ? `以下规则留在原环境：${kept.join('；')}。` : ''}` +
    '规则本身不删除、不改配置，只切换所属环境；之后可在新环境同样地迁回。'
}
