import { el, nf } from './ui.js';

// Chart.js vem do <script> UMD da página.
const css = (name) => getComputedStyle(document.documentElement).getPropertyValue(name).trim();
const theme = () => ({
  series: css('--series-1'),
  grid: css('--grid'),
  axis: css('--axis'),
  text: css('--text-secondary'),
  ink: css('--text-primary'),
  surface: css('--surface-1'),
  border: css('--border'),
});

Chart.defaults.font.family = getComputedStyle(document.body).fontFamily;
Chart.defaults.font.size = 12;
const reduceMotion = matchMedia('(prefers-reduced-motion: reduce)').matches;

// Cada gráfico guarda como se constrói para ser refeito quando o tema claro/escuro muda
// (Chart.js lê cores em JS, não do CSS).
const registry = new Map();

function draw(canvas, build) {
  registry.get(canvas)?.chart.destroy();
  registry.set(canvas, { chart: new Chart(canvas, build(theme())), build });
}

matchMedia('(prefers-color-scheme: dark)').addEventListener('change', () => {
  for (const [canvas, entry] of registry) {
    entry.chart.destroy();
    if (!canvas.isConnected) registry.delete(canvas);
    else registry.set(canvas, { ...entry, chart: new Chart(canvas, entry.build(theme())) });
  }
});

const withAlpha = (hex, alpha) => {
  const n = Number.parseInt(hex.replace('#', ''), 16);
  return `rgba(${(n >> 16) & 255}, ${(n >> 8) & 255}, ${n & 255}, ${alpha})`;
};

const baseOptions = (t, extra = {}) => ({
  responsive: true,
  maintainAspectRatio: false,
  animation: { duration: reduceMotion ? 0 : 250 },
  layout: { padding: { top: 18, right: 8 } },
  plugins: {
    legend: { display: false },
    tooltip: {
      backgroundColor: t.surface,
      titleColor: t.ink,
      bodyColor: t.ink,
      borderColor: t.border,
      borderWidth: 1,
      padding: 10,
      cornerRadius: 8,
      displayColors: false,
      titleFont: { weight: '600' },
      ...extra.tooltip,
    },
  },
  ...extra.root,
});

/** Valor escrito na ponta da barra: em todas (barras horizontais) ou só no pico (colunas). */
function valueLabels({ mode, horizontal, color }) {
  return {
    id: 'valueLabels',
    afterDatasetsDraw(chart) {
      const data = chart.data.datasets[0].data;
      const max = Math.max(...data);
      if (!max) return;
      const { ctx } = chart;
      ctx.save();
      ctx.fillStyle = color;
      ctx.font = `600 12px ${Chart.defaults.font.family}`;
      chart.getDatasetMeta(0).data.forEach((bar, i) => {
        if (!data[i] || (mode === 'max' && data[i] !== max)) return;
        const text = nf.format(data[i]);
        if (horizontal) {
          ctx.textAlign = 'left';
          ctx.textBaseline = 'middle';
          ctx.fillText(text, bar.x + 6, bar.y);
        } else {
          ctx.textAlign = 'center';
          ctx.textBaseline = 'bottom';
          ctx.fillText(text, bar.x, bar.y - 4);
        }
      });
      ctx.restore();
    },
  };
}

const ellipsize = (s, n = 28) => (s.length > n ? `${s.slice(0, n - 1)}…` : s);

/** Colunas verticais (hora do dia, dia da semana, década). */
export function columns(canvas, { labels, values, unit, titles = labels, label }) {
  canvas.setAttribute('role', 'img');
  canvas.setAttribute('aria-label', label);
  draw(canvas, (t) => ({
    type: 'bar',
    data: {
      labels,
      datasets: [
        {
          data: values,
          backgroundColor: t.series,
          borderRadius: { topLeft: 4, topRight: 4 }, // arredondada só na ponta; base reta
          borderSkipped: false,
          maxBarThickness: 24,
          categoryPercentage: 0.9,
          barPercentage: 0.85,
        },
      ],
    },
    options: baseOptions(t, {
      tooltip: {
        callbacks: {
          title: (items) => titles[items[0].dataIndex],
          label: (ctx) => `${nf.format(ctx.parsed.y)} ${unit}`,
        },
      },
      root: {
        scales: {
          x: { grid: { display: false }, border: { color: t.axis }, ticks: { color: t.text, maxRotation: 0, autoSkipPadding: 8 } },
          y: { beginAtZero: true, grid: { color: t.grid, lineWidth: 1 }, border: { display: false }, ticks: { color: t.text, precision: 0, maxTicksLimit: 5 } },
        },
      },
    }),
    plugins: [valueLabels({ mode: 'max', horizontal: false, color: t.ink })],
  }));
}

