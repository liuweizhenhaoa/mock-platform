import { describe, expect, it } from 'vitest'
import {
  buildItems,
  CONDITION_OPS,
  EXTRACT_PATH_RE,
  conditionCount,
  conditionOpNeedsValue,
  conditionText,
  extractCount,
  extractsToRows,
  itemsFromPicks,
  memberHealth,
  memberHealthText,
  orchestrationFromScenario,
  orchestrationPayload,
  orchestrationSummary,
  pickCount,
  rowsToExtracts,
  rowsToVars,
  scenarioMemberKey,
  selectionFromItems,
  validateWhenRow,
  varsToRows,
  whenToRow
} from './scenarios.js'

const endpoints = [
  {
    key: 'GET /api/order',
    cases: [
      { id: 11, name: 'ok', switchable: true },
      { id: 12, name: 'fail', switchable: true }
    ]
  },
  {
    key: 'POST /api/login',
    cases: [
      { id: 21, name: null, switchable: false },
      { id: 22, name: 'guest', switchable: true }
    ]
  },
  {
    key: 'GET /api/sc',
    cases: [{ id: 31, name: 'fast', switchable: true }]
  }
]

describe('selectionFromItems', () => {
  it('把仍然存在的成员回填成每接口一个勾选', () => {
    const items = [
      { ruleId: 12, caseName: 'fail', method: 'GET', path: '/api/order', enabled: true, expired: false },
      { ruleId: 22, caseName: 'guest', method: 'POST', path: '/api/login', enabled: true, expired: false }
    ]
    expect(selectionFromItems(items, endpoints)).toEqual({
      picks: { 'GET /api/order': 12, 'POST /api/login': 22 },
      detached: []
    })
  })

  it('删除、不可切换或改名后的成员归入 detached，不污染勾选', () => {
    const items = [
      { ruleId: 99, caseName: 'gone' },
      { ruleId: 21, caseName: 'fallback' },
      { ruleId: 11, caseName: 'renamed-case' }
    ]
    const { picks, detached } = selectionFromItems(items, endpoints)
    expect(picks).toEqual({})
    expect(detached.map((d) => d.ruleId)).toEqual([99, 21, 11])
  })

  it('缺 caseName 的历史快照只要 ruleId 仍可切换就回填', () => {
    const { picks, detached } = selectionFromItems([{ ruleId: 31 }], endpoints)
    expect(picks).toEqual({ 'GET /api/sc': 31 })
    expect(detached).toHaveLength(0)
  })
})

describe('itemsFromPicks / pickCount', () => {
  it('勾选表转保存载荷，跳过未选接口', () => {
    expect(itemsFromPicks({ 'GET /api/order': 12, 'POST /api/login': null, 'GET /api/sc': '' }))
      .toEqual([{ ruleId: 12 }])
    expect(pickCount({ 'GET /api/order': 12, 'POST /api/login': null })).toBe(1)
    expect(itemsFromPicks(null)).toEqual([])
  })
})

describe('memberHealth / memberHealthText', () => {
  it('停用与过期分别计数，过期不再重复算停用', () => {
    const health = memberHealth([
      { enabled: true, expired: false },
      { enabled: false, expired: false },
      { enabled: false, expired: true }
    ], 1)
    expect(health).toEqual({ total: 3, disabled: 1, expired: 1, detached: 1 })
    expect(memberHealthText(health)).toBe('1 个已停用 · 1 个已过期 · 1 个已失效')
  })

  it('全正常时不输出告警文案', () => {
    expect(memberHealthText(memberHealth([{ enabled: true, expired: false }]))).toBe('')
  })
})

describe('scenarioMemberKey', () => {
  it('与 endpointCases 的接口键保持同构', () => {
    expect(scenarioMemberKey({ method: 'get', path: ' /api/a ' })).toBe('GET /api/a')
    expect(scenarioMemberKey({ path: '/api/b' })).toBe('GET /api/b')
  })
})

describe('varsToRows / rowsToVars（场景变量，R22）', () => {
  it('对象与编辑行可往返，空对象得到空行', () => {
    const rows = varsToRows({ orderId: 'O-1', tenant: 't1' })
    expect(rows).toEqual([{ name: 'orderId', value: 'O-1' }, { name: 'tenant', value: 't1' }])
    expect(varsToRows(null)).toEqual([])
    expect(rowsToVars(rows).vars).toEqual({ orderId: 'O-1', tenant: 't1' })
  })

  it('全空行忽略，值缺省为空串', () => {
    const result = rowsToVars([{ name: '', value: '' }, { name: 'a', value: null }])
    expect(result.error).toBe('')
    expect(result.vars).toEqual({ a: '' })
  })

  it('非法名/重名/有值无名都带中文错误返回', () => {
    expect(rowsToVars([{ name: '9bad name', value: 'x' }]).error).toContain('不合法')
    expect(rowsToVars([{ name: 'a', value: '1' }, { name: ' a ', value: '2' }]).error).toContain('重复')
    expect(rowsToVars([{ name: '', value: 'x' }]).error).toContain('填写名称')
    expect(rowsToVars([{ name: 'a', value: 'x'.repeat(2049) }]).error).toContain('2048')
  })

  it('超过 50 个变量被拒', () => {
    const rows = Array.from({ length: 51 }, (_, i) => ({ name: `v${i}`, value: 'x' }))
    expect(rowsToVars(rows).error).toContain('50')
  })
})

