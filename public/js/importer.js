import { api, el, clear, nf, relTime, toast, loading } from './ui.js';

const fmtDate = (iso) => (iso ? new Date(iso).toLocaleDateString('pt-BR') : '—');
const changed = () => window.dispatchEvent(new Event('tracker:data-changed'));

let uploading = false;

/** O corpo é o próprio arquivo (zip ou json); por isso não passa pelo helper api(), que sempre manda JSON. */
async function uploadFile(file) {
  const isZip = /\.zip$/i.test(file.name);
  const res = await fetch('/api/import', {
    method: 'POST',
    headers: { 'Content-Type': isZip ? 'application/zip' : 'application/json', 'X-Filename': encodeURIComponent(file.name) },
    body: file,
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

function describe(s) {
  const parts = [`${nf.format(s.imported)} novas`];
  if (s.duplicates) parts.push(`${nf.format(s.duplicates)} já existiam`);
  const sk = s.skipped;
  const ignored = [];
  if (sk.short) ignored.push(`${nf.format(sk.short)} com menos de 30 s`);
  if (sk.episodes) ignored.push(`${nf.format(sk.episodes)} de podcast/audiolivro`);
  if (sk.noTrack) ignored.push(`${nf.format(sk.noTrack)} sem faixa (arquivo local)`);
  if (sk.invalid) ignored.push(`${nf.format(sk.invalid)} inválidas`);
  if (ignored.length) parts.push(`ignoradas: ${ignored.join(', ')}`);
  return parts.join(' · ');
}

export async function renderImport(root) {
  clear(root);
  const results = el('div', { class: 'import-results' });
  const statusBox = el('div', {}, loading());

  const input = el('input', {
    type: 'file',
    accept: '.zip,.json,application/zip,application/json',
    multiple: true,
    'aria-label': 'Escolher o arquivo do histórico estendido',
    onchange: (e) => start([...e.target.files]).then(() => { e.target.value = ''; }),
  });
  const drop = el(
    'label',
    {
      class: 'drop',
      ondragover: (e) => { e.preventDefault(); drop.classList.add('over'); },
      ondragleave: () => drop.classList.remove('over'),
      ondrop: (e) => {
        e.preventDefault();
        drop.classList.remove('over');
        start([...e.dataTransfer.files]);
      },
    },
    input,
    el('strong', {}, 'Escolha ou solte aqui o arquivo do Spotify'),
    el('span', { class: 'note' }, 'O .zip inteiro, ou os arquivos Streaming_History_Audio_*.json de dentro dele.'),
  );

  root.append(
    el('section', { class: 'card form' },
      el('div', { class: 'card-head' },
        el('h2', {}, 'Importar o histórico completo'),
        el('span', { class: 'sub' }, 'Traz anos de reproduções que a API não entrega'),
      ),
      el('p', {}, 'A API do Spotify só devolve as últimas 50 músicas. Para ter o histórico de toda a conta, peça ao Spotify o “Histórico de streaming estendido” e importe o arquivo aqui.'),
      el('details', { class: 'howto' },
        el('summary', {}, 'Como pedir o arquivo ao Spotify'),
        el('ol', { class: 'plain' },
          el('li', {}, 'No site do Spotify, nas configurações de privacidade da conta, procure “Baixar seus dados” (Download your data).'),
          el('li', {}, 'Marque “Histórico de streaming estendido” e confirme o pedido por e-mail.'),
          el('li', {}, 'O Spotify envia o link por e-mail; pode demorar. Baixe o .zip e importe aqui, sem precisar descompactar.'),
        ),
      ),
      drop,
      el('p', { class: 'note' }, 'Só entram reproduções de 30 segundos ou mais. Podcasts, audiolivros e arquivos locais ficam de fora. Pode importar de novo ou em partes: nada é duplicado. O tempo ouvido das faixas importadas é o tempo real de reprodução.'),
      results,
    ),
    statusBox,
  );

  await refreshStatus();

  async function start(files) {
    if (!files.length || uploading) return;
    uploading = true;
    drop.classList.add('busy');
    input.disabled = true;
    let anyImported = false;
    try {
      for (const file of files) {
        const row = el('div', { class: 'import-row' }, el('strong', {}, file.name), el('span', { class: 'note' }, 'Enviando e processando…'));
        results.prepend(row);
        if (!/\.(zip|json)$/i.test(file.name)) {
          row.classList.add('error');
          row.lastChild.textContent = 'Só aceito .zip ou .json.';
          continue;
        }
        try {
          const { summary } = await uploadFile(file);
          anyImported ||= summary.imported > 0;
          row.classList.add('ok');
          row.lastChild.textContent = describe(summary);
          if (summary.files.length > 1) {
            row.append(
              el('details', { class: 'table-view' },
                el('summary', {}, `${summary.files.length} arquivos dentro do zip`),
                el('ul', { class: 'plain' }, summary.files.map((f) => el('li', {}, `${f.name}: ${nf.format(f.imported)} novas, ${nf.format(f.duplicates)} já existiam`))),
              ),
            );
          }
          if (summary.imported > 0) row.append(el('span', { class: 'note' }, `Período importado: ${fmtDate(summary.firstPlay)} a ${fmtDate(summary.lastPlay)}.`));
        } catch (err) {
          if (err.status === 401) return location.reload();
          row.classList.add('error');
          row.lastChild.textContent = err.message;
        }
      }
    } finally {
      uploading = false;
      drop.classList.remove('busy');
      input.disabled = false;
    }
    if (anyImported) toast('Histórico importado. Os artistas vão sendo identificados a cada atualização.');
    changed();
    await refreshStatus();
  }

  async function refreshStatus() {
    let s;
    try {
      s = await api('/api/import/status');
    } catch (err) {
      if (err.status === 401) return location.reload();
      clear(statusBox);
      statusBox.append(el('section', { class: 'card' }, el('div', { class: 'empty' }, err.message)));
      return;
    }
    clear(statusBox);
    if (!s.plays) {
      statusBox.append(el('section', { class: 'card' }, el('div', { class: 'empty' }, el('strong', {}, 'Nada importado ainda'), 'Quando você importar, o resumo aparece aqui.')));
      return;
    }
    const resolved = s.artists - s.pendingArtists - s.unmatchedArtists;
    const pending = s.pendingArtists + s.pendingAlbums;
    const unmatched = s.unmatchedArtists + s.unmatchedAlbums;
    statusBox.append(
      el('section', { class: 'card' },
        el('div', { class: 'card-head' }, el('h2', {}, 'Dados importados'), s.lastImport ? el('span', { class: 'sub' }, `Última importação ${relTime(s.lastImport.at)}`) : null),
        el('div', { class: 'tiles' },
          tile(nf.format(s.plays), 'reproduções importadas'),
          tile(`${fmtDate(s.firstPlay)} – ${fmtDate(s.lastPlay)}`, 'período'),
          tile(`${nf.format(resolved)} de ${nf.format(s.artists)}`, 'artistas identificados'),
        ),
        pending
          ? el('p', { class: 'note' }, `Faltam ${nf.format(s.pendingArtists)} artistas e ${nf.format(s.pendingAlbums)} álbuns ganharem o identificador do Spotify (os mais ouvidos vão primeiro). Isso avança a cada coleta; clique em “Atualizar” no topo para acelerar. Gêneros, capas e anos de lançamento aparecem conforme são identificados.`)
          : el('p', { class: 'note' }, 'Tudo o que o Spotify reconheceu já está identificado.'),
        unmatched
          ? el('p', { class: 'note' }, `${nf.format(s.unmatchedArtists)} artistas e ${nf.format(s.unmatchedAlbums)} álbuns não foram encontrados no catálogo (nome diferente ou faixa removida). Eles continuam nos rankings pelo nome, sem capa nem gênero.`)
          : null,
        el('div', { class: 'form-actions' },
          el('button', { class: 'btn btn-danger', type: 'button', onclick: remove }, 'Remover dados importados'),
          el('span', { class: 'note' }, 'Remove só o que foi importado; o que o app coletou continua.'),
        ),
      ),
    );
  }

  async function remove() {
    if (!confirm('Remover todas as reproduções importadas? O que o app coletou pelo Spotify não é afetado. Você pode importar o arquivo de novo depois.')) return;
    try {
      const out = await api('/api/import/clear', { method: 'POST', body: {} });
      toast(`${nf.format(out.removed)} reproduções importadas removidas.`);
      clear(results);
      changed();
      await refreshStatus();
    } catch (err) {
      toast(err.message, 'error');
    }
  }
}

const tile = (value, label) => el('div', { class: 'tile compact' }, el('div', { class: 't-label' }, label), el('div', { class: 't-value' }, value));
