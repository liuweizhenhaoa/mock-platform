// 示例用的「真实后端」：只用来证明未被 mock 的请求确实回到你自己的服务。
// npm run backend  （默认 127.0.0.1:5398）
import { createServer } from 'node:http';

const port = Number(process.env.EXAMPLE_BACKEND_PORT || 5398);

const server = createServer((req, res) => {
  const url = new URL(req.url, `http://${req.headers.host}`);
  const payload = {
    source: 'real-backend',
    method: req.method,
    path: url.pathname,
    query: Object.fromEntries(url.searchParams),
    note: '这个响应来自业务真实后端；被 mock 命中的请求不会走到这里'
  };
  res.writeHead(200, {
    'Content-Type': 'application/json; charset=utf-8',
    'X-Real-Backend': '1'
  });
  res.end(JSON.stringify(payload, null, 2));
});

server.listen(port, '127.0.0.1', () => {
  console.log(`[example-backend] http://127.0.0.1:${port}`);
});
