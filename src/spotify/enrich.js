import { db, transaction } from '../db.js';
import { nameKey } from '../text.js';
import { mapPool, pickImage } from '../util.js';
import { spotify, SpotifyError } from './client.js';

/**
 * Troca os IDs provisórios das reproduções importadas ('imp:a:...' artista, 'imp:b:...' álbum) pelos IDs reais.
 *
 * O histórico estendido só traz nomes. Para cada artista pendente (os MAIS OUVIDOS primeiro) pegamos a faixa
 * dele que mais tocou e consultamos GET /tracks/{id}: a resposta traz os IDs reais de artista e álbum, a capa
 * e a data de lançamento. Uma requisição por artista, não por faixa. Com o ID real, os gêneros vêm pelo
 * caminho de sempre (fillArtistGenres) e o artista se junta ao que a coleta normal já conhecia.
 */

const ENRICH_PER_SYNC = 40; // o Spotify não publica o rate limit do modo Development: vamos devagar
const ALBUMS_PER_SYNC = 30;
const CONCURRENCY = 2;
const RETRY_MS = 14 * 86_400_000; // artista que não deu match é tentado de novo só depois de um tempo

const pendingArtists = db.prepare(`
  SELECT pa.artist_id AS id, MIN(pa.artist_name) AS name, COUNT(*) AS plays
    FROM play_artists pa LEFT JOIN artists a ON a.id = pa.artist_id
   WHERE pa.artist_id LIKE 'imp:a:%' AND (a.id IS NULL OR a.fetched_at < ?)
   GROUP BY pa.artist_id
   ORDER BY plays DESC, pa.artist_id
   LIMIT ?
`);
const topTrackOf = db.prepare(
  'SELECT track_id FROM play_artists WHERE artist_id = ? GROUP BY track_id ORDER BY COUNT(*) DESC, track_id LIMIT 1',
);
const albumOfTrack = db.prepare("SELECT album_id FROM plays WHERE track_id = ? AND album_id LIKE 'imp:b:%' LIMIT 1");
const markUnresolved = db.prepare(
  "INSERT OR REPLACE INTO artists (id, name, genres, image_url, fetched_at) VALUES (?, ?, '[]', NULL, ?)",
);

const pendingAlbums = db.prepare(`
  SELECT p.album_id AS id, COUNT(*) AS plays
    FROM plays p LEFT JOIN enrich_skip s ON s.id = p.album_id
   WHERE p.album_id LIKE 'imp:b:%' AND (s.id IS NULL OR s.tried_at < ?)
   GROUP BY p.album_id
   ORDER BY plays DESC, p.album_id
   LIMIT ?
`);
const topTrackOfAlbum = db.prepare(
  'SELECT track_id FROM plays WHERE album_id = ? GROUP BY track_id ORDER BY COUNT(*) DESC, track_id LIMIT 1',
);
const markSkipped = db.prepare('INSERT OR REPLACE INTO enrich_skip (id, tried_at) VALUES (?, ?)');

/** O álbum inteiro migra junto (todas as faixas dele), para o ranking de álbuns não se dividir em dois. */
function migrateAlbum(syntheticId, album) {
  const year = Number.parseInt(album.release_date?.slice(0, 4), 10);
  db.prepare(
    'UPDATE plays SET album_id = ?, album_image = COALESCE(?, album_image), release_year = COALESCE(release_year, ?) WHERE album_id = ?',
  ).run(album.id, pickImage(album.images), Number.isFinite(year) ? year : null, syntheticId);
}

/** Faixa removida do catálogo (404) ou id inválido (400) não é erro da rodada: o item só fica sem identificar. */
async function fetchTrack(trackId) {
  if (!trackId) return null;
  try {
    return await spotify(`/tracks/${trackId}`);
  } catch (err) {
    if (err instanceof SpotifyError && (err.status === 404 || err.status === 400)) return null;
    throw err;
  }
}

function applyMatch({ syntheticId, realId, track }) {
  transaction(() => {
    db.prepare('UPDATE OR IGNORE play_artists SET artist_id = ? WHERE artist_id = ?').run(realId, syntheticId);
    db.prepare('DELETE FROM play_artists WHERE artist_id = ?').run(syntheticId); // sobras que já existiam com o ID real

    const synthAlbum = albumOfTrack.get(track.id)?.album_id;
    if (synthAlbum && track.album?.id) migrateAlbum(synthAlbum, track.album);
  });
}

/** @returns {Promise<number>} quantos artistas ganharam ID real nesta rodada */
export async function resolveImportedArtists(max = ENRICH_PER_SYNC) {
  const pending = pendingArtists.all(Date.now() - RETRY_MS, max);
  let resolved = 0;

  await mapPool(pending, CONCURRENCY, async ({ id, name }) => {
    const track = await fetchTrack(topTrackOf.get(id)?.track_id);

    // O export traz o artista DO ÁLBUM; a faixa pode listá-lo entre os artistas ou só no álbum.
    const wanted = nameKey(name);
    const candidates = [...(track?.artists ?? []), ...(track?.album?.artists ?? [])];
    const hit = candidates.find((a) => a?.id && nameKey(a.name) === wanted);

    if (hit) {
      applyMatch({ syntheticId: id, realId: hit.id, track });
      resolved++;
    } else {
      markUnresolved.run(id, name, Date.now()); // sem match: segue provisório e não gasta requisição de novo por um tempo
    }
  });
  return resolved;
}

/**
 * Os álbuns que sobraram com ID provisório (o passo dos artistas só resolve o álbum da faixa que consultou).
 * Dá capa e ano aos demais: sem isso, "Músicas mais ouvidas" fica sem capa e o gráfico de décadas, incompleto.
 * @returns {Promise<number>} quantos álbuns ganharam ID real nesta rodada
 */
export async function resolveImportedAlbums(max = ALBUMS_PER_SYNC) {
  const pending = pendingAlbums.all(Date.now() - RETRY_MS, max);
  let resolved = 0;

  await mapPool(pending, CONCURRENCY, async ({ id }) => {
    const track = await fetchTrack(topTrackOfAlbum.get(id)?.track_id);
    if (track?.album?.id) {
      transaction(() => migrateAlbum(id, track.album));
      resolved++;
    } else {
      markSkipped.run(id, Date.now());
    }
  });
  return resolved;
}
