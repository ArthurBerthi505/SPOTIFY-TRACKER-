import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { strToU8, zipSync } from 'fflate';

// Banco isolado + Spotify falso: nada aqui toca a conta real.
process.env.DB_PATH = path.join(mkdtempSync(path.join(tmpdir(), 'tracker-import-')), 'test.db');
process.env.SPOTIFY_CLIENT_ID = 'test-client';

const { db, getKv, setKv } = await import('../src/db.js');
const { importHistory, normalizeRow, importStatus, clearImported, ImportError } = await import('../src/import/history.js');
const { resolveImportedArtists, resolveImportedAlbums } = await import('../src/spotify/enrich.js');
const { fillArtistGenres } = await import('../src/spotify/sync.js');
const stats = await import('../src/stats.js');

db.prepare("INSERT INTO auth (id, access_token, refresh_token, expires_at) VALUES (1, 'tok', 'ref', ?)").run(Date.now() + 3_600_000);

const T = (n) => `spotify:track:${String(n).padStart(22, '0')}`; // URI de faixa válido (22 caracteres)
const id = (n) => String(n).padStart(22, '0');

const row = (over = {}) => ({
  ts: '2019-05-01T10:00:00Z',
  ms_played: 200_000,
  master_metadata_track_name: 'Maré Alta',
  master_metadata_album_artist_name: 'Cais do Sul',
  master_metadata_album_album_name: 'Cais',
  spotify_track_uri: T(1),
  episode_name: null,
  spotify_episode_uri: null,
  ...over,
});
const podcast = row({ spotify_track_uri: null, master_metadata_track_name: null, master_metadata_album_artist_name: null, master_metadata_album_album_name: null, episode_name: 'Ep 1', spotify_episode_uri: 'spotify:episode:abc' });
const local = row({ spotify_track_uri: null });

const zip = (files) => Buffer.from(zipSync(Object.fromEntries(Object.entries(files).map(([name, v]) => [name, typeof v === 'string' ? strToU8(v) : v]))));
const json = (rows) => Buffer.from(JSON.stringify(rows));
const plays = (where = '1=1') => db.prepare(`SELECT COUNT(*) n FROM plays WHERE ${where}`).get().n;

// --- Spotify falso (só o que a resolução de artistas usa) ----------------------------------------
const img = (n) => [{ url: `http://img/${n}-640` }, { url: `http://img/${n}-300` }, { url: `http://img/${n}-64` }];
const calls = [];
const TRACKS = {
  [id(1)]: { id: id(1), name: 'Maré Alta', artists: [{ id: 'realCais', name: 'Cais do Sul' }], album: { id: 'realAlbum', name: 'Cais', release_date: '2018-03-01', images: img('realAlbum'), artists: [{ id: 'realCais', name: 'Cais do Sul' }] } },
  // Artista diferente do que o export diz: não pode ser ligado por engano.
  [id(6)]: { id: id(6), name: 'Neon Sul', artists: [{ id: 'someoneElse', name: 'Outra Pessoa' }], album: { id: 'albNeon', name: 'Neon', release_date: '2020-01-01', images: [], artists: [{ id: 'someoneElse', name: 'Outra Pessoa' }] } },
};
globalThis.fetch = async (url) => {
  const u = new URL(url);
  calls.push(u.pathname);
  const reply = (body, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });
  const track = u.pathname.match(/^\/v1\/tracks\/(.+)$/);
  if (track) return TRACKS[track[1]] ? reply(TRACKS[track[1]]) : reply({ error: { status: 404, message: 'not found' } }, 404);
  if (u.pathname === '/v1/artists/realCais') return reply({ id: 'realCais', name: 'Cais do Sul', genres: ['indie'], images: img('realCais') });
  if (u.pathname === '/v1/artists/artR') return reply({ id: 'artR', name: 'Banda Ñandú', genres: [], images: [] });
  return reply({ error: { message: `inesperado: ${u.pathname}` } }, 418);
};

// ------------------------------------------------------------------------------------------------

