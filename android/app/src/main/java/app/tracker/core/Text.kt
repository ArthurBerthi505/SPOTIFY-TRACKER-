package app.tracker.core

import java.text.Normalizer

private val SUFFIX = Regex("""\s+[-–]\s+(?:\d{4}\s+)?(?:remaster(?:ed)?|remasterizad[oa]|single version|radio edit|mono|stereo|deluxe).*$""")
private val BRACKETS = Regex("""[(\[][^)\]]*[)\]]""")
private val MARKS = Regex("""\p{M}+""")
private val NOT_ALNUM = Regex("[^a-z0-9]+")
private val BLANKS = Regex("""\s+""")
private val FEAT = Regex("""\s+(?:feat\.?|ft\.?|featuring|with)\s+|,|&|\sx\s""", RegexOption.IGNORE_CASE)

/**
 * Normaliza títulos e artistas para comparação: minúsculas, sem acentos, sem "(feat. X)",
 * sem sufixos de remaster e sem pontuação.
 */
fun normalizeTitle(value: String?): String {
    var s = (value ?: "").lowercase()
    s = Normalizer.normalize(s, Normalizer.Form.NFD).replace(MARKS, "")
    s = s.replace(SUFFIX, "")
    s = s.replace(BRACKETS, " ")
    s = s.replace("&", " and ")
    s = s.replace(NOT_ALNUM, " ")
    return s.trim()
}

/**
 * Chave para reconhecer o MESMO nome escrito de formas levemente diferentes (acento, caixa, espaços).
 * Bem mais conservadora que [normalizeTitle]: não remove pontuação nem o que está entre parênteses,
 * porque em nomes de artista isso é parte do nome ("(G)I-DLE", "AC/DC").
 */
fun nameKey(value: String?): String =
    Normalizer.normalize(value ?: "", Normalizer.Form.NFKD)
        .replace(MARKS, "")
        .lowercase()
        .replace(BLANKS, " ")
        .trim()

/** "Artista feat. Outro, Mais Um" -> "Artista" (para montar a busca). */
fun primaryArtist(value: String?): String = (value ?: "").split(FEAT).first().trim()
