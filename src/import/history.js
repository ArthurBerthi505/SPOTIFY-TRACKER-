import { strFromU8, unzipSync } from 'fflate';
import { db, getKv, setKv, transaction } from '../db.js';
import { nameKey } from '../text.js';

/**
 * Importa o "Extended streaming history" que o Spotify entrega por e-mail (pedido em "Baixar seus dados").
 * É um .zip com arquivos Streaming_History_Audio_*.json; cada registro é uma reprodução e traz só NOMES
 * (faixa, artista do álbum, álbum) mais o URI da faixa. Não traz IDs de artista/álbum, capa, ano nem duração.
 *
 * Por isso as linhas importadas entram com IDs provisórios ('imp:a:...' / 'imp:b:...') quando o artista ou álbum
 * ainda não é conhecido; spotify/enrich.js troca pelos IDs reais aos poucos (mais ouvidos primeiro).
 *
 * Atenção: os nomes das chaves JSON abaixo vêm do formato conhecido do export; a página pública do Spotify
 * não os lista (remete a um "Read Me First" que acompanha o arquivo). Se algum dia mudarem, o importador
 * recusa o arquivo dizendo quais chaves encontrou, em vez de importar lixo.
 */

export class ImportError extends Error {
  constructor(message, { status = 400, code = 'import_error' } = {}) {
    super(message);
    this.name = 'ImportError';
    this.status = status;
    this.code = code;
  }
}

const MIN_PLAY_MS = 30_000; // o Spotify só conta como reprodução a partir de 30 s (e o export traz as mais curtas também)
const NEAR_MS = 30_000; // folga ao comparar horários com o que a coleta normal já guardou
const MAX_ENTRY_BYTES = 400 * 1024 * 1024; // proteção contra zip bomba: nenhum arquivo interno passa disso
const BATCH = 5_000; // linhas por transação
const TRACK_URI = /^spotify:track:([A-Za-z0-9]{22})$/;
const ISO_UTC = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:?\d{2})$/;
const AUDIO_FILE = /(?:^|\/)Streaming_History_Audio_[^/]*\.json$/i;
const ACCOUNT_DATA_FILE = /(?:^|\/)StreamingHistory[^/]*\.json$/i; // "Account data" (1 ano, sem IDs): não serve

const str = (v) => (typeof v === 'string' && v.trim() ? v.trim() : null);

// --- Leitura do arquivo ----------------------------------------------------------------

function parseJsonRows(text, name) {
  let data;
  try {
    data = JSON.parse(text.charCodeAt(0) === 0xfeff ? text.slice(1) : text);
  } catch {
    throw new ImportError(`“${name}” não é um JSON válido.`, { code: 'bad_json' });
  }
  if (!Array.isArray(data)) throw new ImportError(`“${name}” não tem a lista de reproduções esperada.`, { code: 'bad_json' });
  return data;
}

/** Recusa o arquivo (com explicação) se os registros não têm cara do histórico estendido. */
function assertRecognizable(rows, name) {
  const sample = rows.find((r) => r && typeof r === 'object');
  if (!sample) return; // lista vazia: nada a importar, mas não é erro
  const keys = Object.keys(sample);
  const looksExtended = 'ts' in sample && ('spotify_track_uri' in sample || 'spotify_episode_uri' in sample || 'master_metadata_track_name' in sample);
  if (looksExtended) return;
  if ('endTime' in sample && 'trackName' in sample) {
    throw new ImportError(
      'Este é o histórico simples de “Dados da conta” (cobre só 1 ano e não traz o identificador das músicas). ' +
        'Peça o “Histórico de streaming estendido” ao Spotify.',
      { code: 'wrong_export' },
    );
  }
  throw new ImportError(
    `Não reconheci o formato de “${name}”. Esperava registros com “ts” e “spotify_track_uri”; encontrei: ${keys.slice(0, 12).join(', ') || '(vazio)'}.`,
    { code: 'unrecognized_format' },
  );
}