test('normalizeRow: só entra música ouvida de verdade, com data confiável', () => {
  const ok = normalizeRow(row());
  assert.equal(ok.trackId, id(1));
  assert.equal(ok.playedAt, '2019-05-01T10:00:00.000Z', 'mesmo formato (ISO com ms) que a coleta normal guarda');
  assert.equal(ok.artist, 'Cais do Sul');
  assert.equal(ok.msPlayed, 200_000);

  assert.equal(normalizeRow(row({ ms_played: 29_999 })).skip, 'short');
  assert.equal(normalizeRow(row({ ms_played: 30_000 })).playedAt, '2019-05-01T10:00:00.000Z', '30 s exatos contam');
  assert.equal(normalizeRow(podcast).skip, 'episodes');
  assert.equal(normalizeRow(local).skip, 'noTrack');
  assert.equal(normalizeRow(row({ ts: '2019-05-01 10:00:00' })).skip, 'invalid', 'sem fuso: não adivinha');
  assert.equal(normalizeRow(row({ ts: 'ontem' })).skip, 'invalid');
  assert.equal(normalizeRow(row({ ts: '1999-01-01T00:00:00Z' })).skip, 'invalid');
  assert.equal(normalizeRow(row({ ts: '2999-01-01T00:00:00Z' })).skip, 'invalid');
  assert.equal(normalizeRow(row({ ms_played: undefined })).skip, 'invalid');
  assert.equal(normalizeRow(row({ master_metadata_track_name: '  ' })).skip, 'invalid');
  assert.equal(normalizeRow(null).skip, 'invalid');
});

test('importa o .zip: lê só os arquivos de áudio, filtra o que não é música e usa IDs provisórios', () => {
  setKv('analysis:90d', '{}'); // uma análise guardada ficaria velha depois da importação

  const file1 = [
    row({ ts: '2019-05-01T10:00:00Z' }),
    row({ ts: '2019-05-02T10:00:00Z' }),
    row({ ts: '2019-05-03T10:00:00Z' }),
    row({ ts: '2019-05-04T10:00:00Z', spotify_track_uri: T(5), master_metadata_track_name: 'Outra Maré' }),
    row({ ts: '2020-01-01T10:00:00Z', spotify_track_uri: T(6), master_metadata_track_name: 'Neon Sul', master_metadata_album_artist_name: 'Eco Verde', master_metadata_album_album_name: 'Neon' }),
    row({ ts: '2019-06-01T10:00:00Z', ms_played: 10_000 }), // pulou a faixa
    podcast,
    local,
  ];
  const file2 = [
    row({ ts: '2020-01-02T10:00:00Z', spotify_track_uri: T(6), master_metadata_track_name: 'Neon Sul', master_metadata_album_artist_name: 'Eco Verde', master_metadata_album_album_name: 'Neon' }),
    row({ ts: 'ontem' }),
    row({ ts: '2019-05-01T10:00:00Z' }), // repetida
  ];
  const buf = zip({
    'Spotify Extended Streaming History/Streaming_History_Audio_2019-2020_0.json': JSON.stringify(file1),
    'Spotify Extended Streaming History/Streaming_History_Audio_2020-2021_1.json': JSON.stringify(file2),
    'Spotify Extended Streaming History/Streaming_History_Video_2020_0.json': JSON.stringify([{ lixo: true }]),
    'Spotify Extended Streaming History/ReadMeFirst_ExtendedStreamingHistory.pdf': new Uint8Array([1, 2, 3]),
    '__MACOSX/Spotify Extended Streaming History/._Streaming_History_Audio_2019-2020_0.json': 'lixo do macOS',
  });

  const s = importHistory(buf);
  assert.deepEqual(s.files.map((f) => f.name), ['Streaming_History_Audio_2019-2020_0.json', 'Streaming_History_Audio_2020-2021_1.json']);
  assert.equal(s.rows, 11);
  assert.equal(s.imported, 6);
  assert.equal(s.duplicates, 1, 'a linha repetida');
  assert.deepEqual(s.skipped, { short: 1, episodes: 1, noTrack: 1, invalid: 1 });
  assert.equal(s.firstPlay, '2019-05-01T10:00:00.000Z');
  assert.equal(s.lastPlay, '2020-01-02T10:00:00.000Z');

  assert.equal(plays("source = 'import'"), 6);
  const first = db.prepare('SELECT * FROM plays WHERE played_at = ? AND track_id = ?').get('2019-05-01T10:00:00.000Z', id(1));
  assert.equal(first.duration_ms, 200_000, 'nas importadas, duration_ms é o tempo realmente ouvido');
  assert.equal(first.album_id, 'imp:b:cais do sul|cais', 'álbum ainda sem ID do Spotify');
  assert.equal(first.release_year, null);
  const pa = db.prepare('SELECT artist_id, artist_name, position FROM play_artists WHERE played_at = ? AND track_id = ?').get(first.played_at, first.track_id);
  assert.deepEqual({ ...pa }, { artist_id: 'imp:a:cais do sul', artist_name: 'Cais do Sul', position: 0 });

  assert.equal(getKv('analysis:90d'), null, 'importar invalida as análises guardadas');
  assert.deepEqual(
    { ...importStatus(), lastImport: undefined },
    { plays: 6, firstPlay: '2019-05-01T10:00:00.000Z', lastPlay: '2020-01-02T10:00:00.000Z', artists: 2, pendingArtists: 2, unmatchedArtists: 0, pendingAlbums: 2, unmatchedAlbums: 0, lastImport: undefined },
  );

  // O painel já enxerga o histórico importado, mesmo antes de resolver os artistas.
  const top = stats.topArtists('all');
  assert.equal(top[0].name, 'Cais do Sul');
  assert.equal(top[0].plays, 4);
  assert.equal(stats.overview('all').plays, 6);
});

