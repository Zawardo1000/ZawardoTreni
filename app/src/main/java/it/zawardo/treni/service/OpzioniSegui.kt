package it.zawardo.treni.service

import it.zawardo.treni.domain.model.StopStatus
import it.zawardo.treni.domain.model.TrainStatus
import it.zawardo.treni.domain.model.indiceFermata
import it.zawardo.treni.ui.TrattaViaggio
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * Come si segue un treno: lo sceglie chi tocca la campanella, nel pannello che
 * si apre prima di partire. Decise con l'utente il 28/10/2026.
 */
@Serializable
data class OpzioniSegui(
    /**
     * Vero: il monitoraggio si chiude quando il treno lascia la stazione dove
     * sali, come e' sempre stato. In un viaggio vale per l'**ultimo** treno: i
     * precedenti restano seguiti fino alla loro discesa, perche' il loro ritardo
     * e' quello che decide se prendi la coincidenza.
     *
     * Falso: si segue fino a dove scendi, e a bordo i ritardi aggiornano la
     * notifica senza suonare.
     */
    val finoAllaPartenza: Boolean = true,
    /** Null: nessun avviso prima di scendere. Solo con [finoAllaPartenza] falso. */
    val avvisoDiscesa: AvvisoDiscesa? = null,
)

/**
 * «Preparati a scendere», [minuti] prima dell'arrivo **previsto** — orario di
 * tabella piu' ritardo — una volta sola. Se poi il treno rallenta non si
 * avvisa di nuovo: la previsione era quella, e un secondo avviso per la stessa
 * fermata sarebbe solo rumore.
 */
@Serializable
data class AvvisoDiscesa(
    val minuti: Int = MINUTI_PREDEFINITI,
    /** In un viaggio: un avviso prima di ogni discesa, cambi compresi. */
    val ogniDiscesa: Boolean = false,
    /** La fermata scelta, quando non e' [ogniDiscesa]: vedi [FermataDiDiscesa]. */
    val numero: String? = null,
    val stazioneRfi: String? = null,
    val stazioneNome: String = "",
    /** Orario di tabella dell'arrivo, che distingue due passaggi dalla stessa stazione. */
    val arrivoEpochSec: Long = 0L,
) {
    val arrivoNoto: LocalDateTime?
        get() = arrivoEpochSec.takeIf { it != 0L }?.let { LocalDateTime.ofEpochSecond(it, 0, ZoneOffset.UTC) }

    companion object {
        const val MINUTI_PREDEFINITI = 3
        val MINUTI_POSSIBILI = listOf(1, 2, 3, 5, 10)
    }
}

/** Una voce della tendina «scendo a»: una fermata di un treno seguito. */
data class FermataDiDiscesa(
    val numero: String,
    /** "REG 2874": in un viaggio dice di quale treno e' la fermata. */
    val treno: String,
    val stazioneRfi: String,
    val nome: String,
    val arrivo: LocalDateTime?,
) {
    fun comeAvviso(minuti: Int) = AvvisoDiscesa(
        minuti = minuti,
        numero = numero,
        stazioneRfi = stazioneRfi,
        stazioneNome = nome,
        arrivoEpochSec = arrivo?.toEpochSecond(ZoneOffset.UTC) ?: 0L,
    )
}

/**
 * Le fermate dove si puo' scendere da questa corsa: dopo la salita, fino alla
 * discesa del viaggio o, se non c'e', fino al capolinea. Solo quelle ancora da
 * fare e non soppresse — a una fermata passata o saltata non si scende — e con
 * un codice e un orario d'arrivo, senza i quali il servizio non saprebbe
 * ritrovarla ne' quando avvisare.
 */
fun fermateDiDiscesa(tratta: TrattaViaggio, status: TrainStatus): List<FermataDiDiscesa> {
    val numero = tratta.numero ?: return emptyList()
    val salita = status.indiceFermata(tratta.salitaRfi, tratta.partenzaNota)
    val discesa = status.indiceFermata(tratta.discesaRfi, tratta.arrivoNoto)
        .takeIf { it > salita } ?: status.stops.lastIndex
    return status.stops.withIndex()
        .filter { (i, f) -> i > salita && i <= discesa && f.status == StopStatus.FUTURE }
        .mapNotNull { (_, f) ->
            val codice = f.stationCode ?: return@mapNotNull null
            if (f.scheduledArrival == null && f.projectedArrival == null) return@mapNotNull null
            FermataDiDiscesa(
                numero = numero,
                treno = status.label.ifBlank { tratta.etichetta },
                stazioneRfi = codice,
                nome = f.stationName,
                arrivo = f.scheduledArrival,
            )
        }
}

private val JSON = Json { ignoreUnknownKeys = true }

fun OpzioniSegui.comeJson(): String = JSON.encodeToString(this)

fun opzioniDaJson(json: String?): OpzioniSegui =
    json?.let { runCatching { JSON.decodeFromString<OpzioniSegui>(it) }.getOrNull() } ?: OpzioniSegui()