/** Gera { name, rows } um arquivo por vez, para não segurar o histórico inteiro na memória como objetos. */
function* readFiles(buffer, uploadName) {
  const isZip = buffer.length > 4 && buffer[0] === 0x50 && buffer[1] === 0x4b && buffer[2] === 0x03 && buffer[3] === 0x04;
  if (!isZip) {
    yield { name: uploadName, rows: parseJsonRows(strFromU8(buffer), uploadName) };
    return;
  }

  let tooBig = null;
  let sawAccountData = false;
  let entries;
  try {
    entries = unzipSync(new Uint8Array(buffer.buffer, buffer.byteOffset, buffer.length), {
      filter(file) {
        if (file.name.includes('__MACOSX/')) return false;
        if (ACCOUNT_DATA_FILE.test(file.name)) sawAccountData = true;
        if (!AUDIO_FILE.test(file.name)) return false;
        if (file.originalSize > MAX_ENTRY_BYTES) {
          tooBig = file.name;
          return false;
        }
        return true;
      },
    });
  } catch {
    throw new ImportError('Não consegui abrir o .zip: o arquivo parece corrompido ou incompleto.', { code: 'bad_zip' });
  }
  if (tooBig) throw new ImportError(`O arquivo “${tooBig}” dentro do zip é grande demais.`, { code: 'too_big', status: 413 });

  const names = Object.keys(entries).sort();
  if (!names.length) {
    throw new ImportError(
      sawAccountData
        ? 'Este zip é o histórico simples de “Dados da conta” (1 ano, sem identificador das músicas). Peça o “Histórico de streaming estendido” ao Spotify.'
        : 'Não encontrei arquivos Streaming_History_Audio_*.json dentro do zip. É o “Histórico de streaming estendido”?',
      { code: sawAccountData ? 'wrong_export' : 'no_files' },
    );
  }
  for (const name of names) {
    const rows = parseJsonRows(strFromU8(entries[name]), name);
    delete entries[name]; // libera os bytes assim que virar linhas
    yield { name: name.split('/').pop(), rows };
  }
}

// --- Normalização de uma linha ------------------------------------------------------------

/** @returns {{skip: 'invalid'|'episodes'|'noTrack'|'short'} | {playedAt, trackId, trackName, artist, album, msPlayed}} */
export function normalizeRow(raw, now = Date.now()) {
  if (!raw || typeof raw !== 'object') return { skip: 'invalid' };
  const msPlayed = Number(raw.ms_played);
  if (typeof raw.ts !== 'string' || !ISO_UTC.test(raw.ts) || !Number.isFinite(msPlayed) || msPlayed < 0) return { skip: 'invalid' };
  const when = new Date(raw.ts);
  if (Number.isNaN(when.getTime()) || when.getUTCFullYear() < 2008 || when.getTime() > now + 86_400_000) return { skip: 'invalid' };

  const match = TRACK_URI.exec(typeof raw.spotify_track_uri === 'string' ? raw.spotify_track_uri : '');
  if (!match) {
    const isEpisode = raw.spotify_episode_uri || raw.episode_name || raw.audiobook_uri || raw.audiobook_title;
    return { skip: isEpisode ? 'episodes' : 'noTrack' }; // arquivo local / registro sem faixa
  }
  if (msPlayed < MIN_PLAY_MS) return { skip: 'short' };
  const trackName = str(raw.master_metadata_track_name);
  if (!trackName) return { skip: 'invalid' };

  return {
    playedAt: when.toISOString(),
    trackId: match[1],
    trackName,
    artist: str(raw.master_metadata_album_artist_name) ?? 'Artista desconhecido',
    album: str(raw.master_metadata_album_album_name),
    msPlayed: Math.round(msPlayed),
  };
}

// --- Importação -------------------------------------------------------------------------------

// Horário muito próximo de uma reprodução JÁ coletada pela API = é a mesma reprodução. A janela cobre os dois
// jeitos possíveis de o Spotify carimbar a hora (fim ou início da faixa), com 30 s de folga.
const findNearApiPlay = db.prepare(
  "SELECT 1 FROM plays WHERE track_id = ? AND played_at BETWEEN ? AND ? AND source = 'api' LIMIT 1", // usa plays_track_time
);
const apiSpan = db.prepare("SELECT MIN(played_at) AS first, MAX(played_at) AS last FROM plays WHERE source = 'api'");
const lookupTrack = db.prepare(
  `SELECT p.album_id, p.album_name, p.album_image, p.release_year, pa.artist_id, pa.artist_name
     FROM plays p
     LEFT JOIN play_artists pa ON pa.played_at = p.played_at AND pa.track_id = p.track_id AND pa.position = 0
    WHERE p.track_id = ?
    ORDER BY (p.source = 'api') DESC
    LIMIT 1`,
);
const insPlay = db.prepare(`
  INSERT OR IGNORE INTO plays
    (played_at, track_id, track_name, album_id, album_name, album_image, release_year, duration_ms, source)
  VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'import')
`);
const insPlayArtist = db.prepare(
  'INSERT OR IGNORE INTO play_artists (played_at, track_id, artist_id, artist_name, position) VALUES (?, ?, ?, ?, 0)',
);