test('importar de novo não duplica nada', () => {
  const before = plays();
  const file = JSON.stringify([row({ ts: '2019-05-01T10:00:00Z' }), row({ ts: '2019-05-02T10:00:00Z' })]);
  const s = importHistory(zip({ 'x/Streaming_History_Audio_a.json': file }));
  assert.equal(s.imported, 0);
  assert.equal(s.duplicates, 2);
  assert.equal(plays(), before);
});

test('recusa arquivo errado com explicação e sem gravar nada', () => {
  const before = plays();
  const fails = (buf, code, pattern) =>
    assert.throws(() => importHistory(buf), (e) => e instanceof ImportError && e.code === code && (!pattern || pattern.test(e.message)), `esperava ${code}`);

  fails(json([{ endTime: '2021-01-01 10:00', artistName: 'A', trackName: 'B', msPlayed: 1000 }]), 'wrong_export', /simples/);
  fails(zip({ 'My Data/StreamingHistory0.json': JSON.stringify([{ endTime: 'x' }]) }), 'wrong_export', /simples/);
  fails(json([{ foo: 1, bar: 2 }]), 'unrecognized_format', /foo, bar/);
  assert.throws(() => importHistory(json([{ foo: 1 }]), { name: 'meu-historico.json' }), (e) => e.code === 'unrecognized_format' && e.message.includes('meu-historico.json'), 'a mensagem cita o arquivo que o usuário enviou');
  fails(zip({ 'a/readme.txt': 'oi' }), 'no_files', /Streaming_History_Audio/);
  fails(Buffer.concat([Buffer.from([0x50, 0x4b, 0x03, 0x04]), Buffer.from('isto não é um zip de verdade')]), 'bad_zip');
  fails(Buffer.from('{"nao":"lista"}'), 'bad_json');
  fails(Buffer.from('isto não é json'), 'bad_json');
  assert.equal(plays(), before);

  // Lista vazia e BOM são aceitos (nada a importar, mas não é erro).
  assert.equal(importHistory(Buffer.from('[]')).imported, 0);
  assert.equal(importHistory(Buffer.from(`﻿${JSON.stringify([row({ ts: '2019-05-01T10:00:00Z' })])}`)).duplicates, 1);
});

