/**
 * Executa fn para cada item com no máximo `limit` chamadas simultâneas.
 * Preserva a ordem dos resultados. Se fn lançar, interrompe a fila e propaga o primeiro erro.
 */
export async function mapPool(items, limit, fn) {
  const results = new Array(items.length);
  let next = 0;
  let failure = null;

  async function worker() {
    while (!failure) {
      const i = next++;
      if (i >= items.length) return;
      try {
        results[i] = await fn(items[i], i);
      } catch (err) {
        failure ??= err;
      }
    }
  }

  await Promise.all(Array.from({ length: Math.min(limit, items.length) }, worker));
  if (failure) throw failure;
  return results;
}

/** Converte "7d" | "30d" | ... | "all" em um instante ISO de corte (ou o menor possível). */
export function sinceFromRange(range = '30d') {
  const days = { '7d': 7, '30d': 30, '90d': 90, '365d': 365 }[range];
  if (!days) return '0000-01-01T00:00:00.000Z'; // "all"
  return new Date(Date.now() - days * 86_400_000).toISOString();
}

export const RANGES = ['7d', '30d', '90d', '365d', 'all'];

/** Imagem de tamanho médio (300px) de uma lista de capas do Spotify. */
export const pickImage = (images) => images?.[1]?.url ?? images?.[0]?.url ?? null;
