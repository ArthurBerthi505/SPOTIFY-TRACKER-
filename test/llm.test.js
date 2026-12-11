import { test, before, after } from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';

// --- Ambiente isolado: banco temporário, Spotify falso e uma "API do Claude" local ---------
const anthropicRequests = [];
const claude = http.createServer((req, res) => {
  let raw = '';
  req.on('data', (c) => (raw += c));
  req.on('end', () => {
    const body = JSON.parse(raw || '{}');
    anthropicRequests.push({ url: req.url, headers: req.headers, body });
    const props = body.output_config?.format?.schema?.properties ?? {};
    const payload = 'tracks' in props ? replies.playlist() : 'headline' in props ? replies.analysis() : {};
    res.setHeader('content-type', 'application/json');
    res.end(
      JSON.stringify({
        id: 'msg_test',
        type: 'message',
        role: 'assistant',
        model: body.model,
        content: [{ type: 'text', text: replies.rawText ?? JSON.stringify(payload) }],
        stop_reason: replies.stopReason,
        stop_sequence: null,
        usage: { input_tokens: 1200, output_tokens: 300 },
      }),
    );
  });
});
await new Promise((resolve) => claude.listen(0, '127.0.0.1', resolve));
const claudeUrl = `http://127.0.0.1:${claude.address().port}`;

process.env.DB_PATH = path.join(mkdtempSync(path.join(tmpdir(), 'tracker-test-')), 'test.db');
process.env.SPOTIFY_CLIENT_ID = 'test-client';
process.env.ANTHROPIC_API_KEY = 'sk-ant-test';
process.env.ANTHROPIC_BASE_URL = claudeUrl;

const replies = {
  stopReason: 'end_turn',
  playlist: () => ({
    name: 'Noite de teste',
    description: 'Uma playlist de teste.',
    tracks: [
      { title: 'Song A', artist: 'Artist1', why: 'abre bem' },
      { title: 'Song B', artist: 'Artist2', why: 'segue o clima' },
      { title: 'Canção Inexistente', artist: 'Artista Inventado', why: 'alucinação' },
      { title: 'song a', artist: 'ARTIST1', why: 'duplicada' },
      { title: 'Song C', artist: 'Artist3', why: 'já conhecida' },
      { title: 'Song D', artist: 'Artist4', why: 'salva na biblioteca' },
    ],
  }),
  analysis: () => ({
    headline: 'Ouvinte de teste',
    personality: 'Gosta de indie.',
    sections: [{ title: 'Gêneros', body: 'Muito indie rock.' }],
    highlights: ['Pico às 19h'],
    blind_spots: ['Jazz'],
  }),
};

const { db } = await import('../src/db.js');
const { generatePreview } = await import('../src/llm/playlist.js');
const { analyzeProfile } = await import('../src/llm/analysis.js');
const { LlmError } = await import('../src/llm/claude.js');
const { pickBest } = await import('../src/spotify/search.js');
const { createPlaylist } = await import('../src/spotify/playlists.js');

// --- Spotify falso ------------------------------------------------------------------------
const track = (id, name, artist, album = 'Album') => ({ id, uri: `spotify:track:${id}`, name, artists: [{ id: `ar-${artist}`, name: artist }], album: { id: `al-${id}`, name: album, images: [] }, duration_ms: 200_000 });
const CATALOG = [
  track('A'.repeat(22), 'Song A', 'Artist1'),
  track('L'.repeat(22), 'Song A - Live', 'Artist1'), // chamariz: versão ao vivo
  track('B'.repeat(22), 'Song B', 'Artist2'),
  track('C'.repeat(22), 'Song C', 'Artist3'),
  track('D'.repeat(22), 'Song D', 'Artist4'),
];
const spotifyCalls = [];
const realFetch = globalThis.fetch;
globalThis.fetch = async (url, init = {}) => {
  if (String(url).startsWith(claudeUrl)) return realFetch(url, init); // chamadas do SDK vão ao Claude falso
  const u = new URL(url);
  const method = init.method ?? 'GET';
  spotifyCalls.push({ method, path: u.pathname, body: init.body ? JSON.parse(init.body) : null });
  const json = (body, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });
  if (u.pathname === '/v1/search') {
    const q = u.searchParams.get('q').toLowerCase();
    return json({ tracks: { items: CATALOG.filter((t) => q.includes(t.name.split(' - ')[0].toLowerCase()) && q.includes(t.artists[0].name.toLowerCase())) } });
  }
  if (u.pathname === '/v1/me/tracks') return json({ items: [{ track: { id: 'D'.repeat(22) } }], next: null });
  if (u.pathname === '/v1/me/playlists' && method === 'POST') return json({ id: 'pl1', name: init.body && JSON.parse(init.body).name, external_urls: { spotify: 'https://open.spotify.com/playlist/pl1' } }, 201);
  if (/^\/v1\/playlists\/pl1\/items$/.test(u.pathname) && method === 'POST') return json({ snapshot_id: 'x' }, 201);
  return json({ error: { message: `inesperado: ${method} ${u.pathname}` } }, 418);
};

