import { config } from '../config.js';
import { db, getKv, setKv, transaction } from '../db.js';
import { mapPool, pickImage } from '../util.js';
import { getAuthStatus, NotAuthenticatedError } from './auth.js';
import { spotify, SpotifyError } from './client.js';
import { resolveImportedAlbums, resolveImportedArtists } from './enrich.js';

const TIME_RANGES = ['short_term', 'medium_term', 'long_term'];
const ARTIST_TTL_MS = 30 * 86_400_000;
const GENRE_FETCH_PER_SYNC = 40; // limite por rodada, para não estourar o rate limit do modo Development
const GENRE_FETCH_CONCURRENCY = 3;

const insPlay = db.prepare(`
  INSERT OR IGNORE INTO plays
    (played_at, track_id, track_name, album_id, album_name, album_image, release_year, duration_ms)
  VALUES
    (:played_at, :track_id, :track_name, :album_id, :album_name, :album_image, :release_year, :duration_ms)
`);
const insPlayArtist = db.prepare(`
  INSERT OR IGNORE INTO play_artists (played_at, track_id, artist_id, artist_name, position)
  VALUES (?, ?, ?, ?, ?)
`);
const upsertArtist = db.prepare(`
  INSERT INTO artists (id, name, genres, image_url, fetched_at)
  VALUES (:id, :name, :genres, :image_url, :fetched_at)
  ON CONFLICT(id) DO UPDATE SET
    name       = excluded.name,
    genres     = excluded.genres,
    image_url  = COALESCE(excluded.image_url, artists.image_url),
    fetched_at = excluded.fetched_at
`);
const insTop = db.prepare(`
  INSERT OR IGNORE INTO top_snapshots (taken_at, type, time_range, rank, item_id, name, subtitle, image_url)
  VALUES (?, ?, ?, ?, ?, ?, ?, ?)
`);

function saveArtist(a) {
  upsertArtist.run({
    id: a.id,
    name: a.name,
    genres: JSON.stringify(a.genres ?? []),
    image_url: pickImage(a.images),
    fetched_at: Date.now(),
  });
}

/**
 * Guarda as últimas 50 músicas tocadas. O Spotify só devolve essas 50, por isso o app
 * precisa rodar periodicamente: o que passar disso entre duas coletas se perde.
 * A chave (played_at, track_id) torna a operação idempotente.
 */
export async function syncRecentlyPlayed() {
  const data = await spotify('/me/player/recently-played', { query: { limit: 50 } });
  let added = 0;
  transaction(() => {
    for (const item of data?.items ?? []) {
      const t = item.track;
      if (!t?.id) continue; // arquivos locais não têm id
      const year = Number.parseInt(t.album?.release_date?.slice(0, 4), 10);
      const res = insPlay.run({
        played_at: item.played_at,
        track_id: t.id,
        track_name: t.name,
        album_id: t.album?.id ?? null,
        album_name: t.album?.name ?? null,
        album_image: pickImage(t.album?.images),
        release_year: Number.isFinite(year) ? year : null,
        duration_ms: t.duration_ms ?? null,
      });
      if (res.changes) added++;
      (t.artists ?? []).forEach((a, i) => {
        if (a.id) insPlayArtist.run(item.played_at, t.id, a.id, a.name, i);
      });
    }
  });
  return added;
}

/**
 * Fotografa o top oficial do Spotify (artistas e músicas × 3 janelas de tempo).
 * Uma vez por dia basta: o ranking do Spotify muda devagar. Aproveita para guardar os
 * gêneros dos artistas do top, que já vêm na resposta (economiza requisições).
 */
