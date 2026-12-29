/**
 * 日志重放的前端纯逻辑：入口文案、结果行的可读化、批次统计。
 * 后端 POST /logs/replay 已返回 reason/advice，这里只补「一眼看懂」的标题与排序，
 * 保证弹窗与单测共享同一套映射。
 */

export const REPLAYABLE_TYPES = ['HTTP', 'MQ', 'METHOD']

/** 每种类型的按钮文案都直接说明会发生什么，避免用户猜「重放」是哪种副作用。 */
export const REPLAY_ACTION_LABEL = {
  HTTP: '一键重放',
  MQ: '重新发布',
  METHOD: '重新推演',
  // CACHE 的 get 记录可以按当前缓存重读一次；写记录没有可重放语义，按钮直述点开后的内容。
  CACHE: '为何不能重放'
}

/** CACHE 按钮文案要看目标：get 行是真的能「重放读取」，写行只是打开解释。 */
export function replayActionLabel(type, target) {
  const key = String(type || '').toUpperCase()
  if (key === 'CACHE' && /^get\s+\S/i.test(String(target || ''))) return '重放读取'
  return REPLAY_ACTION_LABEL[key] || '重放'
}

export const REPLAY_KIND_LABEL = {
  HTTP: 'HTTP 实时重放',
  MQ: 'MQ 重新发布',
  METHOD: '方法规则推演'
}

/** reasonCode → 一眼可读的标题（后端 reason/advice 继续作为详情展示）。 */
export const REPLAY_REASON_TITLE = {
  NO_PATH: '这条日志没有记录请求路径',
  NO_ENVIRONMENT: '这条日志没有关联环境',
  NO_TOPIC: '找不到原来的 MQ 主题',
  NO_CONTENT: '这条记录没有留存消息体',
  NO_SIGNATURE: '这条记录没有类名/方法名',
  TYPE_NOT_SUPPORTED: '这个类型没有可独立触发的入口',
  MQ_BLOCKED: 'MQ 重新发布被拒绝',
  METHOD_EVAL_FAILED: '方法规则推演失败',
  LOG_NOT_VISIBLE: '日志不存在或无权查看',
  CACHE_WRITE_NOT_REPLAYABLE: '缓存写操作不重放，看现状去工作台',
  CACHE_UNKNOWN_TARGET: '这条缓存记录的操作目标无法识别',
  CACHE_PRODUCTION: '生产环境缓存 Mock 恒为未命中',
  CACHE_REPLAY_FAILED: '缓存读取重放失败'
}

function line(label, value) {
  return { label, value: value === null || value === undefined || value === '' ? '-' : String(value) }
}

/**
 * 把后端返回的单行结果整理成弹窗可直接渲染的形状：
 * { outcome, tone, title, lines[], links[] }，links 由页面注入路由动作。
 */
