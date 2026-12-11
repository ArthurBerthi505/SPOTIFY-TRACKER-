import { api, el, clear, nf, fmtDuration, fmtTime, relTime, dayKey, dayHeading, segmented, cover, loading, emptyState } from './ui.js';
import { areaLine, columns, hbars, dataTable } from './charts.js';

const RANGE_OPTIONS = [['7d', '7 dias'], ['30d', '30 dias'], ['90d', '90 dias'], ['365d', '1 ano'], ['all', 'Tudo']];
const SPOTIFY_RANGE_OPTIONS = [['short_term', 'Últimas 4 semanas'], ['medium_term', 'Últimos 6 meses'], ['long_term', 'Último ano']];
const RANGE_DAYS = { '7d': 7, '30d': 30, '90d': 90, '365d': 365 };
const WEEKDAYS = ['Dom', 'Seg', 'Ter', 'Qua', 'Qui', 'Sex', 'Sáb'];

// Estado das escolhas do usuário (sobrevive à troca de abas).
const state = {
  range: '30d',
  top: { type: 'artists', source: 'spotify', spotifyRange: 'medium_term', trackedRange: '30d' },
  genreSource: 'spotify',
};

// Evita que uma resposta lenta de uma tela antiga sobrescreva a tela atual.
let viewToken = 0;
const newView = () => {
  const mine = ++viewToken;
  return () => mine === viewToken;
};

const tile = (label, value) => el('div', { class: 'tile' }, el('div', { class: 't-label' }, label), el('div', { class: 't-value' }, value));

function rankRows(items, { tracked }) {
  return el(
    'ol',
    { class: 'rows' },
    items.map((it) =>
      el(
        'li',
        { class: 'row' },
        el('span', { class: 'rank' }, it.rank),
        cover(it.image),
        el('div', { class: 'row-main' }, el('div', { class: 'row-title', title: it.name }, it.name), el('div', { class: 'row-sub', title: it.subtitle ?? '' }, it.subtitle ?? '')),
        tracked
          ? el('div', { class: 'row-metric' }, nf.format(it.plays), el('span', { class: 'unit' }, it.plays === 1 ? ' vez' : ' vezes'), el('div', { class: 'row-sub' }, fmtDuration(it.minutes)))
          : null,
      ),
    ),
  );
}

const periodControl = (value, onChange) => el('div', { class: 'controls' }, el('span', { class: 'label' }, 'Período'), segmented(RANGE_OPTIONS, value, onChange, 'Período'));

// --- Visão geral --------------------------------------------------------------------
const monthKey = (d) => `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}`;

/** Preenche com zero os dias (ou meses) sem reprodução, para a linha do tempo não "pular" períodos. */
function fillSeries(series, granularity, range) {
  if (!series.length) return null;
  const counts = new Map(series.map((s) => [s.key, s.plays]));
  const labels = [], values = [], titles = [];

  if (granularity === 'month') {
    const now = new Date();
    const end = new Date(now.getFullYear(), now.getMonth(), 1);
    const first = series[0].key.split('-').map(Number);
    const start = range === '365d' ? new Date(end.getFullYear(), end.getMonth() - 11, 1) : new Date(first[0], first[1] - 1, 1);
    for (const d = new Date(start); d <= end; d.setMonth(d.getMonth() + 1)) {
      labels.push(d.toLocaleDateString('pt-BR', { month: '2-digit', year: 'numeric' }));
      titles.push(d.toLocaleDateString('pt-BR', { month: 'long', year: 'numeric' }));
      values.push(counts.get(monthKey(d)) ?? 0);
    }
    return { labels, values, titles, noun: 'mês', header: 'Mês' };
  }

  const today = new Date();
  today.setHours(0, 0, 0, 0);
  const days = RANGE_DAYS[range];
  const start = days ? new Date(today.getTime() - (days - 1) * 86_400_000) : new Date(`${series[0].key}T00:00:00`);
  for (let d = new Date(start); d <= today; d.setDate(d.getDate() + 1)) {
    labels.push(d.toLocaleDateString('pt-BR', { day: '2-digit', month: '2-digit' }));
    titles.push(d.toLocaleDateString('pt-BR', { weekday: 'short', day: '2-digit', month: 'short', year: 'numeric' }));
    values.push(counts.get(dayKey(d)) ?? 0);
  }
  return { labels, values, titles, noun: 'dia', header: 'Dia' };
}