export async function snapshotTop({ force = false } = {}) {
  const today = new Date().toISOString().slice(0, 10);
  if (!force && getKv('top_snapshot_date') === today) return false;

  const results = [];
  for (const type of ['artists', 'tracks']) {
    for (const range of TIME_RANGES) {
      const data = await spotify(`/me/top/${type}`, { query: { time_range: range, limit: 50 } });
      results.push({ type, range, items: data?.items ?? [] });
    }
  }

  const takenAt = new Date().toISOString();
  transaction(() => {
    for (const { type, range, items } of results) {
      items.forEach((it, i) => {
        const subtitle =
          type === 'artists' ? (it.genres ?? []).slice(0, 3).join(', ') : (it.artists ?? []).map((a) => a.name).join(', ');
        const image = type === 'artists' ? pickImage(it.images) : pickImage(it.album?.images);
        insTop.run(takenAt, type, range, i + 1, it.id, it.name, subtitle, image);
        if (type === 'artists') saveArtist(it);
      });
    }
  });
  setKv('top_snapshot_date', today);
  return true;
}

/** Busca gênero/foto dos artistas que ainda não temos (ou que estão velhos). */
export async function fillArtistGenres(max = GENRE_FETCH_PER_SYNC) {
  const stale = db
    .prepare(
      `SELECT pa.artist_id AS id, MIN(pa.artist_name) AS name
         FROM play_artists pa LEFT JOIN artists a ON a.id = pa.artist_id
        WHERE (a.id IS NULL OR a.fetched_at < ?) AND pa.artist_id NOT LIKE 'imp:%' -- 'imp:' = ainda sem ID do Spotify
        GROUP BY pa.artist_id
        LIMIT ?`,
    )
    .all(Date.now() - ARTIST_TTL_MS, max);

  let fetched = 0;
  await mapPool(stale, GENRE_FETCH_CONCURRENCY, async ({ id, name }) => {
    try {
      saveArtist(await spotify(`/artists/${id}`));
      fetched++;
    } catch (err) {
      // Artista removido do catálogo: registra vazio para não tentar de novo todo dia.
      if (err instanceof SpotifyError && err.status === 404) saveArtist({ id, name, genres: [] });
      else throw err;
    }
  });
  return fetched;
}

let running = null;

/** Roda uma coleta completa. Chamadas simultâneas compartilham a mesma execução. */
export function runSync({ force = false } = {}) {
  running ??= (async () => {
    const summary = { newPlays: 0, snapshot: false, artistsResolved: 0, albumsResolved: 0, artistsFetched: 0, errors: [] };
    const steps = [
      ['músicas recentes', async () => (summary.newPlays = await syncRecentlyPlayed())],
      ['top do Spotify', async () => (summary.snapshot = await snapshotTop({ force }))],
      // Antes dos gêneros: quem ganhou ID real agora já tem o gênero buscado na mesma rodada.
      ['artistas do histórico importado', async () => (summary.artistsResolved = await resolveImportedArtists())],
      ['álbuns do histórico importado', async () => (summary.albumsResolved = await resolveImportedAlbums())],
      ['gêneros dos artistas', async () => (summary.artistsFetched = await fillArtistGenres())],
    ];
    try {
      for (const [label, step] of steps) {
        try {
          await step();
        } catch (err) {
          if (err instanceof NotAuthenticatedError) throw err;
          summary.errors.push(`${label}: ${err.message}`);
        }
      }
      setKv('last_sync_at', new Date().toISOString());
      setKv('last_sync_error', summary.errors.join(' | '));
      return summary;
    } finally {
      running = null;
    }
  })();
  return running;
}

export function syncStatus() {
  return {
    running: running !== null,
    lastSyncAt: getKv('last_sync_at'),
    lastSyncError: getKv('last_sync_error') || null,
    intervalMin: config.syncIntervalMin,
    totalPlays: db.prepare('SELECT COUNT(*) AS n FROM plays').get().n,
  };
}

/** Coleta automática enquanto o app estiver aberto. */
export function startScheduler() {
  const tick = async () => {
    if (!getAuthStatus().connected) return;
    try {
      const s = await runSync();
      if (s.errors.length) console.warn('[sync]', s.errors.join(' | '));
    } catch (err) {
      if (!(err instanceof NotAuthenticatedError)) console.error('[sync]', err.message);
    }
  };
  setTimeout(tick, 3_000);
  setInterval(tick, config.syncIntervalMin * 60_000);
}