describe('响应字段抽取（R23）', () => {
  it('EXTRACT_PATH_RE 与后端 JsonPathLite 同口径', () => {
    expect(EXTRACT_PATH_RE.test('data.order.id')).toBe(true)
    expect(EXTRACT_PATH_RE.test('items[0].sku')).toBe(true)
    expect(EXTRACT_PATH_RE.test('a[12][3].b')).toBe(true)
    expect(EXTRACT_PATH_RE.test('data[*].id')).toBe(false)
    expect(EXTRACT_PATH_RE.test('a[-1]')).toBe(false)
    expect(EXTRACT_PATH_RE.test('9bad')).toBe(false)
    expect(EXTRACT_PATH_RE.test('')).toBe(false)
  })

  it('extractsToRows / rowsToExtracts 可往返，空行容忍', () => {
    const rows = extractsToRows([{ var: 'orderId', from: 'data.orderId' }])
    expect(rows).toEqual([{ var: 'orderId', from: 'data.orderId' }])
    expect(extractsToRows(null)).toEqual([])
    const result = rowsToExtracts([...rows, { var: '', from: '' }])
    expect(result.error).toBe('')
    expect(result.extract).toEqual([{ var: 'orderId', from: 'data.orderId' }])
  })

  it('非法路径/非法变量名/重名/超限都返回中文错误', () => {
    expect(rowsToExtracts([{ var: 'v', from: 'data..x' }]).error).toContain('抽取路径')
    expect(rowsToExtracts([{ var: '9bad!', from: 'a.b' }]).error).toContain('变量名')
    expect(rowsToExtracts([{ var: 'v', from: 'a' }, { var: ' v ', from: 'b' }]).error).toContain('重复')
    expect(rowsToExtracts([{ var: '', from: 'a' }]).error).toContain('目标变量名')
    const many = Array.from({ length: 11 }, (_, i) => ({ var: `v${i}`, from: `a${i}` }))
    expect(rowsToExtracts(many).error).toContain('10')
  })

  it('buildItems 把抽取按 ruleId 挂到成员上', () => {
    const { items, error } = buildItems(
      { 'GET /api/order': 12, 'GET /api/sc': 31 },
      { 12: [{ var: 'orderId', from: 'data.orderId' }] }
    )
    expect(error).toBe('')
    expect(items).toEqual([
      { ruleId: 12, extract: [{ var: 'orderId', from: 'data.orderId' }] },
      { ruleId: 31 }
    ])
  })

  it('buildItems 传播成员校验错误并限制全场景总量 50', () => {
    expect(buildItems({ 'GET /api/order': 12 }, { 12: [{ var: 'v', from: 'bad path' }] }).error)
      .toContain('抽取路径')
    const byRule = {}
    const picks = {}
    for (let m = 0; m < 6; m++) {
      picks[`GET /api/e${m}`] = 100 + m
      byRule[100 + m] = Array.from({ length: 10 }, (_, i) => ({ var: `v${m}_${i}`, from: 'a.b' }))
    }
    expect(buildItems(picks, byRule).error).toContain('50')
  })

  it('itemsFromPicks 旧形态不变（无抽取时只有 ruleId）', () => {
    expect(itemsFromPicks({ 'GET /api/order': 12, 'POST /api/login': null })).toEqual([{ ruleId: 12 }])
  })

  it('extractCount 汇总场景各成员的抽取条数', () => {
    expect(extractCount([
      { extract: [{ var: 'a', from: 'x' }, { var: 'b', from: 'y' }] },
      { extract: [] },
      {}
    ])).toBe(2)
    expect(extractCount(null)).toBe(0)
  })
})