export async function renderOverview(root) {
  const alive = newView();
  clear(root);
  root.append(loading());
  const q = `range=${state.range}`;
  const [ov, patterns, topA, topT] = await Promise.all([
    api(`/api/overview?${q}`),
    api(`/api/patterns?${q}`),
    api(`/api/top/artists?source=tracked&${q}&limit=5`),
    api(`/api/top/tracks?source=tracked&${q}&limit=5`),
  ]);
  // Sem histórico ainda? Mostra o ranking oficial do Spotify para a tela não ficar vazia.
  const fallback = ov.plays === 0 && (await Promise.all([api('/api/top/artists?source=spotify&range=medium_term&limit=5'), api('/api/top/tracks?source=spotify&range=medium_term&limit=5')]));
  if (!alive()) return;

  clear(root);
  root.append(
    periodControl(state.range, (v) => { state.range = v; renderOverview(root); }),
    el('section', { class: 'tiles' }, tile('Reproduções', nf.format(ov.plays)), tile('Tempo ouvido', fmtDuration(ov.minutes)), tile('Artistas', nf.format(ov.artists)), tile('Músicas', nf.format(ov.tracks)), tile('Álbuns', nf.format(ov.albums))),
  );

  const series = fillSeries(patterns.series, patterns.granularity, state.range);
  if (series) {
    const canvas = el('canvas');
    const title = `Reproduções por ${series.noun}`;
    root.append(
      el('section', { class: 'card' }, el('div', { class: 'card-head' }, el('h2', {}, title), el('span', { class: 'sub' }, ov.trackingSince ? `Dados desde ${new Date(ov.trackingSince).toLocaleDateString('pt-BR')}` : '')), el('div', { class: 'chart-box' }, canvas), dataTable([series.header, 'Reproduções'], series.titles.map((t, i) => [t, series.values[i]]))),
    );
    areaLine(canvas, { labels: series.labels, values: series.values, titles: series.titles, unit: 'reproduções', label: title });
  } else {
    root.append(el('section', { class: 'card' }, emptyState('Ainda não há histórico coletado', 'O Spotify só informa as últimas 50 músicas; o app guarda a cada coleta. Enquanto isso, veja o seu top oficial na aba Top.')));
  }

  const listCard = (title, tracked, spotifyFallback) =>
    el('section', { class: 'card' }, el('div', { class: 'card-head' }, el('h2', {}, title), el('span', { class: 'sub' }, tracked.items.length ? '' : 'Top do Spotify · 6 meses')),
      (tracked.items.length ? tracked : spotifyFallback)?.items?.length ? rankRows((tracked.items.length ? tracked : spotifyFallback).items, { tracked: tracked.items.length > 0 }) : emptyState('Sem dados ainda'));
  root.append(el('div', { class: 'grid-2' }, listCard('Artistas mais ouvidos', topA, fallback?.[0]), listCard('Músicas mais ouvidas', topT, fallback?.[1])));
}

// --- Top ----------------------------------------------------------------------------
export async function renderTop(root) {
  const alive = newView();
  const s = state.top;
  if (s.type === 'albums') s.source = 'tracked'; // o Spotify não tem ranking oficial de álbuns
  const rerender = () => renderTop(root);

  const controls = el(
    'div',
    { class: 'controls' },
    segmented([['artists', 'Artistas'], ['tracks', 'Músicas'], ['albums', 'Álbuns']], s.type, (v) => { s.type = v; rerender(); }, 'Tipo'),
    segmented([['spotify', 'Ranking do Spotify', s.type === 'albums'], ['tracked', 'Meu histórico']], s.source, (v) => { s.source = v; rerender(); }, 'Fonte'),
    s.source === 'spotify'
      ? segmented(SPOTIFY_RANGE_OPTIONS, s.spotifyRange, (v) => { s.spotifyRange = v; rerender(); }, 'Período')
      : segmented(RANGE_OPTIONS, s.trackedRange, (v) => { s.trackedRange = v; rerender(); }, 'Período'),
  );
  clear(root);
  root.append(controls, loading());

  const range = s.source === 'spotify' ? s.spotifyRange : s.trackedRange;
  const data = await api(`/api/top/${s.type}?source=${s.source}&range=${range}&limit=50`);
  if (!alive()) return;

  const card = el('section', { class: 'card' });
  if (s.source === 'spotify') {
    card.append(el('div', { class: 'card-head' }, el('h2', {}, 'Ranking oficial do Spotify'), el('span', { class: 'sub' }, data.takenAt ? `Atualizado ${relTime(data.takenAt)}` : '')));
  } else {
    card.append(el('div', { class: 'card-head' }, el('h2', {}, 'Mais ouvidos no seu histórico'), el('span', { class: 'sub' }, 'Contagem das reproduções que o app coletou')));
  }
  card.append(
    data.items.length
      ? rankRows(data.items, { tracked: s.source === 'tracked' })
      : emptyState(s.source === 'spotify' ? 'Ranking ainda não coletado' : 'Nenhuma reprodução neste período', s.source === 'spotify' ? 'Clique em “Atualizar” no topo para buscar seu top.' : 'O histórico cresce enquanto o app está aberto.'),
  );
  root.lastElementChild.replaceWith(card);
}

// --- Gêneros e hábitos ------------------------------------------------------------------
function chartCard(title, subtitle, headerExtra) {
  const canvas = el('canvas');
  const card = el('section', { class: 'card' }, el('div', { class: 'card-head' }, el('div', {}, el('h2', {}, title), subtitle ? el('div', { class: 'sub' }, subtitle) : null), headerExtra ?? null), el('div', { class: 'chart-box' }, canvas));
  return { card, canvas };
}