/** Barras horizontais com o valor na ponta (gêneros). */
export function hbars(canvas, { labels, values, unit, label }) {
  canvas.setAttribute('role', 'img');
  canvas.setAttribute('aria-label', label);
  canvas.parentElement.style.height = `${labels.length * 30 + 28}px`;
  draw(canvas, (t) => ({
    type: 'bar',
    data: {
      labels,
      datasets: [
        {
          data: values,
          backgroundColor: t.series,
          borderRadius: { topRight: 4, bottomRight: 4 },
          borderSkipped: false,
          maxBarThickness: 20,
          categoryPercentage: 0.85,
          barPercentage: 0.9,
        },
      ],
    },
    options: baseOptions(t, {
      tooltip: { callbacks: { title: (items) => labels[items[0].dataIndex], label: (ctx) => `${nf.format(ctx.parsed.x)} ${unit}` } },
      root: {
        indexAxis: 'y',
        layout: { padding: { top: 4, right: 44 } },
        scales: {
          x: { beginAtZero: true, grid: { color: t.grid, lineWidth: 1 }, border: { display: false }, ticks: { color: t.text, precision: 0, maxTicksLimit: 5 } },
          y: { grid: { display: false }, border: { color: t.axis }, ticks: { color: t.ink, callback: (_v, i) => ellipsize(labels[i]) } },
        },
      },
    }),
    plugins: [valueLabels({ mode: 'all', horizontal: true, color: t.ink })],
  }));
}

/** Série temporal: linha de 2px, área a ~10%, mira vertical e tooltip no hover. */
export function areaLine(canvas, { labels, values, titles, unit, label }) {
  canvas.setAttribute('role', 'img');
  canvas.setAttribute('aria-label', label);
  draw(canvas, (t) => ({
    type: 'line',
    data: {
      labels,
      datasets: [
        {
          data: values,
          borderColor: t.series,
          borderWidth: 2,
          backgroundColor: withAlpha(t.series, 0.1),
          fill: true,
          tension: 0.2,
          pointRadius: 0,
          pointHoverRadius: 5,
          pointHoverBackgroundColor: t.series,
          pointHoverBorderColor: t.surface, // anel de 2px na cor da superfície
          pointHoverBorderWidth: 2,
          borderJoinStyle: 'round',
          borderCapStyle: 'round',
        },
      ],
    },
    options: baseOptions(t, {
      tooltip: {
        callbacks: {
          title: (items) => titles[items[0].dataIndex],
          label: (ctx) => `${nf.format(ctx.parsed.y)} ${unit}`,
        },
      },
      root: {
        interaction: { mode: 'index', intersect: false },
        scales: {
          x: { grid: { display: false }, border: { color: t.axis }, ticks: { color: t.text, maxRotation: 0, maxTicksLimit: 8 } },
          y: { beginAtZero: true, grid: { color: t.grid, lineWidth: 1 }, border: { display: false }, ticks: { color: t.text, precision: 0, maxTicksLimit: 5 } },
        },
      },
    }),
    plugins: [
      {
        id: 'crosshair',
        afterDraw(chart) {
          const active = chart.tooltip?.getActiveElements?.() ?? [];
          if (!active.length) return;
          const { ctx, chartArea } = chart;
          ctx.save();
          ctx.strokeStyle = t.axis;
          ctx.lineWidth = 1;
          ctx.beginPath();
          ctx.moveTo(active[0].element.x, chartArea.top);
          ctx.lineTo(active[0].element.x, chartArea.bottom);
          ctx.stroke();
          ctx.restore();
        },
      },
    ],
  }));
}

/** Alternativa em tabela para cada gráfico (acessibilidade e leitura exata). */
export function dataTable(headers, rows) {
  return el(
    'details',
    { class: 'table-view' },
    el('summary', {}, 'Ver como tabela'),
    el(
      'div',
      { class: 'table-wrap' },
      el(
        'table',
        {},
        el('thead', {}, el('tr', {}, headers.map((h) => el('th', {}, h)))),
        el('tbody', {}, rows.map((r) => el('tr', {}, r.map((c) => el('td', {}, String(c)))))),
      ),
    ),
  );
}
