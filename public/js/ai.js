import { api, el, clear, nf, relTime, segmented, cover, toast, loading } from './ui.js';

const SUGGESTIONS = ['Foco total para estudar', 'Treino pesado de manhã', 'Road trip no fim de semana', 'Jantar com amigos em casa', 'Dia de chuva e café', 'Churrasco de domingo'];
const ANALYSIS_RANGES = [['30d', '30 dias'], ['90d', '90 dias'], ['365d', '1 ano'], ['all', 'Tudo']];

// Estado que sobrevive à troca de abas (o que você digitou e a última prévia).
const state = {
  section: 'theme',
  theme: { prompt: '', size: 25, excludeKnown: false },
  discover: { prompt: '', size: 25 },
  previews: { theme: null, discover: null },
  analysisRange: '90d',
};
let viewToken = 0;

const clampSize = (n) => Math.min(40, Math.max(5, Math.round(Number(n)) || 25));
// Só vira link o que realmente aponta para o Spotify.
const spotifyUrl = (url) => (typeof url === 'string' && url.startsWith('https://open.spotify.com/') ? url : null);

function showError(container, err) {
  if (err.status === 401 && err.code === 'not_authenticated') return location.reload();
  clear(container);
  container.append(el('section', { class: 'card' }, el('div', { class: 'empty' }, el('strong', {}, 'Não consegui concluir'), err.message)));
}

const field = (label, control, hint) =>
  el('label', { class: 'field' }, el('span', { class: 'field-label' }, label), control, hint ? el('span', { class: 'note' }, hint) : null);

export async function renderAI(root) {
  const mine = ++viewToken;
  clear(root);
  root.append(
    el('div', { class: 'controls' },
      segmented(
        [['theme', 'Playlist por tema'], ['discover', 'Descobrir músicas'], ['analysis', 'Análise do perfil']],
        state.section,
        (v) => { state.section = v; renderAI(root); },
        'Recurso de IA',
      ),
    ),
  );
  const body = el('div', { class: 'ai-body' });
  root.append(body);
  if (state.section === 'analysis') await renderAnalysis(body, () => mine === viewToken);
  else renderGenerator(body, state.section);
}

// --- Playlist por tema / Descobrir ------------------------------------------------------------
function renderGenerator(body, mode) {
  const s = state[mode];
  const result = el('div', { class: 'ai-result' });

  const prompt = el('textarea', {
    rows: 3,
    maxLength: 500,
    value: s.prompt,
    placeholder:
      mode === 'theme'
        ? 'Ex.: treino pesado de manhã, com rock nacional e algumas surpresas'
        : 'Ex.: mais instrumental; só artistas brasileiros; algo mais animado que o meu normal',
    oninput: (e) => { s.prompt = e.target.value; },
  });
  const size = el('input', { type: 'number', min: 5, max: 40, value: s.size, oninput: (e) => { s.size = e.target.value; } });
  const known = mode === 'theme'
    ? el('label', { class: 'check' }, el('input', { type: 'checkbox', checked: s.excludeKnown, onchange: (e) => { s.excludeKnown = e.target.checked; } }), 'Só músicas que eu ainda não ouvi')
    : null;
  const submit = el('button', { class: 'btn btn-primary', type: 'button', onclick: generate }, 'Gerar prévia');

  const chips = mode === 'theme'
    ? el('div', { class: 'chips', 'aria-label': 'Sugestões de tema' }, SUGGESTIONS.map((text) => el('button', { type: 'button', class: 'chip-btn', onclick: () => { prompt.value = text; s.prompt = text; prompt.focus(); } }, text)))
    : null;

  body.append(
    el('section', { class: 'card form' },
      el('div', { class: 'card-head' },
        el('h2', {}, mode === 'theme' ? 'Monte uma playlist com um tema' : 'Músicas novas com a sua cara'),
        el('span', { class: 'sub' }, mode === 'theme' ? 'O Claude usa o seu gosto como guia.' : 'Sugere o que combina com você e que você ainda não ouviu.'),
      ),
      field(mode === 'theme' ? 'Qual é o tema?' : 'Quer direcionar? (opcional)', prompt),
      chips,
      el('div', { class: 'form-row' }, field('Quantas faixas', size, '5 a 40'), known),
      el('div', { class: 'form-actions' }, submit, el('span', { class: 'note' }, 'Você vê uma prévia antes de criar qualquer coisa na sua conta.')),
    ),
    result,
  );

  if (state.previews[mode]) renderPreview(result, state.previews[mode], mode);

  async function generate() {
    const text = s.prompt.trim();
    if (mode === 'theme' && text.length < 3) return toast('Descreva o tema da playlist.', 'error');
    submit.disabled = true;
    submit.textContent = 'Gerando…';
    clear(result);
    result.append(loading('O Claude está montando a playlist e conferindo cada música no Spotify… isso pode levar um minuto.'));
    try {
      const preview = await api('/api/ai/playlist/preview', {
        method: 'POST',
        body: { mode, prompt: text, size: clampSize(s.size), excludeKnown: mode === 'discover' ? true : s.excludeKnown },
      });
      state.previews[mode] = preview;
      renderPreview(result, preview, mode);
    } catch (err) {
      showError(result, err);
    } finally {
      submit.disabled = false;
      submit.textContent = 'Gerar prévia';
    }
  }
}