/** O que já sabemos (IDs reais vindos da API), para ligar as linhas importadas a eles em vez de criar duplicatas. */
function loadKnown() {
  const artists = new Map(); // nameKey(artista) -> id real
  const remember = (id, name) => {
    const key = nameKey(name);
    if (key && !artists.has(key)) artists.set(key, id);
  };
  for (const r of db.prepare("SELECT artist_id AS id, MIN(artist_name) AS name FROM play_artists WHERE artist_id NOT LIKE 'imp:%' GROUP BY artist_id").all()) remember(r.id, r.name);
  for (const r of db.prepare("SELECT id, name FROM artists WHERE id NOT LIKE 'imp:%'").all()) remember(r.id, r.name);

  const albums = new Map(); // `${artista}|${álbum}` -> { id, image, year }
  for (const r of db
    .prepare(
      `SELECT p.album_id AS id, p.album_name AS name, MAX(p.album_image) AS image, MAX(p.release_year) AS year, pa.artist_name AS artist
         FROM plays p JOIN play_artists pa ON pa.played_at = p.played_at AND pa.track_id = p.track_id AND pa.position = 0
        WHERE p.album_id IS NOT NULL AND p.album_id NOT LIKE 'imp:%' AND p.album_name IS NOT NULL
        GROUP BY p.album_id`,
    )
    .all()) {
    albums.set(`${nameKey(r.artist)}|${nameKey(r.name)}`, { id: r.id, image: r.image, year: r.year });
  }
  // Período coberto pela coleta normal: fora dele não há com o que duplicar, então nem consultamos.
  // (importHistory é síncrona de ponta a ponta, então a coleta não grava nada no meio do caminho.)
  return { artists, albums, tracks: new Map(), api: apiSpan.get() };
}

/** Decide artista/álbum de uma faixa: o que já sabemos dela > o que sabemos pelo nome > ID provisório. */
function resolveMeta(r, known) {
  const cached = known.tracks.get(r.trackId);
  if (cached) return cached;

  const prior = lookupTrack.get(r.trackId);
  let artistId = prior?.artist_id ?? null;
  const artistName = prior?.artist_name ?? r.artist;
  if (!artistId) artistId = known.artists.get(nameKey(r.artist)) ?? `imp:a:${nameKey(r.artist).slice(0, 120)}`;

  let album = { id: null, name: r.album, image: null, year: null };
  if (prior?.album_id) {
    album = { id: prior.album_id, name: prior.album_name ?? r.album, image: prior.album_image, year: prior.release_year };
  } else if (r.album) {
    const key = `${nameKey(artistName)}|${nameKey(r.album)}`;
    const hit = known.albums.get(key);
    album = { id: hit?.id ?? `imp:b:${key.slice(0, 200)}`, name: r.album, image: hit?.image ?? null, year: hit?.year ?? null };
  }
  const meta = { artistId, artistName, album };
  known.tracks.set(r.trackId, meta);
  return meta;
}

function importRows(rows, known, tally) {
  for (let from = 0; from < rows.length; from += BATCH) {
    transaction(() => {
      for (const raw of rows.slice(from, from + BATCH)) {
        tally.rows++;
        const r = normalizeRow(raw);
        if (r.skip) {
          tally.skipped[r.skip]++;
          continue;
        }
        const at = Date.parse(r.playedAt);
        const lo = new Date(at - r.msPlayed - NEAR_MS).toISOString();
        const hi = new Date(at + NEAR_MS).toISOString();
        const overlapsApi = known.api.first !== null && hi >= known.api.first && lo <= known.api.last;
        if (overlapsApi && findNearApiPlay.get(r.trackId, lo, hi)) {
          tally.duplicates++;
          continue;
        }
        const meta = resolveMeta(r, known);
        const res = insPlay.run(r.playedAt, r.trackId, r.trackName, meta.album.id, meta.album.name, meta.album.image, meta.album.year, r.msPlayed);
        if (!res.changes) {
          tally.duplicates++; // mesma faixa no mesmo instante: já importada antes
          continue;
        }
        insPlayArtist.run(r.playedAt, r.trackId, meta.artistId, meta.artistName);
        tally.imported++;
        if (!tally.firstPlay || r.playedAt < tally.firstPlay) tally.firstPlay = r.playedAt;
        if (!tally.lastPlay || r.playedAt > tally.lastPlay) tally.lastPlay = r.playedAt;
      }
    });
  }
}

