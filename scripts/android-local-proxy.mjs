import http from 'node:http';
import net from 'node:net';
import { URL } from 'node:url';

const TARGET_HOST = process.env.ANDROID_HOST || '192.168.3.45';
const TARGET_PORT = Number(process.env.ANDROID_PORT || 7450);
const LISTEN_PORT = Number(process.env.LISTEN_PORT || 7452);

const server = http.createServer((clientReq, clientRes) => {
  const upstreamReq = http.request(
    {
      hostname: TARGET_HOST,
      port: TARGET_PORT,
      method: clientReq.method,
      path: clientReq.url,
      headers: { ...clientReq.headers, host: `${TARGET_HOST}:${TARGET_PORT}` },
    },
    (upstreamRes) => {
      const headers = { ...upstreamRes.headers };
      const ct = String(headers['content-type'] || '').toLowerCase();
      const pathname = new URL(clientReq.url || '/', 'http://127.0.0.1').pathname;

      // Patch viewer HTML on the fly so a rejected token clears sessionStorage and re-prompts cleanly.
      if ((pathname === '/' || pathname === '/index.html') && ct.includes('text/html')) {
        const chunks = [];
        upstreamRes.on('data', (c) => chunks.push(c));
        upstreamRes.on('end', () => {
          let html = Buffer.concat(chunks).toString('utf8');
          const oldClose = `    ws.onclose = () => {
      setStatus('连接已断开，2 秒后重连…', 'err');
      waitedKeyframe = false;
      setTimeout(() => {
        if (!ws || ws.readyState === WebSocket.CLOSED) connect();
      }, 2000);
    };`;
          const newClose = `    let opened = false;
    const origOpen = ws.onopen;
    ws.onopen = () => { opened = true; origOpen(); };
    ws.onclose = () => {
      waitedKeyframe = false;
      if (!opened) {
        sessionStorage.removeItem('crisp_token');
        token = '';
        setStatus('访问码无效或已变更，请重新输入手机上的 6 位码', 'err');
        authOverlay.style.display = 'flex';
        tokenInput.value = '';
        tokenInput.focus();
        return;
      }
      setStatus('连接已断开，2 秒后重连…', 'err');
      setTimeout(() => {
        if (!ws || ws.readyState === WebSocket.CLOSED) connect();
      }, 2000);
    };`;
          if (html.includes(oldClose)) {
            html = html.replace(oldClose, newClose);
          }
          const body = Buffer.from(html, 'utf8');
          delete headers['content-encoding'];
          delete headers['transfer-encoding'];
          headers['content-length'] = String(body.length);
          headers['cache-control'] = 'no-store';
          clientRes.writeHead(upstreamRes.statusCode || 200, headers);
          clientRes.end(body);
        });
        return;
      }

      clientRes.writeHead(upstreamRes.statusCode || 502, headers);
      upstreamRes.pipe(clientRes);
    },
  );

  upstreamReq.on('error', (err) => {
    if (!clientRes.headersSent) {
      clientRes.writeHead(502, { 'content-type': 'text/plain; charset=utf-8' });
    }
    clientRes.end(`Android proxy error (${TARGET_HOST}:${TARGET_PORT}): ${err.message}\n`);
  });

  clientReq.pipe(upstreamReq);
});

// Transparent raw TCP tunnel for WebSocket Upgrade (/ws)
server.on('upgrade', (req, clientSocket, head) => {
  const upstreamSocket = net.connect(TARGET_PORT, TARGET_HOST, () => {
    upstreamSocket.setNoDelay(true);
    clientSocket.setNoDelay(true);
    const lines = [`${req.method} ${req.url} HTTP/${req.httpVersion}`];
    for (let i = 0; i < req.rawHeaders.length; i += 2) {
      const k = req.rawHeaders[i];
      const v = k.toLowerCase() === 'host' ? `${TARGET_HOST}:${TARGET_PORT}` : req.rawHeaders[i + 1];
      lines.push(`${k}: ${v}`);
    }
    upstreamSocket.write(`${lines.join('\r\n')}\r\n\r\n`);
    if (head && head.length) upstreamSocket.write(head);
    upstreamSocket.pipe(clientSocket);
    clientSocket.pipe(upstreamSocket);
  });

  const cleanup = () => {
    try { clientSocket.destroy(); } catch {}
    try { upstreamSocket.destroy(); } catch {}
  };
  upstreamSocket.on('error', cleanup);
  clientSocket.on('error', cleanup);
});

server.listen(LISTEN_PORT, '127.0.0.1', () => {
  console.log(`CrispDesk Android local proxy listening on http://127.0.0.1:${LISTEN_PORT} -> http://${TARGET_HOST}:${TARGET_PORT}`);
});