test('não duplica o que a coleta normal já guardou e reaproveita artista, álbum e capa conhecidos', () => {
  const insertApi = (playedAt, trackId, name) => {
    db.prepare('INSERT INTO plays (played_at, track_id, track_name, album_id, album_name, album_image, release_year, duration_ms) VALUES (?,?,?,?,?,?,?,?)').run(
      playedAt, trackId, name, 'albR', 'Disco', 'http://img/albR', 2015, 200_000,
    );
    db.prepare('INSERT INTO play_artists (played_at, track_id, artist_id, artist_name, position) VALUES (?,?,?,?,0)').run(playedAt, trackId, 'artR', 'Banda Ñandú');
  };
  insertApi('2021-06-01T10:00:03.456Z', id(2), 'Faixa Dois'); // a API carimba perto do fim da faixa
  insertApi('2021-06-02T10:00:00.000Z', id(2), 'Faixa Dois'); // ...e se carimbasse o INÍCIO, o horário do export (fim) seria 3m20s depois
  insertApi('2021-06-03T09:00:00.000Z', id(3), 'Faixa Três');

  const mk = (over) => row({ master_metadata_album_artist_name: 'BANDA NANDU', master_metadata_album_album_name: 'DISCO', ...over });
  const s = importHistory(
    json([
      mk({ ts: '2021-06-01T10:00:00Z', spotify_track_uri: T(2), master_metadata_track_name: 'Faixa Dois' }), // = a coleta (3 s de diferença)
      mk({ ts: '2021-06-02T10:03:20Z', spotify_track_uri: T(2), master_metadata_track_name: 'Faixa Dois' }), // = a coleta (carimbo de início)
      mk({ ts: '2021-06-01T10:20:00Z', spotify_track_uri: T(2), master_metadata_track_name: 'Faixa Dois' }), // outra reprodução, 20 min depois
      mk({ ts: '2021-06-01T10:00:00Z', spotify_track_uri: T(9), master_metadata_track_name: 'Outra Faixa' }), // outra faixa, mesma hora
      mk({ ts: '2021-07-01T12:00:00Z', spotify_track_uri: T(3), master_metadata_track_name: 'Faixa Três' }),
    ]),
  );
  assert.equal(s.imported, 3);
  assert.equal(s.duplicates, 2);

  // Nenhum ID provisório: tudo se liga ao artista e ao álbum que a API já tinha dado.
  const imported = db.prepare("SELECT p.track_id, p.album_id, p.album_image, p.release_year, p.duration_ms, pa.artist_id FROM plays p JOIN play_artists pa ON pa.played_at = p.played_at AND pa.track_id = p.track_id WHERE p.played_at >= '2021-06-01' AND p.source = 'import' ORDER BY p.played_at, p.track_id").all();
  assert.equal(imported.length, 3);
  for (const r of imported) {
    assert.equal(r.artist_id, 'artR');
    assert.equal(r.album_id, 'albR');
    assert.equal(r.album_image, 'http://img/albR');
    assert.equal(r.release_year, 2015);
  }
  assert.equal(imported[0].duration_ms, 200_000);

  const top = stats.topArtists('all').find((a) => a.id === 'artR');
  assert.equal(top.plays, 6, '3 da coleta + 3 importadas, somadas no mesmo artista');
  const album = stats.topAlbums('all').find((a) => a.id === 'albR');
  assert.equal(album.plays, 6);
});

test('resolve os artistas importados pelo ID real, sem ligar o artista errado e sem repetir tentativa', async () => {
  const synthetic = () => db.prepare("SELECT DISTINCT artist_id FROM play_artists WHERE artist_id LIKE 'imp:%' ORDER BY artist_id").all().map((r) => r.artist_id);
  assert.deepEqual(synthetic(), ['imp:a:cais do sul', 'imp:a:eco verde']);

  assert.equal(await resolveImportedArtists(), 1, 'só o Cais do Sul bate com o que o Spotify devolveu');
  const trackCalls = () => calls.filter((c) => c.startsWith('/v1/tracks/'));
  // Uma consulta por artista (não por faixa), pela faixa que mais toca. Ordenado: as duas rodam em paralelo.
  assert.deepEqual([...trackCalls()].sort(), [`/v1/tracks/${id(1)}`, `/v1/tracks/${id(6)}`]);

  assert.deepEqual(synthetic(), ['imp:a:eco verde']);
  const cais = db.prepare("SELECT DISTINCT pa.artist_id FROM play_artists pa WHERE pa.track_id IN (?, ?)").all(id(1), id(5));
  assert.deepEqual(cais.map((r) => r.artist_id), ['realCais']);

  // O álbum inteiro migrou (inclusive a faixa que nem foi consultada) e ganhou capa e ano.
  for (const trackId of [id(1), id(5)]) {
    const p = db.prepare("SELECT album_id, album_image, release_year FROM plays WHERE track_id = ? AND source = 'import' LIMIT 1").get(trackId);
    assert.deepEqual({ ...p }, { album_id: 'realAlbum', album_image: 'http://img/realAlbum-300', release_year: 2018 });
  }
  // O que não foi resolvido segue provisório.
  assert.equal(db.prepare("SELECT album_id FROM plays WHERE track_id = ?").get(id(6)).album_id, 'imp:b:eco verde|neon');

  // Quem não deu match não é consultado de novo.
  const before = trackCalls().length;
  assert.equal(await resolveImportedArtists(), 0);
  assert.equal(trackCalls().length, before);
  assert.equal(importStatus().pendingArtists, 0, 'nada mais a tentar');
  assert.equal(importStatus().unmatchedArtists, 1, 'o que não deu match aparece à parte, não como "faltando"');

  // Os gêneros vêm do caminho de sempre, e nunca se pergunta ao Spotify por um ID provisório.
  assert.equal(await fillArtistGenres(), 2, 'realCais (recém-resolvido) e artR (da coleta normal)');
  assert.ok(calls.includes('/v1/artists/realCais'));
  assert.ok(!calls.some((c) => c.includes('imp:')), 'nenhuma chamada com ID provisório');
  assert.deepEqual(stats.genres('all').map((g) => ({ ...g })), [{ genre: 'indie', plays: 4 }]);
});

