import { spotify } from './client.js';

const TRACK_URI = /^spotify:track:[A-Za-z0-9]{22}$/;

/** Cria uma playlist na conta do usuário e adiciona as faixas (em lotes de 100). */
export async function createPlaylist({ name, description = '', uris, isPublic = false }) {
  const title = String(name ?? '').trim().slice(0, 100);
  if (!title) throw Object.assign(new Error('Dê um nome à playlist.'), { status: 400 });
  if (!Array.isArray(uris) || !uris.length) throw Object.assign(new Error('A playlist precisa de ao menos uma faixa.'), { status: 400 });
  if (uris.length > 100 || !uris.every((u) => TRACK_URI.test(u))) {
    throw Object.assign(new Error('Lista de faixas inválida.'), { status: 400 });
  }
  const unique = [...new Set(uris)];

  // POST /me/playlists e POST /playlists/{id}/items: os caminhos vigentes após fev/2026.
  const playlist = await spotify('/me/playlists', {
    method: 'POST',
    body: { name: title, description: String(description).slice(0, 300), public: Boolean(isPublic) },
  });
  for (let i = 0; i < unique.length; i += 100) {
    await spotify(`/playlists/${playlist.id}/items`, { method: 'POST', body: { uris: unique.slice(i, i + 100) } });
  }
  return { id: playlist.id, name: playlist.name ?? title, url: playlist.external_urls?.spotify ?? null, count: unique.length, public: Boolean(isPublic) };
}
