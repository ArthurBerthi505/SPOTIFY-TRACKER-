import crypto from 'node:crypto';
import { config, SCOPES } from '../config.js';
import { db } from '../db.js';

const AUTHORIZE_URL = 'https://accounts.spotify.com/authorize';
const TOKEN_URL = 'https://accounts.spotify.com/api/token';
const ME_URL = 'https://api.spotify.com/v1/me';
const PENDING_TTL_MS = 10 * 60_000;
const EXPIRY_MARGIN_MS = 60_000;

export class NotAuthenticatedError extends Error {
  constructor(message = 'Não conectado ao Spotify. Faça login.') {
    super(message);
    this.name = 'NotAuthenticatedError';
    this.status = 401;
    this.code = 'not_authenticated';
  }
}

// state -> { verifier, expires }. Em memória: o login dura segundos e só há um usuário.
const pending = new Map();
const b64url = (bytes) => Buffer.from(bytes).toString('base64url');

/** Monta a URL de autorização (Authorization Code + PKCE, sem client secret). */
export function buildLoginUrl() {
  if (!config.spotifyClientId) {
    throw new Error('SPOTIFY_CLIENT_ID não configurado. Preencha o .env (veja o README).');
  }
  const now = Date.now();
  for (const [state, p] of pending) if (p.expires < now) pending.delete(state);

  const verifier = b64url(crypto.randomBytes(64));
  const challenge = b64url(crypto.createHash('sha256').update(verifier).digest());
  const state = b64url(crypto.randomBytes(16));
  pending.set(state, { verifier, expires: now + PENDING_TTL_MS });

  const url = new URL(AUTHORIZE_URL);
  url.search = new URLSearchParams({
    response_type: 'code',
    client_id: config.spotifyClientId,
    scope: SCOPES.join(' '),
    redirect_uri: config.redirectUri,
    state,
    code_challenge_method: 'S256',
    code_challenge: challenge,
  }).toString();
  return url.toString();
}

async function tokenRequest(params) {
  const res = await fetch(TOKEN_URL, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({ client_id: config.spotifyClientId, ...params }),
  });
  const json = await res.json().catch(() => ({}));
  if (!res.ok) {
    const err = new Error(json.error_description || json.error || `Erro ${res.status} no login do Spotify`);
    err.status = res.status;
    err.code = json.error;
    throw err;
  }
  return json;
}

const upsertTokens = db.prepare(`
  INSERT INTO auth (id, access_token, refresh_token, expires_at, scope)
  VALUES (1, :access_token, :refresh_token, :expires_at, :scope)
  ON CONFLICT(id) DO UPDATE SET
    access_token  = excluded.access_token,
    refresh_token = COALESCE(excluded.refresh_token, auth.refresh_token),
    expires_at    = excluded.expires_at,
    scope         = COALESCE(excluded.scope, auth.scope)
`);

function saveTokens(t) {
  upsertTokens.run({
    access_token: t.access_token,
    refresh_token: t.refresh_token ?? null, // no refresh o Spotify nem sempre devolve um novo
    expires_at: Date.now() + (t.expires_in ?? 3600) * 1000,
    scope: t.scope ?? null,
  });
}

/** Conclui o login: troca o code por tokens e guarda o perfil. */
export async function handleCallback({ code, state, error }) {
  if (error) throw new Error(error === 'access_denied' ? 'Você negou o acesso no Spotify.' : `Spotify: ${error}`);
  const entry = pending.get(state);
  pending.delete(state);
  if (!entry || entry.expires < Date.now()) {
    throw new Error('Sessão de login inválida ou expirada. Tente conectar de novo.');
  }
  if (!code) throw new Error('Resposta do Spotify sem código de autorização.');

  const tokens = await tokenRequest({
    grant_type: 'authorization_code',
    code,
    redirect_uri: config.redirectUri,
    code_verifier: entry.verifier,
  });
  saveTokens(tokens);

  const res = await fetch(ME_URL, { headers: { Authorization: `Bearer ${tokens.access_token}` } });
  if (!res.ok) {
    const body = await res.json().catch(() => null);
    throw new Error(
      `Login feito, mas o Spotify recusou ler seu perfil (${res.status}): ${body?.error?.message ?? res.statusText}. ` +
        'No modo Development é preciso conta Premium e estar entre os usuários autorizados do app.',
    );
  }
  const me = await res.json();
  db.prepare('UPDATE auth SET user_id = ?, display_name = ?, image_url = ? WHERE id = 1').run(
    me.id,
    me.display_name ?? me.id,
    me.images?.[0]?.url ?? null,
  );
}

let refreshing = null;

/** Devolve um access token válido, renovando se estiver perto de expirar. */
export async function getAccessToken({ force = false } = {}) {
  const row = db.prepare('SELECT access_token, refresh_token, expires_at FROM auth WHERE id = 1').get();
  if (!row?.refresh_token) throw new NotAuthenticatedError();
  if (!force && row.access_token && row.expires_at - Date.now() > EXPIRY_MARGIN_MS) return row.access_token;

  // Várias chamadas simultâneas compartilham a mesma renovação.
  refreshing ??= (async () => {
    try {
      const t = await tokenRequest({ grant_type: 'refresh_token', refresh_token: row.refresh_token });
      saveTokens(t);
      return t.access_token;
    } catch (err) {
      if (err.code === 'invalid_grant') {
        logout(); // autorização revogada: força novo login
        throw new NotAuthenticatedError('O Spotify revogou o acesso. Conecte novamente.');
      }
      throw err;
    } finally {
      refreshing = null;
    }
  })();
  return refreshing;
}

export function getAuthStatus() {
  const row = db
    .prepare('SELECT user_id, display_name, image_url, scope, refresh_token IS NOT NULL AS connected FROM auth WHERE id = 1')
    .get();
  if (!row?.connected) return { connected: false };
  return {
    connected: true,
    user: { id: row.user_id, name: row.display_name, image: row.image_url },
    scope: row.scope,
  };
}

/** Esquece os tokens (o histórico coletado é mantido). */
export function logout() {
  db.prepare('DELETE FROM auth WHERE id = 1').run();
}
