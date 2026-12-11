import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync } from 'node:fs';
import { DatabaseSync } from 'node:sqlite';
import { tmpdir } from 'node:os';
import path from 'node:path';

// Um banco criado ANTES da importação (tabela plays sem a coluna `source`), com dados reais dentro.
const dbPath = path.join(mkdtempSync(path.join(tmpdir(), 'tracker-migration-')), 'old.db');
const old = new DatabaseSync(dbPath);
old.exec(`
  CREATE TABLE plays (
    played_at TEXT NOT NULL, track_id TEXT NOT NULL, track_name TEXT NOT NULL, album_id TEXT, album_name TEXT,
    album_image TEXT, release_year INTEGER, duration_ms INTEGER, PRIMARY KEY (played_at, track_id)
  );
  INSERT INTO plays (played_at, track_id, track_name, duration_ms) VALUES ('2024-01-01T00:00:00.000Z', 't1', 'Música antiga', 180000);
`);
old.close();

process.env.DB_PATH = dbPath;
const { db } = await import('../src/db.js');

test('banco antigo ganha a coluna source sem perder nada', () => {
  const cols = db.prepare('PRAGMA table_info(plays)').all().map((c) => c.name);
  assert.ok(cols.includes('source'));

  const row = db.prepare('SELECT track_name, duration_ms, source FROM plays').get();
  assert.deepEqual({ ...row }, { track_name: 'Música antiga', duration_ms: 180000, source: 'api' }, 'o que já existia é da coleta normal');

  // As demais tabelas/índices foram criados em volta da tabela antiga.
  const tables = db.prepare("SELECT name FROM sqlite_master WHERE type = 'table'").all().map((t) => t.name);
  for (const t of ['play_artists', 'artists', 'top_snapshots', 'kv', 'auth']) assert.ok(tables.includes(t), t);
});
