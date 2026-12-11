// Helpers de interface. Todo conteúdo vindo do Spotify/LLM entra no DOM via textContent
// (nunca innerHTML): nomes de músicas e textos do modelo são dados externos.

export const $ = (selector, root = document) => root.querySelector(selector);

export function el(tag, props = {}, ...children) {
  const node = document.createElement(tag);
  for (const [key, value] of Object.entries(props ?? {})) {
    if (value == null || value === false) continue;
    if (key === 'class') node.className = value;
    else if (key === 'dataset') Object.assign(node.dataset, value);
    else if (key.startsWith('on') && typeof value === 'function') node.addEventListener(key.slice(2).toLowerCase(), value);
    else if (key === 'role' || key.startsWith('aria-') || key === 'for') node.setAttribute(key, value);
    else if (key in node) node[key] = value;
    else node.setAttribute(key, value === true ? '' : value);
  }
  for (const child of children.flat(Infinity)) {
    if (child == null || child === false) continue;
    node.append(child.nodeType ? child : document.createTextNode(String(child)));
  }
  return node;
}

export const clear = (node) => node.replaceChildren();

export const nf = new Intl.NumberFormat('pt-BR');
const nf1 = new Intl.NumberFormat('pt-BR', { maximumFractionDigits: 1 });
const rtf = new Intl.RelativeTimeFormat('pt-BR', { numeric: 'auto' });

export function fmtDuration(minutes) {
  if (!minutes || minutes < 1) return '0 min';
  if (minutes < 60) return `${Math.round(minutes)} min`;
  const h = Math.floor(minutes / 60);
  const m = Math.round(minutes % 60);
  if (h < 48) return m ? `${h} h ${m} min` : `${h} h`;
  return `${nf1.format(h / 24)} dias`;
}

export function relTime(iso) {
  if (!iso) return 'nunca';
  const diff = (new Date(iso).getTime() - Date.now()) / 1000;
  const abs = Math.abs(diff);
  if (abs < 45) return 'agora mesmo';
  if (abs < 3600) return rtf.format(Math.round(diff / 60), 'minute');
  if (abs < 86400) return rtf.format(Math.round(diff / 3600), 'hour');
  return rtf.format(Math.round(diff / 86400), 'day');
}

export const fmtTime = (iso) => new Date(iso).toLocaleTimeString('pt-BR', { hour: '2-digit', minute: '2-digit' });

const dayKey = (d) => `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
export { dayKey };

export function dayHeading(iso) {
  const d = new Date(iso);
  const today = new Date();
  const yesterday = new Date(Date.now() - 86_400_000);
  if (dayKey(d) === dayKey(today)) return 'Hoje';
  if (dayKey(d) === dayKey(yesterday)) return 'Ontem';
  return d.toLocaleDateString('pt-BR', { weekday: 'long', day: '2-digit', month: 'long' });
}

export async function api(path, { method = 'GET', body } = {}) {
  const isGet = method === 'GET';
  const res = await fetch(path, {
    method,
    headers: isGet ? undefined : { 'Content-Type': 'application/json' },
    body: isGet ? undefined : JSON.stringify(body ?? {}),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) {
    const err = new Error(data.error ?? `Erro ${res.status}`);
    err.status = res.status;
    err.code = data.code;
    throw err;
  }
  return data;
}

export function toast(message, kind = 'info') {
  const node = el('div', { class: `toast ${kind}`, role: 'status' }, message);
  $('#toasts').append(node);
  setTimeout(() => node.remove(), kind === 'error' ? 9000 : 4500);
}

export const loading = (text = 'Carregando…') => el('div', { class: 'loading' }, text);

export const emptyState = (title, text) =>
  el('div', { class: 'empty' }, el('strong', {}, title), text ?? '');

/** Grupo de botões exclusivos. options: [valor, texto, desabilitado?] */
export function segmented(options, value, onChange, label) {
  return el(
    'div',
    { class: 'seg', role: 'radiogroup', 'aria-label': label },
    options.map(([val, text, disabled]) =>
      el(
        'button',
        {
          type: 'button',
          role: 'radio',
          'aria-checked': String(val === value),
          class: val === value ? 'on' : '',
          disabled: Boolean(disabled),
          onclick: () => val !== value && onChange(val),
        },
        text,
      ),
    ),
  );
}

export function cover(url) {
  return el('img', { class: 'cover', src: url ?? 'data:image/gif;base64,R0lGODlhAQABAAAAACH5BAEKAAEALAAAAAABAAEAAAICTAEAOw==', alt: '', loading: 'lazy', referrerPolicy: 'no-referrer' });
}
