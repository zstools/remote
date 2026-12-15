// z:\ba-noi\karaoke\music-server\index.js
// Lightweight Node.js + yt-dlp server for YouTube karaoke beat search & M4A audio download

'use strict';

const http = require('http');
const { URL } = require('url');
const { spawn } = require('child_process');

const PORT = parseInt(process.env.PORT || '8788', 10);

function runYtDlpJson(args) {
  return new Promise((resolve, reject) => {
    const proc = spawn('yt-dlp', args);
    let out = '';
    let err = '';
    proc.stdout.on('data', (d) => (out += d.toString()));
    proc.stderr.on('data', (d) => (err += d.toString()));
    proc.on('close', (code) => {
      if (code !== 0) return reject(new Error(err || `yt-dlp exited ${code}`));
      resolve(out);
    });
  });
}

const server = http.createServer(async (req, res) => {
  res.setHeader('Access-Control-Allow-Origin', '*');
  const parsed = new URL(req.url, `http://localhost:${PORT}`);

  if (parsed.pathname === '/health') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ ok: true }));
    return;
  }

  if (parsed.pathname === '/search') {
    const q = (parsed.searchParams.get('q') || '').trim();
    if (!q) {
      res.writeHead(400, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ error: 'Missing q' }));
      return;
    }
    try {
      const raw = await runYtDlpJson([
        `ytsearch8:${q}`,
        '--flat-playlist',
        '--dump-single-json',
        '--no-warnings'
      ]);
      const data = JSON.parse(raw);
      const items = (data.entries || []).map((e) => ({
        id: e.id,
        title: e.title || '',
        author: e.uploader || e.channel || '',
        durationSec: Math.round(e.duration || 0)
      }));
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ items }));
    } catch (e) {
      res.writeHead(500, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ error: e.message }));
    }
    return;
  }

  if (parsed.pathname === '/audio') {
    const id = (parsed.searchParams.get('id') || '').trim();
    const rawUrl = (parsed.searchParams.get('url') || '').trim();
    const target = rawUrl || (id ? `https://www.youtube.com/watch?v=${id}` : '');
    if (!target) {
      res.writeHead(400, { 'Content-Type': 'text/plain' });
      res.end('Missing id or url');
      return;
    }

    res.writeHead(200, {
      'Content-Type': 'audio/mp4',
      'Content-Disposition': 'attachment; filename="beat.m4a"'
    });

    const proc = spawn('yt-dlp', [
      '-f', 'bestaudio[ext=m4a]/bestaudio',
      '-o', '-',
      '--no-playlist',
      '--no-warnings',
      target
    ]);

    proc.stdout.pipe(res);
    proc.stderr.on('data', () => {});
    req.on('close', () => {
      try { proc.kill(); } catch {}
    });
    return;
  }

  res.writeHead(200, { 'Content-Type': 'text/plain' });
  res.end('Karaoke Cua Ba Music Server');
});

server.listen(PORT, '0.0.0.0', () => {
  console.log(`[music-server] listening on 0.0.0.0:${PORT}`);
});