const newTally = () => ({ rows: 0, imported: 0, duplicates: 0, skipped: { short: 0, episodes: 0, noTrack: 0, invalid: 0 }, firstPlay: null, lastPlay: null });

/** Importa um .zip do Spotify ou um .json solto (Buffer). É seguro repetir: o que já existe é contado como duplicado. */
export function importHistory(buffer, { name: uploadName = 'arquivo.json' } = {}) {
  const known = loadKnown();
  const total = newTally();
  const files = [];

  for (const { name, rows } of readFiles(buffer, uploadName)) {
    assertRecognizable(rows, name);
    const part = newTally();
    importRows(rows, known, part);
    files.push({ name, rows: part.rows, imported: part.imported, duplicates: part.duplicates });

    total.rows += part.rows;
    total.imported += part.imported;
    total.duplicates += part.duplicates;
    for (const k of Object.keys(total.skipped)) total.skipped[k] += part.skipped[k];
    if (part.firstPlay && (!total.firstPlay || part.firstPlay < total.firstPlay)) total.firstPlay = part.firstPlay;
    if (part.lastPlay && (!total.lastPlay || part.lastPlay > total.lastPlay)) total.lastPlay = part.lastPlay;
  }

  if (total.imported > 0) {
    db.prepare("DELETE FROM kv WHERE key LIKE 'analysis:%'").run(); // as análises guardadas não incluem o que acabou de entrar
    setKv('last_import', JSON.stringify({ at: new Date().toISOString(), imported: total.imported, firstPlay: total.firstPlay, lastPlay: total.lastPlay }));
  }
  return { ...total, files };
}

export function importStatus() {
  const row = db.prepare("SELECT COUNT(*) AS plays, MIN(played_at) AS firstPlay, MAX(played_at) AS lastPlay FROM plays WHERE source = 'import'").get();
  // "pendente" = ainda vai ser tentado; "não encontrado" = já foi tentado e o Spotify não devolveu correspondência
  // (a marca fica em `artists` / `enrich_skip`). Separar evita a tela dizer "faltam N" para sempre.
  const count = (sql) => db.prepare(sql).get().n;
  const artistsBy = (marked) =>
    count(`SELECT COUNT(DISTINCT pa.artist_id) AS n FROM play_artists pa LEFT JOIN artists a ON a.id = pa.artist_id
            WHERE pa.artist_id LIKE 'imp:a:%' AND a.id IS ${marked ? 'NOT NULL' : 'NULL'}`);
  const albumsBy = (marked) =>
    count(`SELECT COUNT(DISTINCT p.album_id) AS n FROM plays p LEFT JOIN enrich_skip s ON s.id = p.album_id
            WHERE p.album_id LIKE 'imp:b:%' AND s.id IS ${marked ? 'NOT NULL' : 'NULL'}`);
  const total = count("SELECT COUNT(DISTINCT pa.artist_id) AS n FROM play_artists pa JOIN plays p ON p.played_at = pa.played_at AND p.track_id = pa.track_id WHERE p.source = 'import'");
  let lastImport = null;
  try {
    lastImport = JSON.parse(getKv('last_import') ?? 'null');
  } catch {
    /* valor antigo/corrompido: ignora */
  }
  return {
    plays: row.plays,
    firstPlay: row.firstPlay,
    lastPlay: row.lastPlay,
    artists: total,
    pendingArtists: artistsBy(false),
    unmatchedArtists: artistsBy(true),
    pendingAlbums: albumsBy(false),
    unmatchedAlbums: albumsBy(true),
    lastImport,
  };
}

/** Remove só o que foi importado; o que a coleta normal guardou fica intacto. */
export function clearImported() {
  const removed = transaction(() => {
    const n = db.prepare("DELETE FROM plays WHERE source = 'import'").run().changes; // play_artists sai junto (ON DELETE CASCADE)
    db.prepare("DELETE FROM artists WHERE id LIKE 'imp:%'").run();
    db.prepare("DELETE FROM enrich_skip WHERE id LIKE 'imp:%'").run();
    db.prepare("DELETE FROM kv WHERE key = 'last_import' OR key LIKE 'analysis:%'").run();
    return n;
  });
  return { removed };
}
