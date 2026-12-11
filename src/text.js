/**
 * Normaliza títulos/artistas para comparação: minúsculas, sem acentos, sem "(feat. X)",
 * sem sufixos de remaster e sem pontuação.
 */
export function normalizeTitle(value = '') {
  return String(value)
    .toLowerCase()
    .normalize('NFD')
    .replace(/[̀-ͯ]/g, '')
    .replace(/\s+[-–]\s+(?:\d{4}\s+)?(?:remaster(?:ed)?|remasterizad[oa]|single version|radio edit|mono|stereo|deluxe).*$/, '')
    .replace(/[([][^)\]]*[)\]]/g, ' ')
    .replace(/&/g, ' and ')
    .replace(/[^a-z0-9]+/g, ' ')
    .trim();
}

/**
 * Chave para reconhecer o MESMO nome escrito de formas levemente diferentes (acento, caixa, espaços).
 * Bem mais conservadora que normalizeTitle: não remove pontuação nem trechos entre parênteses,
 * porque em nomes de artista isso é parte do nome ("(G)I-DLE", "AC/DC").
 */
export const nameKey = (value = '') =>
  String(value ?? '')
    .normalize('NFKD')
    .replace(/\p{M}/gu, '')
    .toLowerCase()
    .replace(/\s+/g, ' ')
    .trim();

/** "Artista feat. Outro, Mais Um" -> "Artista" (para montar a busca). */
export const primaryArtist = (value = '') => String(value).split(/\s+(?:feat\.?|ft\.?|featuring|with)\s+|,|&|\sx\s/i)[0].trim();