function renderPreview(container, preview, mode) {
  clear(container);
  if (!preview.tracks.length) {
    container.append(el('section', { class: 'card' }, el('div', { class: 'empty' }, el('strong', {}, 'Nenhuma faixa encontrada'), 'Nenhuma sugestão passou pela conferência no Spotify. Tente outro tema.')));
    return;
  }

  const selected = new Set(preview.tracks.map((t) => t.uri));
  let visibility = 'private';
  const name = el('input', { type: 'text', maxLength: 100, value: preview.name, 'aria-label': 'Nome da playlist' });
  const createBtn = el('button', { class: 'btn btn-primary', type: 'button', onclick: create });
  const status = el('div', { class: 'banner', hidden: true });

  const updateCount = () => {
    createBtn.textContent = `Criar playlist no Spotify (${selected.size})`;
    createBtn.disabled = selected.size === 0;
  };

  const rows = preview.tracks.map((t) =>
    el('label', { class: 'track-row' },
      el('input', { type: 'checkbox', checked: true, onchange: (e) => { if (e.target.checked) selected.add(t.uri); else selected.delete(t.uri); updateCount(); } }),
      cover(t.image),
      el('div', { class: 'row-main' },
        el('div', { class: 'row-title', title: t.title }, t.title),
        el('div', { class: 'row-sub' }, [t.artists, t.album].filter(Boolean).join(' · ')),
        t.why ? el('div', { class: 'why' }, t.why) : null,
      ),
    ),
  );

  const st = preview.stats;
  const notes = [`${nf.format(st.found)} de ${nf.format(st.suggested)} sugestões existem no Spotify`];
  if (st.skippedKnown) notes.push(`${st.skippedKnown} que você já conhece ${st.skippedKnown === 1 ? 'foi removida' : 'foram removidas'}`);
  if (preview.tracks.length < st.requested) notes.push(`vieram ${preview.tracks.length} das ${st.requested} pedidas`);

  container.append(
    el('section', { class: 'card' },
      el('div', { class: 'card-head' }, el('h2', {}, 'Prévia'), el('span', { class: 'sub' }, `${preview.model} · ${nf.format(preview.usage.inputTokens + preview.usage.outputTokens)} tokens`)),
      field('Nome da playlist', name),
      preview.description ? el('p', { class: 'note' }, preview.description) : null,
      el('p', { class: 'note' }, `${notes.join(' · ')}.`),
      el('div', { class: 'track-list' }, rows),
      preview.unresolved.length
        ? el('details', { class: 'table-view' }, el('summary', {}, `${preview.unresolved.length} sugestão(ões) descartada(s) por não existirem no Spotify`), el('ul', { class: 'plain' }, preview.unresolved.map((u) => el('li', {}, `${u.title} — ${u.artist}`))))
        : null,
      el('div', { class: 'form-actions' },
        segmented([['private', 'Privada'], ['public', 'Pública']], visibility, (v) => { visibility = v; refreshVisibility(); }, 'Visibilidade'),
        createBtn,
      ),
      status,
    ),
  );
  updateCount();

  // A seleção Privada/Pública é refeita no próprio lugar (sem reconstruir a prévia).
  function refreshVisibility() {
    const group = container.querySelector('.seg');
    group.querySelectorAll('button').forEach((b, i) => {
      const on = (i === 0) === (visibility === 'private');
      b.classList.toggle('on', on);
      b.setAttribute('aria-checked', String(on));
    });
    group.querySelectorAll('button').forEach((b, i) => { b.onclick = () => { visibility = i === 0 ? 'private' : 'public'; refreshVisibility(); }; });
  }
  refreshVisibility();

  async function create() {
    createBtn.disabled = true;
    createBtn.textContent = 'Criando…';
    try {
      const out = await api('/api/ai/playlist/create', {
        method: 'POST',
        body: { name: name.value, description: preview.description ?? '', uris: preview.tracks.filter((t) => selected.has(t.uri)).map((t) => t.uri), public: visibility === 'public' },
      });
      const link = spotifyUrl(out.url);
      status.hidden = false;
      status.replaceChildren(`Playlist “${out.name}” criada com ${out.count} faixas (${out.public ? 'pública' : 'privada'}). `, link ? el('a', { href: link, target: '_blank', rel: 'noopener noreferrer' }, 'Abrir no Spotify') : '');
      createBtn.textContent = 'Playlist criada ✓';
      state.previews[mode] = null; // evita criar a mesma playlist duas vezes
    } catch (err) {
      if (err.status === 401 && err.code === 'not_authenticated') return location.reload();
      toast(err.message, 'error');
      updateCount();
    }
  }
}

