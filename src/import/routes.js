import express, { Router } from 'express';
import { runSync } from '../spotify/sync.js';
import { clearImported, ImportError, importHistory, importStatus } from './history.js';

// Montado em /api/import ANTES do express.json global (que limita o corpo a 200 KB): aqui o corpo é o
// próprio arquivo, em bytes. O .zip do Spotify costuma ter alguns MB; o teto abaixo é só uma trava.
export const IMPORT_LIMIT_MB = 512;
export const importRouter = Router();

importRouter.get('/status', (_req, res) => {
  res.json(importStatus());
});

// Corpo = o .zip do Spotify (application/zip) ou um dos .json de dentro dele (application/json).
importRouter.post('/', express.raw({ type: () => true, limit: `${IMPORT_LIMIT_MB}mb` }), (req, res) => {
  if (!Buffer.isBuffer(req.body) || req.body.length === 0) {
    throw new ImportError('Nenhum arquivo recebido.', { code: 'empty' });
  }
  // O nome do arquivo só serve para mensagens de erro/resumo; é texto vindo do cliente, nunca usado em caminho de disco.
  let name = 'arquivo.json';
  try {
    name = decodeURIComponent(req.get('x-filename') ?? '').replace(/[\u0000-\u001f]/g, '').slice(0, 120) || name;
  } catch {
    /* cabeçalho malformado: fica o nome padrão */
  }
  const summary = importHistory(req.body, { name });
  // Já dispara a coleta: ela resolve os primeiros artistas (os mais ouvidos) e busca os gêneros deles.
  if (summary.imported > 0) runSync().catch(() => {});
  res.json({ summary, status: importStatus() });
});

// Remove só o que foi importado. O que a coleta normal guardou não é tocado.
importRouter.post('/clear', (_req, res) => {
  res.json({ ...clearImported(), status: importStatus() });
});
