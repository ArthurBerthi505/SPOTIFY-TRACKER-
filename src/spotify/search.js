import { mapPool } from '../util.js';
import { normalizeTitle, primaryArtist } from '../text.js';
import { spotify, SpotifyError } from './client.js';

// Versões que quase nunca são o que a pessoa quer numa playlist (a menos que peça).
const ALT_VERSION = /\b(live|ao vivo|remix|karaoke|karaokê|instrumental|acoustic|acústic[oa]|cover|tribute|8d|sped up|slowed|nightcore)\b/i;

const pickImage = (images) => images?.[1]?.url ?? images?.[0]?.url ?? null;

/**
 * Escolhe, entre os resultados da busca, a faixa que corresponde ao que o Claude sugeriu.
 * É a barreira contra músicas inventadas: exige o mesmo artista E um título parecido.
 */
export function pickBest(items, { title, artist }) {
  const wantedTitle = normalizeTitle(title);
  const wantedArtist = normalizeTitle(primaryArtist(artist));
  if (!wantedTitle || !wantedArtist) return null;

  let best = null;
  let bestScore = 0;
  for (const item of items ?? []) {
    const names = (item.artists ?? []).map((a) => normalizeTitle(a.name)).filter((n) => n.length >= 2);
    if (!names.some((n) => n === wantedArtist || n.includes(wantedArtist) || wantedArtist.includes(n))) continue;

    const got = normalizeTitle(item.name);
    let score = 0;
    if (got === wantedTitle) score = 3;
    else if (got.startsWith(wantedTitle) || wantedTitle.startsWith(got)) score = 2;
    else if (Math.min(got.length, wantedTitle.length) >= 4 && (got.includes(wantedTitle) || wantedTitle.includes(got))) score = 1;
    if (!score) continue;

    if (ALT_VERSION.test(item.name) && !ALT_VERSION.test(title)) score -= 1.5;
    if (score > bestScore) {
      best = item;
      bestScore = score;
    }
  }
  return best;
}

const clean = (s) => String(s).replace(/["']/g, ' ').replace(/\s+/g, ' ').trim();

async function search(q) {
  // O Spotify reduziu o limite do /search para 10 (padrão 5) em fev/2026.
  const data = await spotify('/search', { query: { q, type: 'track', limit: 5 } });
  return data?.tracks?.items ?? [];
}

const toTrack = (item) => ({
  id: item.id,
  uri: item.uri,
  title: item.name,
  artistList: (item.artists ?? []).map((a) => a.name),
  artists: (item.artists ?? []).map((a) => a.name).join(', '),
  album: item.album?.name ?? '',
  image: pickImage(item.album?.images),
  durationMs: item.duration_ms ?? null,
});

/** Procura uma faixa no Spotify; null se não existir (ou não for confiável). */
export async function findTrack({ title, artist }) {
  const main = clean(primaryArtist(artist));
  let item = pickBest(await search(`track:"${clean(title)}" artist:"${main}"`), { title, artist });
  if (!item) item = pickBest(await search(`${clean(title)} ${main}`), { title, artist });
  return item ? toTrack(item) : null;
}

/** Resolve vários candidatos com poucas chamadas simultâneas (o rate limit do Spotify é apertado). */
export function resolveTracks(candidates, concurrency = 4) {
  return mapPool(candidates, concurrency, async (c) => {
    try {
      return await findTrack(c);
    } catch (err) {
      // Uma busca ruim não derruba a playlist inteira; limite estourado e login caído sim.
      if (err instanceof SpotifyError && (err.status === 400 || err.status === 404)) return null;
      throw err;
    }
  });
}

let savedCache = { at: 0, ids: new Set() };

/** IDs das músicas salvas na biblioteca (até 1000 mais recentes), com cache de 10 min. */
export async function getSavedTrackIds({ maxPages = 20 } = {}) {
  if (Date.now() - savedCache.at < 10 * 60_000) return savedCache.ids;
  const ids = new Set();
  let path = '/me/tracks';
  let query = { limit: 50 };
  for (let page = 0; page < maxPages; page++) {
    const data = await spotify(path, { query });
    for (const it of data?.items ?? []) if (it.track?.id) ids.add(it.track.id);
    if (!data?.next) break;
    path = data.next;
    query = undefined;
  }
  savedCache = { at: Date.now(), ids };
  return ids;
}
