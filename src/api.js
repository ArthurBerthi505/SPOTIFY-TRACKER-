import { Router } from 'express';
import { z } from 'zod';
import { config } from './config.js';
import { analyzeProfile, cachedAnalysis } from './llm/analysis.js';
import { generatePreview } from './llm/playlist.js';
import { getAuthStatus, logout } from './spotify/auth.js';
import { createPlaylist } from './spotify/playlists.js';
import { runSync, syncStatus } from './spotify/sync.js';
import * as stats from './stats.js';
import { RANGES } from './util.js';

export const api = Router();

const rangeOf = (value, fallback = '30d') => (RANGES.includes(value) ? value : fallback);
const limitOf = (value, fallback = 20, max = 50) => Math.min(Math.max(Number.parseInt(value, 10) || fallback, 1), max);
const bad = (res, message) => res.status(400).json({ error: message });

api.get('/status', (_req, res) => {
  res.json({
    spotifyConfigured: Boolean(config.spotifyClientId),
    redirectUri: config.redirectUri,
    claudeKeyInEnv: Boolean(process.env.ANTHROPIC_API_KEY),
    claudeModel: config.claudeModel,
    sync: syncStatus(),
    ...getAuthStatus(),
  });
});

api.post('/logout', (_req, res) => {
  logout();
  res.json({ ok: true });
});

// --- Coleta -------------------------------------------------------------------
api.post('/sync', async (req, res) => {
  const summary = await runSync({ force: req.body?.force === true });
  res.json({ summary, status: syncStatus() });
});

// --- Painel (lê só do banco local; não gasta requisições do Spotify) -----------
api.get('/overview', (req, res) => {
  res.json(stats.overview(rangeOf(req.query.range)));
});

/**
 * Top de artistas / músicas / álbuns.
 *  - source=tracked (padrão): contado a partir do histórico que o app coletou;
 *  - source=spotify: o ranking oficial do Spotify (short_term | medium_term | long_term);
 *    não existe "top álbuns" oficial.
 */
api.get('/top/:type', (req, res) => {
  const { type } = req.params;
  const limit = limitOf(req.query.limit);
  if (!['artists', 'tracks', 'albums'].includes(type)) return bad(res, 'Tipo inválido.');

  if (req.query.source === 'spotify') {
    if (type === 'albums') return bad(res, 'O Spotify não tem ranking oficial de álbuns; use source=tracked.');
    const range = stats.isSpotifyRange(req.query.range) ? req.query.range : 'medium_term';
    return res.json({ source: 'spotify', range, ...stats.latestTop(type, range, limit) });
  }

  const range = rangeOf(req.query.range);
  const fn = { artists: stats.topArtists, tracks: stats.topTracks, albums: stats.topAlbums }[type];
  res.json({ source: 'tracked', range, items: fn(range, limit) });
});

api.get('/genres', (req, res) => {
  const limit = limitOf(req.query.limit, 15, 40);
  if (req.query.source === 'spotify') {
    const range = stats.isSpotifyRange(req.query.range) ? req.query.range : 'medium_term';
    return res.json({ source: 'spotify', range, items: stats.spotifyGenres(range, limit) });
  }
  const range = rangeOf(req.query.range);
  res.json({ source: 'tracked', range, items: stats.genres(range, limit) });
});

api.get('/patterns', (req, res) => {
  res.json(stats.patterns(rangeOf(req.query.range)));
});

api.get('/recent', (req, res) => {
  res.json({ items: stats.recent(limitOf(req.query.limit, 50, 200)) });
});

// --- IA (Claude) --------------------------------------------------------------------
const parseBody = (schema, body) => {
  const result = schema.safeParse(body ?? {});
  if (!result.success) throw Object.assign(new Error(result.error.issues[0]?.message ?? 'Pedido inválido.'), { status: 400 });
  return result.data;
};

const PreviewBody = z
  .object({
    mode: z.enum(['theme', 'discover']).default('theme'),
    prompt: z.string().trim().max(500, 'O pedido pode ter no máximo 500 caracteres.').default(''),
    size: z.coerce.number().int().min(5, 'Mínimo de 5 faixas.').max(40, 'Máximo de 40 faixas.').default(25),
    excludeKnown: z.boolean().optional(),
  })
  .refine((b) => b.mode === 'discover' || b.prompt.length >= 3, { message: 'Descreva o tema da playlist (mínimo de 3 caracteres).', path: ['prompt'] });

// Gera só a prévia: nada é criado na sua conta do Spotify até você confirmar.
api.post('/ai/playlist/preview', async (req, res) => {
  const body = parseBody(PreviewBody, req.body);
  res.json(await generatePreview(body));
});

const CreateBody = z.object({
  name: z.string().trim().min(1, 'Dê um nome à playlist.').max(100),
  description: z.string().max(300).default(''),
  uris: z.array(z.string()).min(1, 'A playlist precisa de ao menos uma faixa.').max(100),
  public: z.boolean().default(false),
});

api.post('/ai/playlist/create', async (req, res) => {
  const body = parseBody(CreateBody, req.body);
  res.json(await createPlaylist({ name: body.name, description: body.description, uris: body.uris, isPublic: body.public }));
});

const AnalysisBody = z.object({ range: z.enum(['30d', '90d', '365d', 'all']).default('90d'), refresh: z.boolean().default(false) });

api.get('/ai/analysis', (req, res) => {
  const range = ['30d', '90d', '365d', 'all'].includes(req.query.range) ? req.query.range : '90d';
  res.json({ result: cachedAnalysis(range) });
});

api.post('/ai/analysis', async (req, res) => {
  const body = parseBody(AnalysisBody, req.body);
  res.json({ result: await analyzeProfile(body) });
});