describe('步骤编排与成员条件（R26）', () => {
  it('buildItems 按 order 排列成员顺序，未列入的已选接口补在末尾', () => {
    const picks = { 'GET /a': 1, 'POST /b': 2, 'GET /c': 3, 'GET /off': null }
    const { items, error } = buildItems(picks, {}, {}, ['GET /c', 'GET /a', 'POST /b'])
    expect(error).toBe('')
    expect(items).toEqual([{ ruleId: 3 }, { ruleId: 1 }, { ruleId: 2 }])
    const partial = buildItems(picks, {}, {}, ['POST /b'])
    expect(partial.items.map((i) => i.ruleId)).toEqual([2, 1, 3])
  })

  it('buildItems 把 when 按 ruleId 挂到成员上，并传染条件校验错误', () => {
    const { items, error } = buildItems(
      { 'GET /a': 1, 'GET /b': 2 },
      {},
      { 1: { var: 'tier', op: 'equals', value: 'gold' }, 2: { var: 'orderId', op: 'exists', value: 'ignored' } },
      ['GET /a', 'GET /b']
    )
    expect(error).toBe('')
    expect(items[0]).toEqual({ ruleId: 1, when: { var: 'tier', op: 'equals', value: 'gold' } })
    expect(items[1]).toEqual({ ruleId: 2, when: { var: 'orderId', op: 'exists' } })
    expect(buildItems({ 'GET /a': 1 }, {}, { 1: { var: '9bad', op: 'exists' } }).error).toContain('条件变量名')
  })

  it('validateWhenRow：空行视作无条件，其余按后端口径校验', () => {
    expect(validateWhenRow(undefined)).toEqual({ when: null, error: '' })
    expect(validateWhenRow({ var: '', op: 'equals', value: '' })).toEqual({ when: null, error: '' })
    expect(validateWhenRow({ var: 'tier', op: '', value: '' }).when).toEqual({ var: 'tier', op: 'equals', value: '' })
    expect(validateWhenRow({ var: 'tier', op: 'equals' }).when).toEqual({ var: 'tier', op: 'equals', value: '' })
    expect(validateWhenRow({ var: 'tier', op: 'notEquals', value: 'vip' }).when)
      .toEqual({ var: 'tier', op: 'notEquals', value: 'vip' })
    expect(validateWhenRow({ var: 'tier', op: 'exists', value: 'x' }).when)
      .toEqual({ var: 'tier', op: 'exists' })
    expect(validateWhenRow({ var: '', op: 'exists' }).error).toContain('变量名')
    expect(validateWhenRow({ var: 'tier', op: 'like', value: 'x' }).error).toContain('算子')
    expect(validateWhenRow({ var: 'tier', op: 'equals', value: 'x'.repeat(2049) }).error).toContain('2048')
  })

  it('whenToRow / conditionText / conditionCount / CONDITION_OPS 文案', () => {
    expect(whenToRow(null)).toEqual({ var: '', op: 'equals', value: '' })
    expect(whenToRow({ var: 'tier', op: 'exists' })).toEqual({ var: 'tier', op: 'exists', value: '' })
    expect(conditionText({ var: 'tier', op: 'equals', value: 'gold' })).toBe('tier 等于 gold')
    expect(conditionText({ var: 'orderId', op: 'notExists' })).toBe('orderId 不存在')
    expect(conditionCount([{ when: { var: 'a', op: 'exists' } }, {}, { when: null }])).toBe(1)
    expect(CONDITION_OPS.map((o) => o.value)).toEqual(['equals', 'notEquals', 'exists', 'notExists'])
    expect(conditionOpNeedsValue('equals')).toBe(true)
    expect(conditionOpNeedsValue('exists')).toBe(false)
  })

  it('orchestrationFromScenario / orchestrationPayload / orchestrationSummary', () => {
    expect(orchestrationFromScenario({})).toEqual({ mode: 'free', loop: false })
    expect(orchestrationFromScenario({ orchestration: { mode: 'ordered', loop: true } }))
      .toEqual({ mode: 'ordered', loop: true })
    expect(orchestrationFromScenario({ orchestration: { mode: 'ordered', loop: false } }))
      .toEqual({ mode: 'ordered', loop: false })
    expect(orchestrationPayload('free', false)).toEqual({ orchestration: null, error: '' })
    expect(orchestrationPayload('free', true).error).toContain('循环')
    expect(orchestrationPayload('weird', false).error).toContain('不支持')
    expect(orchestrationPayload('ordered', true))
      .toEqual({ orchestration: { mode: 'ordered', loop: true }, error: '' })
    expect(orchestrationPayload('ordered', false))
      .toEqual({ orchestration: { mode: 'ordered', loop: false }, error: '' })
    expect(orchestrationSummary({ orchestration: { mode: 'ordered', loop: true } })).toBe('顺序编排 · 循环')
    expect(orchestrationSummary({ orchestration: { mode: 'ordered', loop: false } })).toBe('顺序编排')
    expect(orchestrationSummary({ orchestration: { mode: 'free', loop: false } })).toBe('')
    expect(orchestrationSummary({})).toBe('')
  })
})
