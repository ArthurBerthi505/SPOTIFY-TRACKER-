import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';

process.env.DB_PATH = path.join(mkdtempSync(path.join(tmpdir(), 'tracker-test-')), 'test.db');
process.env.SPOTIFY_CLIENT_ID = 'test-client';

const { db } = await import('../src/db.js');
const auth = await import('../src/spotify/auth.js');
const { spotify, SpotifyError } = await import('../src/spotify/client.js');

const json = (body, status = 200, headers = {}) =>
  new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json', ...headers } });
const setAuth = (access, expiresInMs) => {
  db.prepare('DELETE FROM auth').run();
  db.prepare("INSERT INTO auth (id, access_token, refresh_token, expires_at) VALUES (1, ?, 'ref', ?)").run(access, Date.now() + expiresInMs);
};

test('URL de login usa PKCE S256, state e os escopos esperados', () => {
  const url = new URL(auth.buildLoginUrl());
  assert.equal(url.origin + url.pathname, 'https://accounts.spotify.com/authorize');
  const q = url.searchParams;
  assert.equal(q.get('client_id'), 'test-client');
  assert.equal(q.get('response_type'), 'code');
  assert.equal(q.get('code_challenge_method'), 'S256');
  assert.ok(q.get('code_challenge').length >= 43);
  assert.ok(q.get('state').length >= 16);
  assert.equal(q.get('redirect_uri'), 'http://127.0.0.1:8888/callback');
  for (const s of ['user-top-read', 'user-read-recently-played', 'playlist-modify-private']) assert.ok(q.get('scope').includes(s));
  assert.ok(!url.search.includes('client_secret'));
});

test('callback com state desconhecido é recusado (anti-CSRF)', async () => {
  await assert.rejects(auth.handleCallback({ code: 'x', state: 'forjado' }), /inválida ou expirada/);
});

test('token expirado é renovado e o refresh_token antigo é mantido', async () => {
  setAuth('velho', -1000);
  let tokenCalls = 0;
  globalThis.fetch = async (url, init) => {
    if (String(url).includes('accounts.spotify.com/api/token')) {
      tokenCalls++;
      assert.match(String(init.body), /grant_type=refresh_token/);
      return json({ access_token: 'novo', expires_in: 3600 }); // sem refresh_token novo
    }
    assert.equal(init.headers.Authorization, 'Bearer novo');
    return json({ ok: true });
  };
  assert.deepEqual(await spotify('/me'), { ok: true });
  assert.equal(tokenCalls, 1);
  const row = db.prepare('SELECT access_token, refresh_token FROM auth').get();
  assert.equal(row.access_token, 'novo');
  assert.equal(row.refresh_token, 'ref');
});

test('renovações simultâneas viram uma só', async () => {
  setAuth('velho', -1000);
  let tokenCalls = 0;
  globalThis.fetch = async (url) => {
    if (String(url).includes('/api/token')) {
      tokenCalls++;
      await new Promise((r) => setTimeout(r, 20));
      return json({ access_token: 'novo', expires_in: 3600 });
    }
    return json({});
  };
  await Promise.all([spotify('/a'), spotify('/b'), spotify('/c')]);
  assert.equal(tokenCalls, 1);
});

test('401 força renovação e repete a chamada uma vez', async () => {
  setAuth('revogado-no-servidor', 3_600_000);
  const seen = [];
  globalThis.fetch = async (url, init) => {
    if (String(url).includes('/api/token')) return json({ access_token: 'fresco', expires_in: 3600 });
    seen.push(init.headers.Authorization);
    return seen.length === 1 ? json({ error: { message: 'expired' } }, 401) : json({ ok: true });
  };
  assert.deepEqual(await spotify('/me'), { ok: true });
  assert.deepEqual(seen, ['Bearer revogado-no-servidor', 'Bearer fresco']);
});

test('429 espera o Retry-After e tenta de novo', async () => {
  setAuth('tok', 3_600_000);
  let n = 0;
  globalThis.fetch = async () => (++n === 1 ? json({}, 429, { 'retry-after': '0' }) : json({ items: [1] }));
  const t0 = Date.now();
  assert.deepEqual(await spotify('/me/top/artists'), { items: [1] });
  assert.equal(n, 2);
  assert.ok(Date.now() - t0 >= 400, 'esperou ~0,5s');
});

test('429 com espera enorme falha com mensagem clara em vez de travar', async () => {
  setAuth('tok', 3_600_000);
  globalThis.fetch = async () => json({}, 429, { 'retry-after': '3600' });
  await assert.rejects(spotify('/x'), (e) => e instanceof SpotifyError && e.status === 429 && /Tente de novo/.test(e.message));
});

test('erros do Spotify viram SpotifyError com a mensagem da API', async () => {
  setAuth('tok', 3_600_000);
  globalThis.fetch = async () => json({ error: { status: 403, message: 'User not registered in the Developer Dashboard' } }, 403);
  await assert.rejects(spotify('/me'), (e) => e instanceof SpotifyError && e.status === 403 && /not registered/.test(e.message));
});

test('204 devolve null', async () => {
  setAuth('tok', 3_600_000);
  globalThis.fetch = async () => new Response(null, { status: 204 });
  assert.equal(await spotify('/me/player/next', { method: 'POST' }), null);
});

test('invalid_grant apaga a sessão e pede novo login', async () => {
  setAuth('velho', -1000);
  globalThis.fetch = async () => json({ error: 'invalid_grant', error_description: 'Refresh token revoked' }, 400);
  await assert.rejects(spotify('/me'), (e) => e instanceof auth.NotAuthenticatedError);
  assert.equal(db.prepare('SELECT COUNT(*) n FROM auth').get().n, 0);
});
