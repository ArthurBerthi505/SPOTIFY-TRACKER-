import { DatabaseSync } from 'node:sqlite';
import { mkdirSync } from 'node:fs';
import { dirname } from 'node:path';
import { config } from './config.js';

mkdirSync(dirname(config.dbPath), { recursive: true });

export const db = new DatabaseSync(config.dbPath);
db.exec('PRAGMA journal_mode = WAL; PRAGMA foreign_keys = ON;');

db.exec(`
  -- Uma única conta (uso pessoal): sempre a linha id = 1.
  CREATE TABLE IF NOT EXISTS auth (
    id            INTEGER PRIMARY KEY CHECK (id = 1),
    access_token  TEXT,
    refresh_token TEXT,
    expires_at    INTEGER,          -- epoch ms
    scope         TEXT,
    user_id       TEXT,
    display_name  TEXT,
    image_url     TEXT
  );

  -- Cada reprodução: coletada de /me/player/recently-played ou importada do histórico estendido.
  CREATE TABLE IF NOT EXISTS plays (
    played_at    TEXT NOT NULL,     -- ISO 8601 (UTC), vem do Spotify
    track_id     TEXT NOT NULL,
    track_name   TEXT NOT NULL,
    album_id     TEXT,              -- em linhas importadas pode ser provisório ('imp:b:...') até ser resolvido
    album_name   TEXT,
    album_image  TEXT,
    release_year INTEGER,
    duration_ms  INTEGER,           -- 'api': duração da faixa; 'import': quanto tempo foi realmente ouvida (ms_played)
    source       TEXT NOT NULL DEFAULT 'api',   -- 'api' | 'import'
    PRIMARY KEY (played_at, track_id)
  );
  -- (track_id, played_at) serve às consultas por faixa e à busca de "mesma reprodução" na importação.
  CREATE INDEX IF NOT EXISTS plays_track_time ON plays(track_id, played_at);
  DROP INDEX IF EXISTS plays_track;   -- substituído pelo acima (era só track_id)
  CREATE INDEX IF NOT EXISTS plays_album ON plays(album_id);

  -- Artistas de cada reprodução (uma faixa pode ter vários).
  CREATE TABLE IF NOT EXISTS play_artists (
    played_at   TEXT NOT NULL,
    track_id    TEXT NOT NULL,
    artist_id   TEXT NOT NULL,
    artist_name TEXT NOT NULL,
    position    INTEGER NOT NULL,   -- 0 = artista principal
    PRIMARY KEY (played_at, track_id, artist_id),
    FOREIGN KEY (played_at, track_id) REFERENCES plays(played_at, track_id) ON DELETE CASCADE
  );
  CREATE INDEX IF NOT EXISTS play_artists_artist ON play_artists(artist_id);

  -- Cache de artistas (gêneros vêm daqui; o Spotify não dá gênero por faixa).
  CREATE TABLE IF NOT EXISTS artists (
    id         TEXT PRIMARY KEY,
    name       TEXT NOT NULL,
    genres     TEXT NOT NULL DEFAULT '[]',   -- JSON array
    image_url  TEXT,
    fetched_at INTEGER NOT NULL              -- epoch ms
  );

  -- Fotografias periódicas do "top" oficial do Spotify (permite ver a evolução).
  CREATE TABLE IF NOT EXISTS top_snapshots (
    taken_at   TEXT NOT NULL,       -- ISO 8601
    type       TEXT NOT NULL,       -- 'artists' | 'tracks'
    time_range TEXT NOT NULL,       -- short_term | medium_term | long_term
    rank       INTEGER NOT NULL,    -- 1 = mais ouvido
    item_id    TEXT NOT NULL,
    name       TEXT NOT NULL,
    subtitle   TEXT,                -- artista(s) da faixa
    image_url  TEXT,
    PRIMARY KEY (taken_at, type, time_range, rank)
  );

  -- Itens importados que o Spotify não soube identificar (ex.: faixa removida do catálogo): não tentar de novo toda rodada.
  CREATE TABLE IF NOT EXISTS enrich_skip (
    id       TEXT PRIMARY KEY,
    tried_at INTEGER NOT NULL        -- epoch ms
  );

  CREATE TABLE IF NOT EXISTS kv (
    key   TEXT PRIMARY KEY,
    value TEXT
  );
`);

// Bancos criados antes da importação não têm a coluna `source`: acrescenta (tudo o que já existe veio da API).
if (!db.prepare('PRAGMA table_info(plays)').all().some((col) => col.name === 'source')) {
  db.exec("ALTER TABLE plays ADD COLUMN source TEXT NOT NULL DEFAULT 'api'");
}

const getKvStmt = db.prepare('SELECT value FROM kv WHERE key = ?');
const setKvStmt = db.prepare(
  'INSERT INTO kv (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value',
);

export const getKv = (key) => getKvStmt.get(key)?.value ?? null;
export const setKv = (key, value) => setKvStmt.run(key, String(value));

/** Executa fn dentro de uma transação (rollback se lançar erro). */
export function transaction(fn) {
  db.exec('BEGIN');
  try {
    const result = fn();
    db.exec('COMMIT');
    return result;
  } catch (err) {
    db.exec('ROLLBACK');
    throw err;
  }
}
