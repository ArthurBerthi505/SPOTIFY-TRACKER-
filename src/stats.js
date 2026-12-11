import { db } from './db.js';
import { sinceFromRange } from './util.js';

// Offset do fuso local (o app roda na sua máquina). Em minutos, no formato aceito pelo SQLite.
const localOffset = () => `${-new Date().getTimezoneOffset()} minutes`;
const round1 = (n) => Math.round((n ?? 0) * 10) / 10;

export function overview(range) {
  const since = sinceFromRange(range);
  const row = db
    .prepare(
      `SELECT COUNT(*) AS plays, COUNT(DISTINCT track_id) AS tracks, COUNT(DISTINCT album_id) AS albums,
              COALESCE(SUM(duration_ms), 0) / 60000.0 AS minutes, MIN(played_at) AS firstPlay, MAX(played_at) AS lastPlay
         FROM plays WHERE played_at >= ?`,
    )
    .get(since);
  const artists = db
    .prepare(
      `SELECT COUNT(DISTINCT pa.artist_id) AS n FROM play_artists pa
         JOIN plays p ON p.played_at = pa.played_at AND p.track_id = pa.track_id
        WHERE p.played_at >= ?`,
    )
    .get(since).n;
  const tracking = db.prepare('SELECT MIN(played_at) AS since FROM plays').get().since;
  return {
    plays: row.plays,
    tracks: row.tracks,
    albums: row.albums,
    artists,
    minutes: Math.round(row.minutes),
    firstPlay: row.firstPlay,
    lastPlay: row.lastPlay,
    trackingSince: tracking,
  };
}

export function topArtists(range, limit = 20) {
  return db
    .prepare(
      `SELECT pa.artist_id AS id, pa.artist_name AS name, a.image_url AS image, a.genres AS genres,
              COUNT(*) AS plays, SUM(p.duration_ms) / 60000.0 AS minutes
         FROM play_artists pa
         JOIN plays p ON p.played_at = pa.played_at AND p.track_id = pa.track_id
         LEFT JOIN artists a ON a.id = pa.artist_id
        WHERE p.played_at >= ?
        GROUP BY pa.artist_id
        ORDER BY plays DESC, minutes DESC, name
        LIMIT ?`,
    )
    .all(sinceFromRange(range), limit)
    .map((r, i) => ({
      rank: i + 1,
      id: r.id,
      name: r.name,
      image: r.image,
      subtitle: JSON.parse(r.genres ?? '[]').slice(0, 3).join(', '),
      plays: r.plays,
      minutes: round1(r.minutes),
    }));
}

const artistsOfTrack = db.prepare(
  `SELECT group_concat(artist_name, ', ') AS names
     FROM (SELECT artist_name FROM play_artists WHERE track_id = ? GROUP BY artist_id ORDER BY MIN(position))`,
);

export function topTracks(range, limit = 20) {
  return db
    .prepare(
      `SELECT track_id AS id, track_name AS name, album_image AS image,
              COUNT(*) AS plays, SUM(duration_ms) / 60000.0 AS minutes
         FROM plays WHERE played_at >= ?
        GROUP BY track_id
        ORDER BY plays DESC, minutes DESC, name
        LIMIT ?`,
    )
    .all(sinceFromRange(range), limit)
    .map((r, i) => ({
      rank: i + 1,
      id: r.id,
      name: r.name,
      image: r.image,
      subtitle: artistsOfTrack.get(r.id)?.names ?? '',
      plays: r.plays,
      minutes: round1(r.minutes),
    }));
}

const primaryArtistOfAlbum = db.prepare(
  `SELECT pa.artist_name AS name FROM play_artists pa
     JOIN plays p ON p.played_at = pa.played_at AND p.track_id = pa.track_id
    WHERE p.album_id = ? AND pa.position = 0 LIMIT 1`,
);

export function topAlbums(range, limit = 20) {
  return db
    .prepare(
      `SELECT album_id AS id, album_name AS name, MAX(album_image) AS image,
              COUNT(*) AS plays, SUM(duration_ms) / 60000.0 AS minutes
         FROM plays WHERE played_at >= ? AND album_id IS NOT NULL
        GROUP BY album_id
        ORDER BY plays DESC, minutes DESC, name
        LIMIT ?`,
    )
    .all(sinceFromRange(range), limit)
    .map((r, i) => ({
      rank: i + 1,
      id: r.id,
      name: r.name,
      image: r.image,
      subtitle: primaryArtistOfAlbum.get(r.id)?.name ?? '',
      plays: r.plays,
      minutes: round1(r.minutes),
    }));
}

