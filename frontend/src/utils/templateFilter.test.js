import assert from 'node:assert/strict'
import { test } from 'vitest'
import { filterChangeHidesEditing, templateMatchesFilter } from './templateFilter.js'

const template = {
  id: 4,
  name: '订单查询',
  resourceType: 'HTTP',
  payload: '{"path":"/orders/{id}"}'
}

test('templateMatchesFilter requires the active type and a case-insensitive keyword', () => {
  assert.equal(templateMatchesFilter(template, 'HTTP', ''), true)
  assert.equal(templateMatchesFilter(template, 'HTTP', '  '), true)
  assert.equal(templateMatchesFilter(template, 'METHOD', ''), false)
  assert.equal(templateMatchesFilter(template, 'HTTP', '订单'), true)
  assert.equal(templateMatchesFilter(template, 'HTTP', 'ORDERS'), true)
  assert.equal(templateMatchesFilter(template, 'HTTP', 'zzzz-no-such-template'), false)
  assert.equal(templateMatchesFilter(null, 'HTTP', ''), false)
})

test('filterChangeHidesEditing only flags a dirty draft excluded by the next filter', () => {
  assert.equal(filterChangeHidesEditing({
    editing: template,
    dirty: true,
    nextType: 'HTTP',
    nextKeyword: '订单'
  }), false)
  assert.equal(filterChangeHidesEditing({
    editing: template,
    dirty: true,
    nextType: 'HTTP',
    nextKeyword: 'zzzz-no-such-template'
  }), true)
  assert.equal(filterChangeHidesEditing({
    editing: template,
    dirty: true,
    nextType: 'METHOD',
    nextKeyword: ''
  }), true)
  assert.equal(filterChangeHidesEditing({
    editing: template,
    dirty: false,
    nextType: 'METHOD',
    nextKeyword: ''
  }), false)
  assert.equal(filterChangeHidesEditing({
    editing: null,
    dirty: true,
    nextType: 'METHOD',
    nextKeyword: ''
  }), false)
})
