import express from 'express';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { config } from './config.js';
import { api } from './api.js';
import { IMPORT_LIMIT_MB, importRouter } from './import/routes.js';
import { buildLoginUrl, handleCallback, NotAuthenticatedError } from './spotify/auth.js';
import { SpotifyError } from './spotify/client.js';
import { runSync, startScheduler } from './spotify/sync.js';

const here = path.dirname(fileURLToPath(import.meta.url));
const publicDir = path.join(here, '..', 'public');
const chartJs = path.join(here, '..', 'node_modules', 'chart.js', 'dist', 'chart.umd.js');

const app = express();
app.disable('x-powered-by');

// Cabeçalhos de defesa em profundidade: sem scripts de terceiros, sem iframes, sem vazar Referer.
// (img-src aceita https: porque as capas vêm de CDNs do Spotify com hosts variados.)
app.use((_req, res, next) => {
  res.set({
    'Content-Security-Policy':
      "default-src 'self'; img-src 'self' data: https:; style-src 'self' 'unsafe-inline'; script-src 'self'; " +
      "connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'",
    'X-Content-Type-Options': 'nosniff',
    'Referrer-Policy': 'no-referrer',
  });
  next();
});

// --- Proteção do servidor local -------------------------------------------------
// O app guarda o token do Spotify e cria playlists na sua conta. Qualquer site aberto
// no navegador poderia tentar chamar 127.0.0.1, então:
//  1) só aceitamos Host do próprio app (barra DNS rebinding);
//  2) escritas na API exigem JSON (força preflight CORS, que nunca autorizamos) e,
//     se houver Origin, ele tem de ser o do app.
const allowedHosts = new Set([`127.0.0.1:${config.port}`, `localhost:${config.port}`]);
const allowedOrigins = new Set([...allowedHosts].map((h) => `http://${h}`));

app.use((req, res, next) => {
  if (!allowedHosts.has(req.headers.host ?? '')) return res.status(403).send('Host não permitido.');
  next();
});

app.use('/api', (req, res, next) => {
  if (req.method === 'GET' || req.method === 'HEAD') return next();
  const origin = req.headers.origin;
  if (origin && !allowedOrigins.has(origin)) return res.status(403).json({ error: 'Origem não permitida.' });
  const type = String(req.headers['content-type'] ?? '');
  // Única exceção ao "só JSON": o upload do .zip do Spotify. application/zip também não é um tipo "simples"
  // de CORS, então um site de fora continua precisando de preflight (que nunca autorizamos) para chegar aqui.
  const isZipUpload = req.method === 'POST' && /^\/import\/?$/.test(req.path) && type.startsWith('application/zip');
  if (!type.startsWith('application/json') && !isZipUpload) {
    return res.status(415).json({ error: 'Use Content-Type: application/json.' });
  }
  next();
});

// Antes do parser JSON global: o corpo do upload é o arquivo inteiro, não um JSON pequeno.
app.use('/api/import', importRouter);

app.use(express.json({ limit: '200kb' }));

// --- Login Spotify ------------------------------------------------------------
app.get('/auth/login', (_req, res) => {
  try {
    res.redirect(buildLoginUrl());
  } catch (err) {
    res.status(500).type('html').send(errorPage('Não foi possível iniciar o login', err.message));
  }
});

// O redirect URI cadastrado no dashboard do Spotify aponta para cá.
app.get('/callback', async (req, res) => {
  try {
    await handleCallback({
      code: String(req.query.code ?? ''),
      state: String(req.query.state ?? ''),
      error: req.query.error ? String(req.query.error) : undefined,
    });
    // Primeira coleta em segundo plano: o painel já abre com dados.
    runSync({ force: true }).catch((err) => console.error('[sync inicial]', err.message));
    res.redirect('/');
  } catch (err) {
    res.status(400).type('html').send(errorPage('Falha ao conectar com o Spotify', err.message));
  }
});

// --- API e arquivos estáticos ---------------------------------------------------
app.use('/api', api);
app.get('/vendor/chart.js', (_req, res) => res.sendFile(chartJs));
app.use(express.static(publicDir));

app.use('/api', (_req, res) => res.status(404).json({ error: 'Rota não encontrada.' }));

// Express 5 encaminha rejeições de handlers async para cá.
app.use((err, req, res, _next) => {
  if (err instanceof NotAuthenticatedError) return res.status(401).json({ error: err.message, code: err.code });
  if (err instanceof SpotifyError) {
    console.error(`[spotify] ${err.status} ${err.path}: ${err.message}`);
    return res.status(err.status >= 400 && err.status < 600 ? err.status : 502).json({ error: err.message, code: 'spotify_error' });
  }
  if (err?.name === 'LlmError' || err?.name === 'ImportError') return res.status(err.status).json({ error: err.message, code: err.code });
  if (err?.type === 'entity.parse.failed') return res.status(400).json({ error: 'JSON inválido.' });
  if (err?.type === 'entity.too.large') {
    const upload = req.originalUrl.startsWith('/api/import');
    return res.status(413).json({
      error: upload ? `Arquivo grande demais (limite de ${IMPORT_LIMIT_MB} MB). Envie os .json de dentro do zip, um de cada vez.` : 'Pedido grande demais.',
      code: 'too_big',
    });
  }
  console.error(err);
  res.status(err.status >= 400 && err.status < 600 ? err.status : 500).json({ error: err.message ?? 'Erro interno.' });
});

const escapeHtml = (s) => String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c]);

function errorPage(title, message) {
  return `<!doctype html><meta charset="utf-8"><title>${escapeHtml(title)}</title>
<body style="font-family:system-ui;background:#121212;color:#eee;max-width:560px;margin:15vh auto;padding:0 20px">
<h2>${escapeHtml(title)}</h2><p>${escapeHtml(message)}</p><p><a style="color:#1ed760" href="/">Voltar ao app</a></p></body>`;
}

app.listen(config.port, config.host, () => {
  console.log(`Spotify Tracker em http://127.0.0.1:${config.port}`);
  if (!config.spotifyClientId) console.log('⚠ SPOTIFY_CLIENT_ID não definido — copie .env.example para .env e preencha.');
  if (process.env.DISABLE_SYNC === '1') console.log('Coleta automática desativada (DISABLE_SYNC=1).');
  else startScheduler();
});
