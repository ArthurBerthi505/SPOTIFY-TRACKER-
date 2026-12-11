import { db } from '../db.js';
import * as stats from '../stats.js';
import { normalizeTitle } from '../text.js';

const SPOTIFY_RANGES = [
  ['short_term', 'últimas 4 semanas'],
  ['medium_term', 'últimos 6 meses'],
  ['long_term', 'último ano'],
];
const RANGE_LABEL = { '7d': 'últimos 7 dias', '30d': 'últimos 30 dias', '90d': 'últimos 90 dias', '365d': 'último ano', all: 'todo o histórico' };
const WEEKDAYS = ['domingo', 'segunda', 'terça', 'quarta', 'quinta', 'sexta', 'sábado'];

const join = (items, fmt) => items.map(fmt).join('; ');
const sum = (arr) => arr.reduce((a, b) => a + b, 0);

function habitLines(p) {
  const total = sum(p.byHour);
  if (!total) return '- dados insuficientes';
  const peak = p.byHour
    .map((n, h) => ({ h, n }))
    .sort((a, b) => b.n - a.n)
    .slice(0, 3)
    .map((x) => `${x.h}h`)
    .join(', ');
  const night = (sum(p.byHour.slice(22)) + sum(p.byHour.slice(0, 5))) / total;
  const weekend = (p.byWeekday[0] + p.byWeekday[6]) / total;
  const topDay = WEEKDAYS[p.byWeekday.indexOf(Math.max(...p.byWeekday))];
  const decadeTotal = sum(p.byDecade.map((d) => d.plays));
  const decades = decadeTotal ? p.byDecade.map((d) => `${d.decade}s ${Math.round((d.plays / decadeTotal) * 100)}%`).join(', ') : '';
  return [
    `- Horários de pico: ${peak}; ${Math.round(night * 100)}% das reproduções entre 22h e 5h`,
    `- Dia mais ativo: ${topDay}; ${Math.round(weekend * 100)}% das reproduções nos fins de semana`,
    decades && `- Décadas de lançamento das músicas: ${decades}`,
  ]
    .filter(Boolean)
    .join('\n');
}

/**
 * Resume o gosto do usuário em texto compacto para o prompt, a partir do que já está no
 * banco (nenhuma requisição ao Spotify).
 */
export function buildTasteProfile({ range = '90d' } = {}) {
  const overview = stats.overview(range);
  const sections = [];

  const topArtists = Object.fromEntries(SPOTIFY_RANGES.map(([key]) => [key, stats.latestTop('artists', key, 15).items]));
  const hasSpotifyTop = Object.values(topArtists).some((a) => a.length);

  if (hasSpotifyTop) {
    sections.push(
      '## Artistas favoritos (ranking oficial do Spotify; entre parênteses, os gêneros)\n' +
        SPOTIFY_RANGES.filter(([key]) => topArtists[key].length)
          .map(([key, label]) => `- ${label}: ${join(topArtists[key], (a) => (a.subtitle ? `${a.name} (${a.subtitle})` : a.name))}`)
          .join('\n'),
    );
    const tracks = stats.latestTop('tracks', 'medium_term', 25).items;
    if (tracks.length) sections.push(`## Músicas favoritas (ranking oficial, últimos 6 meses)\n${join(tracks, (t) => `${t.name} — ${t.subtitle}`)}`);
    const genres = stats
      .spotifyGenres('medium_term', 40)
      .sort((a, b) => b.artists - a.artists || b.score - a.score)
      .slice(0, 12);
    if (genres.length) sections.push(`## Gêneros dominantes no top de artistas\n${join(genres, (g) => `${g.genre} (${g.artists} artista${g.artists > 1 ? 's' : ''})`)}`);
  }

  if (overview.plays > 0) {
    const ta = stats.topArtists(range, 15);
    const tt = stats.topTracks(range, 15);
    const tg = stats.genres(range, 12);
    sections.push(
      `## Histórico coletado pelo app (${RANGE_LABEL[range] ?? range})\n` +
        `- ${overview.plays} reproduções, ${overview.artists} artistas distintos, ${overview.tracks} músicas distintas, ${Math.round(overview.minutes / 60)} horas de escuta\n` +
        `- Artistas mais tocados: ${join(ta, (a) => `${a.name} (${a.plays}x)`)}\n` +
        `- Músicas mais tocadas: ${join(tt, (t) => `${t.name} — ${t.subtitle} (${t.plays}x)`)}` +
        (tg.length ? `\n- Gêneros mais tocados: ${join(tg, (g) => `${g.genre} (${g.plays})`)}` : ''),
    );
    sections.push(`## Hábitos de escuta\n${habitLines(stats.patterns(range))}`);
  }

  const knownArtists = [
    ...new Set([...Object.values(topArtists).flat().map((a) => a.name), ...stats.topArtists('all', 40).map((a) => a.name)]),
  ].slice(0, 70);

  return { text: sections.join('\n\n'), hasData: sections.length > 0, hasSpotifyTop, overview, knownArtists };
}

const firstArtist = (names) => String(names ?? '').split(', ')[0];

/** Músicas que o usuário já conhece (histórico + top), por id e por "título|artista". */
export function knownTracks() {
  const ids = new Set();
  const keys = new Set();
  const add = (id, name, artist) => {
    if (id) ids.add(id);
    if (name) keys.add(`${normalizeTitle(name)}|${normalizeTitle(artist)}`);
  };
  for (const r of db
    .prepare(
      `SELECT DISTINCT p.track_id AS id, p.track_name AS name, pa.artist_name AS artist
         FROM plays p JOIN play_artists pa ON pa.played_at = p.played_at AND pa.track_id = p.track_id AND pa.position = 0`,
    )
    .all()) add(r.id, r.name, r.artist);
  for (const r of db.prepare("SELECT DISTINCT item_id AS id, name, subtitle FROM top_snapshots WHERE type = 'tracks'").all()) {
    add(r.id, r.name, firstArtist(r.subtitle));
  }
  return { ids, keys };
}

export const trackKey = (title, artist) => `${normalizeTitle(title)}|${normalizeTitle(artist)}`;
