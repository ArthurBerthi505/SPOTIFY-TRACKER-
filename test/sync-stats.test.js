import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';

// Banco isolado + Spotify falso: nada aqui toca a conta real.
process.env.DB_PATH = path.join(mkdtempSync(path.join(tmpdir(), 'tracker-test-')), 'test.db');
process.env.SPOTIFY_CLIENT_ID = 'test-client';

const { db } = await import('../src/db.js');
const sync = await import('../src/spotify/sync.js');
const stats = await import('../src/stats.js');

db.prepare("INSERT INTO auth (id, access_token, refresh_token, expires_at) VALUES (1, 'tok', 'ref', ?)").run(Date.now() + 3_600_000);

const img = (id) => [{ url: `http://img/${id}-640` }, { url: `http://img/${id}-300` }, { url: `http://img/${id}-64` }];
const artist = (id, name, genres = []) => ({ id, name, genres, images: img(id) });
const simple = (id, name) => ({ id, name });
const album = (id, name, year) => ({ id, name, release_date: `${year}-05-01`, images: img(id) });
const track = (id, name, artists, alb, durationMs) => ({ id, name, artists, album: alb, duration_ms: durationMs });

const A = track('tA', 'Song A', [simple('a1', 'Artist1')], album('alX', 'Album X', 2019), 200_000);
const B = track('tB', 'Song B', [simple('a2', 'Artist2'), simple('a1', 'Artist1')], album('alY', 'Album Y', 2023), 180_000);
const C = track('tC', 'Song C', [simple('a3', 'Artist3')], album('alZ', 'Album Z', 1999), 240_000);
const D = track('tD', 'Song D', [simple('a4', 'Artist4')], album('alW', 'Album W', 2005), 120_000);
const LOCAL = { id: null, name: 'Arquivo local', artists: [], album: { id: null, name: 'x', images: [] }, duration_ms: 1000 };

const hoursAgo = (h) => new Date(Date.now() - h * 3_600_000).toISOString();
const RECENT = [
  { played_at: hoursAgo(1), track: A },
  { played_at: hoursAgo(2), track: LOCAL },
  { played_at: hoursAgo(3), track: B },
  { played_at: hoursAgo(4), track: A },
  { played_at: hoursAgo(5), track: C },
  { played_at: hoursAgo(6), track: D },
  { played_at: hoursAgo(7), track: A },
];

const calls = [];
globalThis.fetch = async (url) => {
  const u = new URL(url);
  calls.push(u.pathname);
  const json = (body, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });

  if (u.pathname === '/v1/me/player/recently-played') return json({ items: RECENT });
  if (u.pathname === '/v1/me/top/artists') return json({ items: [artist('a1', 'Artist1', ['indie rock', 'rock']), artist('a2', 'Artist2', ['pop'])] });
  if (u.pathname === '/v1/me/top/tracks') return json({ items: [A, B] });
  if (u.pathname === '/v1/artists/a3') return json(artist('a3', 'Artist3', ['jazz']));
  if (u.pathname === '/v1/artists/a4') return json({ error: { status: 404, message: 'Not found' } }, 404);
  return json({ error: { message: `inesperado: ${u.pathname}` } }, 418);
};

test('coleta as músicas recentes, ignora arquivos locais e é idempotente', async () => {
  assert.equal(await sync.syncRecentlyPlayed(), 6);
  assert.equal(await sync.syncRecentlyPlayed(), 0, 'segunda coleta não duplica');
  assert.equal(db.prepare('SELECT COUNT(*) n FROM plays').get().n, 6);
  assert.equal(db.prepare('SELECT COUNT(*) n FROM play_artists').get().n, 7);
});

test('snapshot do top guarda 6 listas, aproveita gêneros e só roda 1x por dia', async () => {
  assert.equal(await sync.snapshotTop(), true);
  assert.equal(await sync.snapshotTop(), false, 'mesmo dia: pula');
  assert.equal(await sync.snapshotTop({ force: true }), true);
  assert.equal(db.prepare("SELECT COUNT(DISTINCT type || time_range) n FROM top_snapshots").get().n, 6);
  assert.deepEqual(JSON.parse(db.prepare("SELECT genres FROM artists WHERE id = 'a1'").get().genres), ['indie rock', 'rock']);
});