// --- Análise do perfil ----------------------------------------------------------------------------
async function renderAnalysis(body, alive) {
  const range = state.analysisRange;
  body.append(
    el('div', { class: 'controls' }, el('span', { class: 'label' }, 'Período analisado'), segmented(ANALYSIS_RANGES, range, (v) => { state.analysisRange = v; clear(body.parentElement); renderAI(body.parentElement); }, 'Período')),
  );
  const out = el('div', { class: 'ai-result' }, loading());
  body.append(out);

  let cached;
  try {
    cached = (await api(`/api/ai/analysis?range=${range}`)).result;
  } catch (err) {
    return showError(out, err);
  }
  if (!alive()) return;

  const run = async (refresh) => {
    clear(out);
    out.append(loading('O Claude está analisando o seu perfil… isso pode levar um minuto.'));
    try {
      const { result } = await api('/api/ai/analysis', { method: 'POST', body: { range, refresh } });
      if (alive()) drawAnalysis(out, result, () => run(true));
    } catch (err) {
      if (alive()) showError(out, err);
    }
  };

  if (cached) return drawAnalysis(out, cached, () => run(true));
  clear(out);
  out.append(
    el('section', { class: 'card' },
      el('div', { class: 'empty' }, el('strong', {}, 'Descubra o que seus dados dizem sobre você'), 'O Claude lê o seu top, seus gêneros e seus horários e escreve um retrato do seu perfil de escuta.'),
      el('div', { class: 'form-actions center' }, el('button', { class: 'btn btn-primary btn-lg', type: 'button', onclick: () => run(false) }, 'Analisar meu perfil')),
    ),
  );
}

function drawAnalysis(container, result, regenerate) {
  const a = result.analysis;
  clear(container);
  container.append(
    el('section', { class: 'card analysis' },
      el('div', { class: 'card-head' },
        el('span', { class: 'sub' }, `Gerada ${relTime(result.createdAt)} · ${result.model}`),
        el('button', { class: 'btn', type: 'button', onclick: regenerate }, 'Gerar de novo'),
      ),
      el('h2', { class: 'headline' }, a.headline),
      el('p', { class: 'lead' }, a.personality),
    ),
    el('div', { class: 'grid-2' }, a.sections.map((s) => el('section', { class: 'card' }, el('h3', {}, s.title), el('p', {}, s.body)))),
    el('div', { class: 'grid-2' },
      el('section', { class: 'card' }, el('h3', {}, 'Curiosidades'), el('ul', { class: 'plain bullets' }, a.highlights.map((h) => el('li', {}, h)))),
      el('section', { class: 'card' }, el('h3', {}, 'Pontos cegos'), el('p', { class: 'note' }, 'O que combina com você e parece estar faltando.'), el('ul', { class: 'plain bullets' }, a.blind_spots.map((b) => el('li', {}, b)))),
    ),
  );
}