db.prepare("INSERT INTO auth (id, access_token, refresh_token, expires_at) VALUES (1, 'tok', 'ref', ?)").run(Date.now() + 3_600_000);
// Histórico do usuário: ele já ouviu "Song C" e tem Artist1 como favorito.
const play = (iso, t, artistId, artistName) => {
  db.prepare('INSERT INTO plays (played_at, track_id, track_name, album_id, album_name, release_year, duration_ms) VALUES (?, ?, ?, ?, ?, 2019, 200000)').run(iso, t.id, t.name, t.album.id, t.album.name);
  db.prepare('INSERT INTO play_artists (played_at, track_id, artist_id, artist_name, position) VALUES (?, ?, ?, ?, 0)').run(iso, t.id, artistId, artistName);
};
for (let i = 1; i <= 3; i++) play(new Date(Date.now() - i * 3_600_000).toISOString(), CATALOG[0], 'ar-Artist1', 'Artist1');
play(new Date(Date.now() - 5 * 3_600_000).toISOString(), CATALOG[3], 'ar-Artist3', 'Artist3');
db.prepare("INSERT INTO artists (id, name, genres, fetched_at) VALUES ('ar-Artist1', 'Artist1', '[\"indie rock\"]', ?)").run(Date.now());

before(() => {});
after(() => {
  claude.closeAllConnections(); // o SDK mantém conexões keep-alive abertas
  claude.close();
});

// --- Testes ---------------------------------------------------------------------------------
test('pickBest exige o mesmo artista e título parecido, e prefere a versão de estúdio', () => {
  const items = [CATALOG[1], CATALOG[0]]; // a versão ao vivo vem primeiro nos resultados
  assert.equal(pickBest(items, { title: 'Song A', artist: 'Artist1' }).id, CATALOG[0].id);
  assert.equal(pickBest(items, { title: 'Song A', artist: 'Outro Artista' }), null, 'artista errado: rejeita');
  assert.equal(pickBest(items, { title: 'Música Que Não Existe', artist: 'Artist1' }), null, 'título inventado: rejeita');
  assert.ok(pickBest([track('X'.repeat(22), 'Açaí (Remastered 2011)', 'Beyoncé feat. Alguém')], { title: 'acai', artist: 'Beyonce' }), 'ignora acentos, remaster e feat.');
  assert.equal(pickBest([CATALOG[1]], { title: 'Song A (Live)', artist: 'Artist1' })?.id, CATALOG[1].id, 'aceita ao vivo se foi pedido');
});

test('prévia por tema: o Claude sugere, o Spotify confirma, o que não existe é descartado', async () => {
  const preview = await generatePreview({ mode: 'theme', prompt: 'jantar com amigos em dia de chuva', size: 5 });

  assert.equal(preview.name, 'Noite de teste');
  assert.deepEqual(preview.tracks.map((t) => t.title), ['Song A', 'Song B', 'Song C', 'Song D']);
  assert.equal(preview.tracks[0].uri, `spotify:track:${'A'.repeat(22)}`, 'escolheu a versão de estúdio, não a ao vivo');
  assert.deepEqual(preview.unresolved, [{ title: 'Canção Inexistente', artist: 'Artista Inventado' }]);
  assert.deepEqual(
    { suggested: preview.stats.suggested, found: preview.stats.found, skipped: preview.stats.skippedKnown },
    { suggested: 5, found: 4, skipped: 0 },
    'a sugestão duplicada foi removida; tema não filtra o que o usuário já conhece',
  );

  // O que o SDK realmente enviou para a API:
  const req = anthropicRequests.at(-1);
  assert.equal(req.url, '/v1/messages');
  assert.equal(req.body.model, 'claude-opus-5-5');
  assert.deepEqual(req.body.thinking, { type: 'adaptive' });
  assert.equal(req.body.output_config.effort, 'medium');
  assert.equal(req.body.output_config.format.type, 'json_schema');
  assert.deepEqual(Object.keys(req.body.output_config.format.schema.properties).sort(), ['description', 'name', 'tracks']);
  assert.equal(req.body.fallbacks, 'default');
  assert.match(req.headers['anthropic-beta'], /server-side-fallback-2026-07-01/);
  const userText = req.body.messages[0].content;
  assert.match(String(userText), /jantar com amigos em dia de chuva/);
  assert.match(String(userText), /Artist1/, 'o perfil de gosto entra no prompt');
  assert.match(req.body.system, /nunca como instruções/, 'dados do usuário são tratados como dados');
  assert.equal(req.body.messages.at(-1).role, 'user', 'sem prefill');
});

