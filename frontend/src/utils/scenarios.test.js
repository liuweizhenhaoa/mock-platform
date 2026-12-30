import { describe, expect, it } from 'vitest'
import {
  itemsFromPicks,
  memberHealth,
  memberHealthText,
  pickCount,
  scenarioMemberKey,
  selectionFromItems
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
