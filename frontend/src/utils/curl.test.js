import assert from 'node:assert/strict'
import { test } from 'vitest'
import { parseCurl } from './curl.js'

test('parses URL, query, headers and explicit method', () => {
  const result = parseCurl(
    `curl 'https://api.example.com/users/1?active=true&tag=a%20b' \
      -H 'Accept: application/json' \
      -H 'X-Trace: abc' \
      -X GET`
  )
  assert.equal(result.method, 'GET')
  assert.equal(result.path, '/users/1')
  assert.deepEqual(result.query, [['active', 'true'], ['tag', 'a b']])
  assert.deepEqual(result.headers, [
    ['Accept', 'application/json'],
    ['X-Trace', 'abc']
  ])
  assert.equal(result.body, '')
})

test('parses POST JSON body and keeps headers', () => {
  const result = parseCurl(`curl -X POST http://localhost:8081/api/users \\
    -H 'Content-Type: application/json' \\
    -d '{"name":"Alice","age":18}'`)
  assert.equal(result.method, 'POST')
  assert.equal(result.path, '/api/users')
  assert.equal(result.body, '{"name":"Alice","age":18}')
})

test('defaults to POST when data is present and joins repeated -d', () => {
  const result = parseCurl(`curl https://example.com/login -d 'user=a' -d 'pass=b'`)
  assert.equal(result.method, 'POST')
  assert.equal(result.body, 'user=a&pass=b')
})

test('supports --url, --data-raw and --header=value', () => {
  const result = parseCurl(`curl --url https://example.com/a --request PATCH --header='X-A: 1' --data-raw 'raw'`)
  assert.equal(result.method, 'PATCH')
  assert.equal(result.path, '/a')
  assert.deepEqual(result.headers, [['X-A', '1']])
  assert.equal(result.body, 'raw')
})

test('-G moves data into the query string', () => {
  const result = parseCurl(`curl -G 'https://example.com/search?page=1' -d 'q=hello'`)
  assert.equal(result.method, 'GET')
  assert.equal(result.body, '')
  assert.deepEqual(result.query, [['page', '1'], ['q', 'hello']])
})

test('accepts a path-only URL and decodes duplicates', () => {
  const result = parseCurl(`curl '/api/items?tag=a&tag=b' -H 'X-B: 2'`)
  assert.equal(result.path, '/api/items')
  assert.deepEqual(result.query, [['tag', 'a'], ['tag', 'b']])
})

test('rejects file upload flags instead of guessing', () => {
  assert.throws(() => parseCurl(`curl https://example.com -F 'file=@a.png'`), /暂不支持/)
  assert.throws(() => parseCurl(`curl https://example.com -T a.png`), /暂不支持/)
})

test('rejects shell variables and multiple commands', () => {
  assert.throws(() => parseCurl(`curl https://example.com -H "Authorization: Bearer $TOKEN"`), /shell 变量/)
  assert.throws(() => parseCurl(`curl https://example.com\ncurl https://example.org`), /一次只能解析一条/)
})

test('rejects unclosed quotes and multiple URLs', () => {
  assert.throws(() => parseCurl(`curl 'https://example.com`), /引号没有闭合/)
  assert.throws(() => parseCurl(`curl https://example.com https://example.org`), /一次只能解析一个 URL/)
})

test('rejects non-http schemes, missing curl and missing URL', () => {
  assert.throws(() => parseCurl(`curl ftp://example.com/file`), /只支持/)
  assert.throws(() => parseCurl(`wget https://example.com`), /以 curl 开头/)
  assert.throws(() => parseCurl(`curl -s -H 'A: b'`), /没有找到 URL/)
})

test('rejects unparseable headers and unknown options', () => {
  assert.throws(() => parseCurl(`curl https://example.com -H 'broken-header'`), /请求头/)
  assert.throws(() => parseCurl(`curl https://example.com --unknown-flag`), /暂不支持 curl 选项/)
})
