package it.zawardo.treni

import it.zawardo.treni.data.mapper.toTrainStatus
import it.zawardo.treni.data.remote.viaggiatreno.AndamentoTrenoDto
import it.zawardo.treni.data.remote.viaggiatreno.FermataDto
import it.zawardo.treni.domain.model.arrivoStimatoA
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Le stazioni di cui la fonte pubblica la partenza reale e mai l'arrivo.
 *
 * Trecella, sulla S5, era sempre senza l'ora d'arrivo. Gli orari sono quelli del
 * REG 24537 del 17/12/2026 come li dava ViaggiaTreno a corsa finita; Trenord per
 * la stessa corsa aveva gli stessi, buchi compresi.
 */
class ArrivoNonRilevatoTest {

    private val giorno = LocalDate.of(2026, 12, 17)
    private fun ora(testo: String): LocalDateTime = giorno.atTime(LocalTime.parse(testo))
    private fun millis(testo: String) =
        ora(testo).atZone(ZoneId.of("Europe/Rome")).toInstant().toEpochMilli()

    private fun fermata(
        nome: String,
        codice: String,
        progressivo: Int,
        tabella: Pair<String?, String?>,
        reale: Pair<String?, String?>,
        fatta: Boolean = true,
    ) = FermataDto(
        stazione = nome,
        id = codice,
        progressivo = progressivo,
        tipoFermata = "F",
        actualFermataType = if (fatta) 1 else 0,
        arrivoTeorico = tabella.first?.let(::millis),
        partenzaTeorica = tabella.second?.let(::millis),
        arrivoReale = reale.first?.let(::millis),
        partenzaReale = reale.second?.let(::millis),
    )

    private fun corsa(ritardo: Int, vararg fermate: FermataDto) = AndamentoTrenoDto(
        numeroTreno = 24537,
        categoria = "REG",
        origine = "VARESE",
        destinazione = "TREVIGLIO",
        ritardo = ritardo,
        stazioneUltimoRilevamento = "CASSANO D'ADDA",
        codiceCliente = 63,
        fermate = fermate.toList(),
    ).toTrainStatus()

    private val melzo = fermata("MELZO", "S01705", 29, "12:29" to "12:30", "12:30:30" to "12:32:30")
    private val trecella = fermata("TRECELLA", "S01706", 31, "12:36" to "12:37", null to "12:38")
    private val cassano = fermata("CASSANO D'ADDA", "S01707", 32, "12:40" to "12:41", "12:39:30" to "12:41")

    @Test
    fun `l'arrivo mai rilevato si ricava dalla partenza, e non passa per misurato`() {
        val stop = corsa(0, melzo, trecella, cassano).stops[1]
        assertEquals(ora("12:37"), stop.effectiveArrival)
        assertNull(stop.actualArrival)
    }

    @Test
    fun `dove l'arrivo e' rilevato vale quello`() {
        assertEquals(ora("12:30:30"), corsa(0, melzo, trecella, cassano).stops[0].effectiveArrival)
    }

    /** Il cambio si conta da qui: prima, a treno passato, usciva dall'orario di tabella. */
    @Test
    fun `un treno in ritardo non risulta arrivato in orario`() {
        val tardi = fermata("TRECELLA", "S01706", 31, "12:36" to "12:37", null to "12:53")
        val stato = corsa(12, melzo, tardi, cassano)
        assertEquals(ora("12:52"), stato.stops[1].effectiveArrival)
        // Il ritardo di adesso, 12, e' di un'altra stazione: li' erano 16.
        assertEquals(ora("12:52"), stato.arrivoStimatoA("S01706", ora("12:36")))
    }

    @Test
    fun `una fermata ancora da fare resta la previsione di prima`() {
        val daFare = fermata("TRECELLA", "S01706", 31, "12:36" to "12:37", null to null, fatta = false)
        val stato = corsa(4, melzo, daFare)
        assertEquals(ora("12:40"), stato.stops[1].effectiveArrival)
        assertEquals(ora("12:40"), stato.arrivoStimatoA("S01706", ora("12:36")))
    }

    /** All'origine un arrivo non esiste, e non se ne inventa uno. */
    @Test
    fun `all'origine nessun arrivo`() {
        val varese = fermata("VARESE", "S01205", 1, null to "10:42", null to "10:42:30")
        assertNull(corsa(0, varese, melzo).stops[0].effectiveArrival)
    }

    @Test
    fun `una fermata passata senza alcun rilevamento resta senza orari`() {
        val muta = fermata("TRECELLA", "S01706", 31, "12:36" to "12:37", null to null)
        assertNull(corsa(0, melzo, muta, cassano).stops[1].effectiveArrival)
    }
}