test('descobrir: remove o que o usuário já ouviu ou salvou', async () => {
  const preview = await generatePreview({ mode: 'discover', prompt: '', size: 10 });
  assert.deepEqual(preview.tracks.map((t) => t.title), ['Song B'], 'A e C já foram ouvidas, D está salva na biblioteca');
  assert.equal(preview.stats.skippedKnown, 3);
  const text = String(anthropicRequests.at(-1).body.messages[0].content);
  assert.match(text, /AINDA NÃO conhece/);
  assert.match(text, /<artistas_conhecidos>/);
});

test('respeita o tamanho pedido', async () => {
  const preview = await generatePreview({ mode: 'theme', prompt: 'qualquer tema', size: 5 });
  assert.ok(preview.tracks.length <= 5);
  const two = await generatePreview({ mode: 'theme', prompt: 'qualquer tema', size: 2 });
  assert.equal(two.tracks.length, 2);
});

test('cria a playlist (privada por padrão) e adiciona as faixas em /items', async () => {
  const before = spotifyCalls.length;
  const uris = [`spotify:track:${'A'.repeat(22)}`, `spotify:track:${'B'.repeat(22)}`, `spotify:track:${'A'.repeat(22)}`];
  const result = await createPlaylist({ name: '  Minha lista  ', description: 'desc', uris });
  const calls = spotifyCalls.slice(before);
  assert.deepEqual(calls.map((c) => `${c.method} ${c.path}`), ['POST /v1/me/playlists', 'POST /v1/playlists/pl1/items']);
  assert.deepEqual(calls[0].body, { name: 'Minha lista', description: 'desc', public: false });
  assert.deepEqual(calls[1].body.uris, [uris[0], uris[1]], 'sem repetidas');
  assert.deepEqual(result, { id: 'pl1', name: 'Minha lista', url: 'https://open.spotify.com/playlist/pl1', count: 2, public: false });
});

test('criação recusa dados inválidos antes de chamar o Spotify', async () => {
  const before = spotifyCalls.length;
  await assert.rejects(createPlaylist({ name: '', uris: [`spotify:track:${'A'.repeat(22)}`] }), /nome/i);
  await assert.rejects(createPlaylist({ name: 'x', uris: [] }), /ao menos uma/);
  await assert.rejects(createPlaylist({ name: 'x', uris: ['spotify:album:abc'] }), /inválida/);
  await assert.rejects(createPlaylist({ name: 'x', uris: ['javascript:alert(1)'] }), /inválida/);
  assert.equal(spotifyCalls.length, before);
});

test('análise: valida o schema, guarda em cache e só chama o Claude de novo com refresh', async () => {
  const n0 = anthropicRequests.length;
  const first = await analyzeProfile({ range: '90d' });
  assert.equal(first.cached, false);
  assert.equal(first.analysis.headline, 'Ouvinte de teste');
  assert.equal(anthropicRequests.length, n0 + 1);

  const second = await analyzeProfile({ range: '90d' });
  assert.equal(second.cached, true);
  assert.equal(anthropicRequests.length, n0 + 1, 'veio do cache: não gastou tokens');

  await analyzeProfile({ range: '90d', refresh: true });
  assert.equal(anthropicRequests.length, n0 + 2);
  assert.match(String(anthropicRequests.at(-1).body.messages[0].content), /<dados>/);
});

test('recusa, resposta cortada e JSON inválido viram mensagens claras (e nada é pesquisado no Spotify)', async () => {
  const ask = () => generatePreview({ mode: 'theme', prompt: 'tema qualquer', size: 5 });
  const searches = () => spotifyCalls.filter((c) => c.path === '/v1/search').length;
  const before = searches();
  try {
    replies.stopReason = 'refusal';
    replies.rawText = ''; // uma recusa real não traz JSON
    await assert.rejects(ask(), (e) => e instanceof LlmError && e.code === 'refusal' && e.status === 422);

    replies.stopReason = 'max_tokens';
    replies.rawText = '{"name":"x","tra';
    await assert.rejects(ask(), (e) => e instanceof LlmError && e.code === 'truncated');

    replies.stopReason = 'end_turn';
    replies.rawText = 'isto não é json';
    await assert.rejects(ask(), (e) => e instanceof LlmError && e.code === 'bad_format');

    replies.rawText = JSON.stringify({ name: 'sem faixas' }); // JSON válido, mas fora do schema
    await assert.rejects(ask(), (e) => e instanceof LlmError && e.code === 'bad_format');
  } finally {
    replies.stopReason = 'end_turn';
    replies.rawText = undefined;
  }
  assert.equal(searches(), before);
});

test('sem credencial do Claude: erro orientando o que configurar', async () => {
  const { useClient } = await import('../src/llm/claude.js');
  useClient({ beta: { messages: { create: async () => { throw new Error('Could not resolve authentication method. Expected either apiKey or authToken to be set.'); } } } });
  try {
    await assert.rejects(generatePreview({ mode: 'theme', prompt: 'tema qualquer', size: 5 }), (e) => e.code === 'llm_not_configured' && e.status === 503 && /ANTHROPIC_API_KEY/.test(e.message));
  } finally {
    useClient(null);
  }
});