test('resolve os álbuns que sobraram; faixa desconhecida do Spotify é marcada e não volta para a fila', async () => {
  // Faixa que o Spotify falso não conhece (404), de um artista já resolvido (realCais): só o álbum fica provisório.
  assert.equal(importHistory(json([row({ ts: '2020-06-01T10:00:00Z', spotify_track_uri: T(7), master_metadata_track_name: 'Sumida', master_metadata_album_album_name: 'Fantasma' })])).imported, 1);
  const pendingIds = () => db.prepare("SELECT DISTINCT album_id FROM plays WHERE album_id LIKE 'imp:b:%' ORDER BY album_id").all().map((r) => r.album_id);
  assert.deepEqual(pendingIds(), ['imp:b:cais do sul|fantasma', 'imp:b:eco verde|neon']);
  assert.deepEqual({ pending: importStatus().pendingAlbums, unmatched: importStatus().unmatchedAlbums }, { pending: 2, unmatched: 0 });

  assert.equal(await resolveImportedAlbums(), 1, 'só o Neon existe no Spotify');
  const neon = db.prepare('SELECT album_id, release_year, album_image FROM plays WHERE track_id = ?').all(id(6));
  assert.equal(neon.length, 2);
  for (const p of neon) assert.deepEqual({ ...p }, { album_id: 'albNeon', release_year: 2020, album_image: null }, 'todas as faixas do álbum migram, com o ano');

  assert.deepEqual(pendingIds(), ['imp:b:cais do sul|fantasma'], 'o 404 segue provisório...');
  assert.deepEqual({ pending: importStatus().pendingAlbums, unmatched: importStatus().unmatchedAlbums }, { pending: 0, unmatched: 1 }, '...mas marcado como não encontrado');

  const calls404 = () => calls.filter((c) => c === `/v1/tracks/${id(7)}`).length;
  assert.equal(calls404(), 1);
  assert.equal(await resolveImportedAlbums(), 0);
  assert.equal(calls404(), 1, 'não tenta de novo');
});

test('remover o importado preserva o que a coleta normal guardou', () => {
  setKv('analysis:90d', '{}');
  const apiBefore = plays("source = 'api'");
  assert.equal(apiBefore, 3);

  const out = clearImported();
  assert.equal(out.removed, 10);
  assert.equal(plays(), apiBefore);
  assert.equal(db.prepare("SELECT COUNT(*) n FROM play_artists").get().n, apiBefore, 'play_artists das importadas saiu junto');
  assert.equal(db.prepare("SELECT COUNT(*) n FROM artists WHERE id LIKE 'imp:%'").get().n, 0);
  assert.equal(getKv('last_import'), null);
  assert.equal(getKv('analysis:90d'), null);
  assert.equal(db.prepare('SELECT COUNT(*) n FROM enrich_skip').get().n, 0, 'as marcas de "não encontrado" saem junto');
  assert.deepEqual(
    { ...importStatus(), lastImport: null },
    { plays: 0, firstPlay: null, lastPlay: null, artists: 0, pendingArtists: 0, unmatchedArtists: 0, pendingAlbums: 0, unmatchedAlbums: 0, lastImport: null },
  );
});
