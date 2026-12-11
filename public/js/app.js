import { $, api, el, clear, toast, relTime, nf } from './ui.js';
import * as dash from './dashboard.js';
import { renderAI } from './ai.js';
import { renderImport } from './importer.js';

const views = {
  overview: dash.renderOverview,
  top: dash.renderTop,
  habits: dash.renderHabits,
  history: dash.renderHistory,
  ai: renderAI,
  import: renderImport,
};

const root = $('#view');
const tabs = $('#tabs');
let status = null;
let syncing = false;

// Outras telas (ex.: Importar) avisam quando mudam os dados, para o contador do cabeçalho acompanhar.
window.addEventListener('tracker:data-changed', async () => {
  try {
    status = await api('/api/status');
    renderTopbar();
  } catch {
    /* o cabeçalho se corrige na próxima atualização */
  }
});

function currentTab() {
  const name = location.hash.slice(1);
  return name in views ? name : 'overview';
}

async function show() {
  if (!status?.connected) return;
  const name = currentTab();
  for (const a of tabs.querySelectorAll('a')) {
    if (a.dataset.tab === name) a.setAttribute('aria-current', 'page');
    else a.removeAttribute('aria-current');
  }
  try {
    await views[name](root);
  } catch (err) {
    handleError(err);
  }
}

function handleError(err) {
  if (err.status === 401) return boot(); // sessão do Spotify caiu: volta ao login
  clear(root);
  root.append(el('section', { class: 'card' }, el('div', { class: 'empty' }, el('strong', {}, 'Algo deu errado'), err.message)));
}

// --- Cabeçalho --------------------------------------------------------------------------
function renderTopbar() {
  const right = $('#topbar-right');
  clear(right);
  if (!status?.connected) return;
  const sync = status.sync ?? {};
  right.append(
    el('span', { class: 'chip', title: sync.lastSyncError ?? '' }, `Última coleta: ${relTime(sync.lastSyncAt)} · ${nf.format(sync.totalPlays ?? 0)} reproduções`),
    el('button', { class: 'btn', type: 'button', id: 'sync-btn', disabled: syncing, onclick: runSync }, syncing ? 'Atualizando…' : 'Atualizar'),
    el('span', { class: 'chip' }, status.user?.image ? el('img', { src: status.user.image, alt: '', referrerPolicy: 'no-referrer' }) : null, el('strong', {}, status.user?.name ?? '')),
    el('button', { class: 'btn', type: 'button', onclick: logout }, 'Sair'),
  );
}

async function runSync() {
  if (syncing) return;
  syncing = true;
  renderTopbar();
  try {
    const { summary } = await api('/api/sync', { method: 'POST', body: { force: true } });
    const parts = [`${nf.format(summary.newPlays)} nova(s) reprodução(ões)`];
    const identified = [summary.artistsResolved && `${summary.artistsResolved} artista(s)`, summary.albumsResolved && `${summary.albumsResolved} álbum(ns)`].filter(Boolean);
    if (identified.length) parts.push(`${identified.join(' e ')} do histórico importado identificados`);
    if (summary.artistsFetched) parts.push(`${summary.artistsFetched} artista(s) com gênero`);
    toast(parts.join(' · '));
    if (summary.errors.length) toast(summary.errors.join(' | '), 'error');
  } catch (err) {
    if (err.status === 401) return boot();
    toast(err.message, 'error');
  } finally {
    syncing = false;
    status = await api('/api/status');
    renderTopbar();
    show();
  }
}

async function logout() {
  await api('/api/logout', { method: 'POST' });
  boot();
}

// --- Primeiro uso -------------------------------------------------------------------------
function renderSetup() {
  tabs.hidden = true;
  clear(root);
  const uri = status.redirectUri;
  if (!status.spotifyConfigured) {
    root.append(
      el('section', { class: 'card setup' },
        el('h2', {}, 'Vamos conectar ao seu Spotify'),
        el('p', { class: 'note' }, 'É preciso criar um app gratuito no painel de desenvolvedores do Spotify (uma vez só). Os dados ficam só no seu computador.'),
        el('ol', {},
          el('li', {}, 'Abra ', el('a', { href: 'https://developer.spotify.com/dashboard', target: '_blank', rel: 'noopener noreferrer' }, 'developer.spotify.com/dashboard'), ' e clique em “Create app”.'),
          el('li', {}, 'Em “Redirect URIs” coloque exatamente: ', el('code', {}, uri), ' (o Spotify não aceita “localhost”).'),
          el('li', {}, 'Em “APIs used” marque “Web API” e salve.'),
          el('li', {}, 'Copie o ', el('strong', {}, 'Client ID'), ' para o arquivo ', el('code', {}, '.env'), ' (', el('code', {}, 'SPOTIFY_CLIENT_ID=…'), ') e reinicie o app.'),
        ),
        el('p', { class: 'callout' }, 'Atenção: desde fev/2026 o modo Development do Spotify exige conta Premium e permite até 5 usuários autorizados por app.'),
        el('div', { class: 'actions' }, el('button', { class: 'btn', type: 'button', onclick: () => location.reload() }, 'Já configurei — recarregar')),
      ),
    );
    return;
  }
  root.append(
    el('section', { class: 'card setup' },
      el('h2', {}, 'Conecte sua conta do Spotify'),
      el('p', { class: 'note' }, 'Você será levado ao Spotify para autorizar a leitura do seu histórico, do seu top e a criação de playlists. O app nunca vê sua senha.'),
      el('div', { class: 'actions' }, el('a', { class: 'btn btn-primary btn-lg', href: '/auth/login' }, 'Conectar com Spotify')),
    ),
  );
}

// --- Inicialização ---------------------------------------------------------------------------
async function boot() {
  try {
    status = await api('/api/status');
  } catch (err) {
    clear(root);
    root.append(el('section', { class: 'card' }, el('div', { class: 'empty' }, el('strong', {}, 'Não consegui falar com o servidor'), err.message)));
    return;
  }
  renderTopbar();
  if (!status.connected) return renderSetup();
  tabs.hidden = false;
  await show();
  pollFirstSync();
}

// Logo após conectar, a primeira coleta roda em segundo plano: atualiza a tela quando terminar.
async function pollFirstSync() {
  if (!(status.sync?.running || !status.sync?.lastSyncAt)) return;
  for (let i = 0; i < 20; i++) {
    await new Promise((r) => setTimeout(r, 3000));
    status = await api('/api/status').catch(() => status);
    if (!status.connected) return;
    if (!status.sync?.running && status.sync?.lastSyncAt) {
      renderTopbar();
      show();
      return;
    }
  }
}

addEventListener('hashchange', show);
boot();
