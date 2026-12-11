const port = Number(process.env.PORT ?? 8888);

export const config = {
  port,
  // Só escuta no loopback: o app guarda o token do Spotify e não deve ser exposto na rede.
  host: '127.0.0.1',
  spotifyClientId: (process.env.SPOTIFY_CLIENT_ID ?? '').trim(),
  redirectUri: process.env.SPOTIFY_REDIRECT_URI ?? `http://127.0.0.1:${port}/callback`,
  claudeModel: process.env.CLAUDE_MODEL ?? 'claude-opus-5-5',
  dbPath: process.env.DB_PATH ?? 'data/tracker.db',
  syncIntervalMin: Math.max(5, Number(process.env.SYNC_INTERVAL_MIN ?? 15)),
};

// Escopos mínimos para o que o app faz: ler perfil de escuta e criar playlists.
export const SCOPES = [
  'user-top-read', // top artistas/músicas
  'user-read-recently-played', // histórico recente
  'user-library-read', // músicas/álbuns salvos (para não recomendar o que você já tem)
  'user-follow-read', // artistas que você segue
  'playlist-read-private', // listar suas playlists
  'playlist-modify-private', // criar/alterar playlists privadas
  'playlist-modify-public', // criar/alterar playlists públicas
];