test('busca gêneros só dos artistas que faltam e trata 404 sem repetir', async () => {
  const before = calls.length;
  assert.equal(await sync.fillArtistGenres(), 1, 'só a3 foi buscado com sucesso');
  const fetchedIds = calls.slice(before).filter((p) => p.startsWith('/v1/artists/')).sort();
  assert.deepEqual(fetchedIds, ['/v1/artists/a3', '/v1/artists/a4'], 'a1 e a2 já estavam no cache do snapshot');
  assert.equal(await sync.fillArtistGenres(), 0);
  assert.equal(calls.slice(before).filter((p) => p.startsWith('/v1/artists/')).length, 2, 'não busca de novo');
});

test('estatísticas: overview e tops', () => {
  assert.deepEqual(
    (({ plays, tracks, albums, artists, minutes }) => ({ plays, tracks, albums, artists, minutes }))(stats.overview('all')),
    { plays: 6, tracks: 4, albums: 4, artists: 4, minutes: 19 },
  );

  const artists = stats.topArtists('all');
  assert.equal(artists[0].name, 'Artist1');
  assert.equal(artists[0].plays, 4, 'Artist1 aparece em A×3 e no feat. de B');
  assert.equal(artists[0].subtitle, 'indie rock, rock');

  const tracks = stats.topTracks('all');
  assert.equal(tracks[0].name, 'Song A');
  assert.equal(tracks[0].plays, 3);
  assert.equal(tracks[0].subtitle, 'Artist1');
  assert.equal(stats.topTracks('all').find((t) => t.name === 'Song B').subtitle, 'Artist2, Artist1');

  const albums = stats.topAlbums('all');
  assert.equal(albums[0].name, 'Album X');
  assert.equal(albums[0].subtitle, 'Artist1');
});

test('estatísticas: gêneros, padrões, recentes e top oficial', () => {
  const g = Object.fromEntries(stats.genres('all').map((r) => [r.genre, r.plays]));
  assert.deepEqual(g, { 'indie rock': 4, rock: 4, pop: 1, jazz: 1 });

  const p = stats.patterns('all');
  assert.equal(p.byHour.reduce((a, b) => a + b, 0), 6);
  assert.equal(p.byWeekday.reduce((a, b) => a + b, 0), 6);
  assert.deepEqual(Object.fromEntries(p.byDecade.map((d) => [d.decade, d.plays])), { 1990: 1, 2000: 1, 2010: 3, 2020: 1 });

  const r = stats.recent(3);
  assert.deepEqual(r.map((x) => x.name), ['Song A', 'Song B', 'Song A']);
  assert.equal(r[1].artists, 'Artist2, Artist1');

  assert.deepEqual(stats.spotifyGenres('medium_term').map((x) => [x.genre, x.score]), [['indie rock', 50], ['rock', 50], ['pop', 49]]);
  const top = stats.latestTop('artists', 'long_term');
  assert.deepEqual(top.items.map((i) => i.name), ['Artist1', 'Artist2']);
});

test('filtro de período exclui reproduções antigas', () => {
  db.prepare("INSERT INTO plays (played_at, track_id, track_name, album_id, duration_ms) VALUES ('2020-01-01T00:00:00.000Z', 'old', 'Velha', 'alOld', 1000)").run();
  assert.equal(stats.overview('all').plays, 7);
  assert.equal(stats.overview('30d').plays, 6);
});

test('série do gráfico: diária nos períodos curtos, mensal em 1 ano e tudo (sem cortar o passado)', () => {
  const day = stats.patterns('30d');
  assert.equal(day.granularity, 'day');
  assert.match(day.series[0].key, /^\d{4}-\d{2}-\d{2}$/);
  for (const range of ['365d', 'all']) {
    const month = stats.patterns(range);
    assert.equal(month.granularity, 'month');
    assert.match(month.series[0].key, /^\d{4}-\d{2}$/);
    assert.equal(month.series.reduce((sum, p) => sum + p.plays, 0), stats.overview(range).plays, 'nada fica de fora do gráfico');
  }
});