export async function renderHabits(root) {
  const alive = newView();
  clear(root);
  root.append(loading());

  const spotifyGenres = state.genreSource === 'spotify';
  const [patterns, genres] = await Promise.all([
    api(`/api/patterns?range=${state.range}`),
    api(spotifyGenres ? '/api/genres?source=spotify&range=medium_term&limit=40' : `/api/genres?source=tracked&range=${state.range}&limit=12`),
  ]);
  if (!alive()) return;
  clear(root);
  root.append(periodControl(state.range, (v) => { state.range = v; renderHabits(root); }));

  // Gêneros
  const genreSwitch = segmented([['spotify', 'Top do Spotify'], ['tracked', 'Meu histórico']], state.genreSource, (v) => { state.genreSource = v; renderHabits(root); }, 'Fonte dos gêneros');
  const g = chartCard('Gêneros', spotifyGenres ? 'Artistas do seu top 50 (6 meses) em cada gênero' : 'Reproduções por gênero do artista', genreSwitch);
  root.append(g.card);
  // No top do Spotify o peso é por posição; para ficar legível, ordena pelo nº de artistas.
  const items = (spotifyGenres ? [...genres.items].sort((a, b) => b.artists - a.artists || b.score - a.score).slice(0, 12) : genres.items).map((r) => ({ name: r.genre, value: spotifyGenres ? r.artists : r.plays }));
  if (items.length) {
    const unit = spotifyGenres ? 'artistas' : 'reproduções';
    hbars(g.canvas, { labels: items.map((i) => i.name), values: items.map((i) => i.value), unit, label: 'Gêneros mais ouvidos' });
    g.card.append(dataTable(['Gênero', spotifyGenres ? 'Artistas' : 'Reproduções'], items.map((i) => [i.name, i.value])));
  } else {
    g.card.querySelector('.chart-box').replaceWith(emptyState('Sem gêneros ainda', 'Clique em “Atualizar” para buscar seu top e os gêneros dos artistas.'));
  }

  // Hábitos
  const hour = chartCard('Horário do dia', 'Quando você mais escuta');
  const week = chartCard('Dia da semana', 'Reproduções por dia');
  const decade = chartCard('Década de lançamento', 'De que época são as músicas');
  root.append(el('div', { class: 'grid-2' }, hour.card, week.card), decade.card);

  if (!patterns.byHour.some(Boolean)) {
    for (const c of [hour, week, decade]) c.card.querySelector('.chart-box').replaceWith(emptyState('Sem reproduções neste período', 'Os hábitos aparecem conforme o histórico é coletado.'));
    return;
  }
  const hours = patterns.byHour.map((_, h) => h);
  columns(hour.canvas, { labels: hours.map((h) => `${h}h`), titles: hours.map((h) => `${h}h – ${h + 1}h`), values: patterns.byHour, unit: 'reproduções', label: 'Reproduções por horário do dia' });
  hour.card.append(dataTable(['Horário', 'Reproduções'], hours.map((h) => [`${h}h`, patterns.byHour[h]])));

  columns(week.canvas, { labels: WEEKDAYS, values: patterns.byWeekday, unit: 'reproduções', label: 'Reproduções por dia da semana' });
  week.card.append(dataTable(['Dia', 'Reproduções'], WEEKDAYS.map((d, i) => [d, patterns.byWeekday[i]])));

  columns(decade.canvas, { labels: patterns.byDecade.map((d) => `${d.decade}s`), values: patterns.byDecade.map((d) => d.plays), unit: 'reproduções', label: 'Reproduções por década de lançamento' });
  decade.card.append(dataTable(['Década', 'Reproduções'], patterns.byDecade.map((d) => [`${d.decade}s`, d.plays])));
}

// --- Histórico ------------------------------------------------------------------------------
export async function renderHistory(root) {
  const alive = newView();
  clear(root);
  root.append(loading());
  const { items } = await api('/api/recent?limit=150');
  if (!alive()) return;
  clear(root);
  if (!items.length) {
    root.append(el('section', { class: 'card' }, emptyState('Nenhuma reprodução coletada ainda', 'Clique em “Atualizar” para buscar as últimas músicas que você ouviu.')));
    return;
  }
  const card = el('section', { class: 'card' }, el('div', { class: 'card-head' }, el('h2', {}, 'Tocadas recentemente'), el('span', { class: 'sub' }, `${nf.format(items.length)} mais recentes`)));
  let list = null;
  let lastDay = '';
  for (const it of items) {
    const key = dayKey(new Date(it.playedAt));
    if (key !== lastDay) {
      lastDay = key;
      card.append(el('div', { class: 'day-head' }, dayHeading(it.playedAt)));
      list = el('ol', { class: 'rows' });
      card.append(list);
    }
    list.append(
      el('li', { class: 'row hist' }, el('span', { class: 'time' }, fmtTime(it.playedAt)), cover(it.image), el('div', { class: 'row-main' }, el('div', { class: 'row-title', title: it.name }, it.name), el('div', { class: 'row-sub' }, [it.artists, it.album].filter(Boolean).join(' · '))), null),
    );
  }
  root.append(card);
}