export function describeReplayRow(row) {
  const lines = []
  if (!row || row.replayable !== true) {
    lines.push(line('原因', row?.reason))
    lines.push(line('怎么办', row?.advice))
    if (String(row?.reasonCode || '').startsWith('CACHE') && row?.key) {
      lines.push(line('key', row.key))
      if (row.currentExists === true) {
        lines.push(line('缓存当前状态', `有值：${row.currentValuePreview || ''}（到期 ${row.currentExpireAt || '-'}）`))
      } else if (row.currentExists === false) {
        lines.push(line('缓存当前状态', '当前没有值（重放不会把它种回来）'))
      }
    }
    return {
      outcome: 'refused',
      tone: 'warning',
      title: REPLAY_REASON_TITLE[row?.reasonCode] || '这条记录无法重放',
      lines,
      cacheKey: String(row?.reasonCode || '').startsWith('CACHE') && row?.key ? row.key : null
    }
  }
  const kind = String(row.kind || row.type || '').toUpperCase()
  if (kind === 'HTTP') {
    if (row.failed) {
      return {
        outcome: 'transport',
        tone: 'warning',
        title: '重放已发出，但没拿到完整响应',
        lines: [
          line('HTTP 状态', row.status),
          line('Trace ID', row.traceId),
          line('说明', row.note || '网络层未收到完整响应；若规则配置了超时/断连，这就是预期效果')
        ]
      }
    }
    const fault = Boolean(row.note && row.note.includes('故障注入'))
    if (row.matched) {
      lines.push(line('命中规则', row.ruleId ? `#${row.ruleId}` : '（响应头未带规则 ID）'))
    }
    lines.push(line('HTTP 状态', row.status))
    lines.push(line('响应摘要', row.bodyPreview))
    if (row.skippedMaskedHeaders > 0) {
      lines.push(line('跳过脱敏请求头', `${row.skippedMaskedHeaders} 个（*** 值不会重放，避免伪造密钥）`))
    }
    if (row.note) lines.push(line('说明', row.note))
    return {
      outcome: row.matched ? 'hit' : 'miss',
      tone: row.matched ? 'success' : 'info',
      title: row.matched
        ? fault ? '命中规则并触发故障注入（响应体截断是预期效果）' : '命中规则，走的是真实调用链'
        : '走完了调用链，但没有命中规则',
      lines,
      traceId: row.traceId || null
    }
  }
  if (kind === 'MQ') {
    const replyCount = Array.isArray(row.replies) ? row.replies.length : 0
    lines.push(line('主题', row.topicName || row.topicId))
    lines.push(line('新消息 ID', row.producedMessageId))
    lines.push(line('回复消息', replyCount ? row.replies.map((r) => r.content || r.messageId).join(' / ') : '无'))
    if (row.matchedRuleName) lines.push(line('命中规则', row.matchedRuleName))
    if (row.note) lines.push(line('说明', row.note))
    return {
      outcome: row.matched ? 'hit' : 'miss',
      tone: row.matched ? 'success' : 'info',
      title: row.matched ? `已重新发布，命中规则「${row.matchedRuleName || row.matchedRuleId}」` : '已重新发布，但没有规则命中这条消息',
      lines,
      topicId: row.topicId || null
    }
  }
  if (kind === 'METHOD') {
    lines.push(line('类名 / 方法', `${row.className}#${row.methodName}`))
    if (row.wouldMatch) {
      lines.push(line('将命中规则', `#${row.matchedRuleId}${row.matchedRuleName ? ` ${row.matchedRuleName}` : ''}`))
      lines.push(line('返回内容', row.returnJson))
    } else {
      lines.push(line('推演结果', `不会命中（${row.missReason || 'NO_MATCH_NOW'}）`))
      if (row.hint) lines.push(line('提示', row.hint))
    }
    lines.push(line('候选规则数', row.totalCandidates))
    if (row.note) lines.push(line('说明', row.note))
    return {
      outcome: row.wouldMatch ? 'dry-hit' : 'dry-miss',
      tone: row.wouldMatch ? 'success' : 'info',
      title: row.wouldMatch ? '按当前规则推演：会命中（不产生新日志）' : '按当前规则推演：暂不命中（不产生新日志）',
      lines,
      candidates: Array.isArray(row.candidates) ? row.candidates : []
    }
  }
  if (kind === 'CACHE') {
    lines.push(line('key', row.key))
    lines.push(line('原始记录 → 现在', `${row.originalResult || '-'} → ${row.hit ? 'HIT' : row.missReason || 'MISS'}`))
    if (row.hit) lines.push(line('当前值', row.valuePreview))
    if (row.expireAt) lines.push(line('到期时间', row.expireAt))
    if (row.note) lines.push(line('说明', row.note))
    const missTitle = row.missReason === 'EXPIRED'
      ? '重读后未命中：键已过期（TTL 效果看这里）'
      : '重读后未命中：该 key 当前没有值'
    return {
      outcome: row.hit ? 'hit' : 'miss',
      tone: row.hit ? 'success' : 'info',
      title: row.hit ? '已按当前缓存重读：这个 key 命中' : missTitle,
      lines,
      cacheKey: row.key || null
    }
  }
  return { outcome: 'other', tone: 'info', title: '重放完成', lines: [line('结果', JSON.stringify(row))] }
}

/** 批量结果统计：已执行 / 被拒绝 / 已执行但传输不完整。 */
export function summarizeReplayResults(results) {
  const rows = Array.isArray(results) ? results : []
  let replayed = 0
  let refused = 0
  let incomplete = 0
  for (const row of rows) {
    if (row.replayable === true) {
      replayed += 1
      if (row.kind === 'HTTP' && row.failed) incomplete += 1
    } else {
      refused += 1
    }
  }
  return { total: rows.length, replayed, refused, incomplete }
}

/** 列表行是否值得展示重放入口（CACHE 等类型仍可选，但入口放在详情里说明原因）。 */
export function hasReplayEntry(row) {
  return REPLAYABLE_TYPES.includes(String(row?.type || '').toUpperCase())
}
