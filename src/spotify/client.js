import { getAccessToken } from './auth.js';

const API = 'https://api.spotify.com/v1';
const MAX_ATTEMPTS = 6;
const MAX_WAIT_S = 60;

export class SpotifyError extends Error {
  constructor(status, message, path) {
    super(message);
    this.name = 'SpotifyError';
    this.status = status;
    this.path = path;
  }
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

/**
 * Chamada autenticada à Web API do Spotify.
 * - renova o token em 401 (uma vez);
 * - respeita Retry-After em 429;
 * - repete 5xx com backoff.
 */
export async function spotify(path, { method = 'GET', query, body } = {}) {
  const url = new URL(path.startsWith('http') ? path : API + path);
  for (const [key, value] of Object.entries(query ?? {})) {
    if (value != null) url.searchParams.set(key, String(value));
  }

  let forceRefresh = false;
  let refreshedOn401 = false;

  for (let attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
    const token = await getAccessToken({ force: forceRefresh });
    forceRefresh = false;

    const res = await fetch(url, {
      method,
      headers: {
        Authorization: `Bearer ${token}`,
        ...(body ? { 'Content-Type': 'application/json' } : {}),
      },
      body: body ? JSON.stringify(body) : undefined,
    });

    if (res.ok) {
      if (res.status === 204) return null;
      const text = await res.text();
      return text ? JSON.parse(text) : null;
    }

    if (res.status === 401 && !refreshedOn401) {
      refreshedOn401 = true;
      forceRefresh = true;
      continue;
    }

    if (res.status === 429) {
      const wait = Number(res.headers.get('retry-after') ?? 1);
      if (wait > MAX_WAIT_S) {
        throw new SpotifyError(429, `Limite de requisições do Spotify atingido. Tente de novo em ${Math.ceil(wait / 60)} min.`, path);
      }
      await sleep((wait + 0.5) * 1000);
      continue;
    }

    if (res.status >= 500 && attempt < MAX_ATTEMPTS - 1) {
      await sleep(500 * 2 ** attempt);
      continue;
    }

    const err = await res.json().catch(() => null);
    throw new SpotifyError(res.status, err?.error?.message ?? res.statusText, path);
  }
  throw new SpotifyError(0, 'O Spotify não respondeu após várias tentativas.', path);
}
