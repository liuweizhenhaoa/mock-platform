import { installMockClient } from 'mock-frontend-sdk';
// 与插件代理读同一份 mock.config.json；构建时由插件展开成静态配置或空配置。
import mockConfig from 'virtual:mock-platform/config';

// 必须在第一个业务请求之前、且只调一次。
const handle = installMockClient(mockConfig);
// 方便在控制台里查：window.__mockHandle.getStatus()
window.__mockHandle = handle;

const statusEl = document.getElementById('status');
const mockedEl = document.getElementById('mocked');
const realEl = document.getElementById('real');

// 直接铺开 getStatus() 的全部字段：不写死字段名，SDK 以后加观测项这里也看得到
// （也让「产物里没有 SDK  internals」这条门禁保持可读）。
function render() {
  const status = handle.getStatus();
  statusEl.textContent = Object.entries(status)
    .filter(([, value]) => value !== undefined)
    .map(([key, value]) =>
      `${key.padEnd(19)} ${typeof value === 'object' && value !== null ? JSON.stringify(value) : value}`)
    .join('\n');
}

async function call(target, url, method = 'GET') {
  const out = document.getElementById(target);
  out.textContent = `… ${method} ${url}`;
  try {
    const response = await fetch(url, {
      method,
      headers: method === 'GET' ? {} : { 'Content-Type': 'application/json' },
      body: method === 'GET' ? undefined : JSON.stringify({ orderNo: 'EXAMPLE-1', amount: 100 })
    });
    const text = await response.text();
    const result = response.headers.get('X-Mock-Result');
    out.textContent = [
      `HTTP ${response.status}${result ? `  X-Mock-Result=${result}` : '  （真实后端，无 mock 标记）'}`,
      response.headers.get('X-Mock-Rule-Id') ? `rule=${response.headers.get('X-Mock-Rule-Id')}` : '',
      text
    ].filter(Boolean).join('\n');
  } catch (error) {
    out.textContent = `请求失败：${error.message}\n（真实后端没起？另开一个终端跑 npm run backend）`;
  }
  render();
}

document.querySelectorAll('button[data-url]').forEach((button) => {
  button.addEventListener('click', () => {
    void call(button.dataset.target || 'mocked', button.dataset.url, button.dataset.method || 'GET');
  });
});
document.getElementById('refresh').addEventListener('click', render);
document.getElementById('env-dev').addEventListener('click', async () => {
  await handle.setEnv('dev');
  render();
});
document.getElementById('env-test').addEventListener('click', async () => {
  await handle.setEnv('test');
  render();
});

const caseEl = document.getElementById('case');
function renderCase() {
  const selection = handle.getCase();
  caseEl.textContent = [
    `本标签页选中的 Case: ${selection.global || '(未指定，走平台默认兜底)'}`,
    `来源: ${selection.source}${selection.source === 'session' ? '（sessionStorage，刷新仍在）' : ''}`,
    `mock.config.json 里的取值: ${JSON.stringify(selection.file)}`,
    `接口级覆盖: ${JSON.stringify(selection.byEndpoint)}`
  ].join('\n');
}

// 切 Case：业务代码不写任何 header，也不发平台 API；选中后下一条命中 paths 的请求自动带标记。
document.querySelectorAll('button[data-case]').forEach((button) => {
  button.addEventListener('click', async () => {
    handle.setCase(button.dataset.case || null);
    renderCase();
    await call('mocked', '/api/users/1');
  });
});

// 首屏等平台答案到齐再放开请求，避免 ready 之前的调用绕过 mock。
render();
renderCase();
void handle.ready.then(() => {
  render();
  void call('mocked', '/api/search?q=mock');
});