/** Gêneros do que você realmente ouviu (via histórico coletado). */
export function genres(range, limit = 15) {
  return db
    .prepare(
      `SELECT g.value AS genre, COUNT(DISTINCT pa.played_at || '|' || pa.track_id) AS plays
         FROM play_artists pa
         JOIN plays p ON p.played_at = pa.played_at AND p.track_id = pa.track_id
         JOIN artists a ON a.id = pa.artist_id
         JOIN json_each(a.genres) g
        WHERE p.played_at >= ?
        GROUP BY g.value
        ORDER BY plays DESC, g.value
        LIMIT ?`,
    )
    .all(sinceFromRange(range), limit);
}

const SPOTIFY_RANGES = ['short_term', 'medium_term', 'long_term'];
export const isSpotifyRange = (r) => SPOTIFY_RANGES.includes(r);

/** Último snapshot do top oficial do Spotify. */
export function latestTop(type, timeRange, limit = 50) {
  const takenAt = db
    .prepare('SELECT MAX(taken_at) AS t FROM top_snapshots WHERE type = ? AND time_range = ?')
    .get(type, timeRange).t;
  if (!takenAt) return { takenAt: null, items: [] };
  const items = db
    .prepare(
      `SELECT rank, item_id AS id, name, subtitle, image_url AS image
         FROM top_snapshots WHERE taken_at = ? AND type = ? AND time_range = ?
        ORDER BY rank LIMIT ?`,
    )
    .all(takenAt, type, timeRange, limit);
  return { takenAt, items };
}

/** Gêneros do top de artistas do Spotify, ponderados pela posição (1º vale mais). */
export function spotifyGenres(timeRange, limit = 15) {
  const takenAt = db
    .prepare("SELECT MAX(taken_at) AS t FROM top_snapshots WHERE type = 'artists' AND time_range = ?")
    .get(timeRange).t;
  if (!takenAt) return [];
  return db
    .prepare(
      `SELECT g.value AS genre, SUM(51 - t.rank) AS score, COUNT(*) AS artists
         FROM top_snapshots t
         JOIN artists a ON a.id = t.item_id
         JOIN json_each(a.genres) g
        WHERE t.taken_at = ? AND t.type = 'artists' AND t.time_range = ?
        GROUP BY g.value
        ORDER BY score DESC, g.value
        LIMIT ?`,
    )
    .all(takenAt, timeRange, limit);
}

/** Quando, e de que época, você escuta. */
export function patterns(range) {
  const since = sinceFromRange(range);
  const off = localOffset();

  const byHour = Array(24).fill(0);
  for (const r of db
    .prepare(`SELECT CAST(strftime('%H', datetime(played_at, ?)) AS INTEGER) AS h, COUNT(*) AS n FROM plays WHERE played_at >= ? GROUP BY h`)
    .all(off, since)) byHour[r.h] = r.n;

  const byWeekday = Array(7).fill(0); // 0 = domingo
  for (const r of db
    .prepare(`SELECT CAST(strftime('%w', datetime(played_at, ?)) AS INTEGER) AS d, COUNT(*) AS n FROM plays WHERE played_at >= ? GROUP BY d`)
    .all(off, since)) byWeekday[r.d] = r.n;

  // Períodos curtos: um ponto por dia. Longos (1 ano e "tudo", agora com anos de histórico importado): um por mês;
  // diário viraria ruído ilegível, e cortar o passado faria o gráfico contradizer o período escolhido.
  const monthly = range === '365d' || range === 'all';
  const series = db
    .prepare(
      `SELECT ${monthly ? "strftime('%Y-%m', datetime(played_at, ?))" : "date(datetime(played_at, ?))"} AS key, COUNT(*) AS plays
         FROM plays WHERE played_at >= ? GROUP BY key ORDER BY key`,
    )
    .all(off, since);

  const byDecade = db
    .prepare(
      `SELECT (release_year / 10) * 10 AS decade, COUNT(*) AS plays FROM plays
        WHERE played_at >= ? AND release_year IS NOT NULL GROUP BY decade ORDER BY decade`,
    )
    .all(since);

  return { byHour, byWeekday, granularity: monthly ? 'month' : 'day', series, byDecade };
}

export function recent(limit = 50) {
  return db
    .prepare(
      `SELECT p.played_at AS playedAt, p.track_id AS id, p.track_name AS name, p.album_name AS album, p.album_image AS image,
              (SELECT group_concat(artist_name, ', ')
                 FROM (SELECT artist_name FROM play_artists pa
                        WHERE pa.played_at = p.played_at AND pa.track_id = p.track_id ORDER BY position)) AS artists
         FROM plays p ORDER BY p.played_at DESC LIMIT ?`,
    )
    .all(limit);
}
