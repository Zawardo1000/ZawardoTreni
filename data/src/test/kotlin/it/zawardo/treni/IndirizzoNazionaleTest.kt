package it.zawardo.treni

import it.zawardo.treni.data.remote.NetworkModule
import it.zawardo.treni.data.repository.JourneyRepository
import it.zawardo.treni.data.repository.TrenordRepository
import it.zawardo.treni.domain.model.DataSource
import it.zawardo.treni.domain.model.Station
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.time.LocalDate

/**
 * Il doppio indirizzo, provato dove conta: sulla ricerca nazionale.
 *
 * Una stazione di un'altra rete ha un `locationId` sintetico, che Le Frecce non
 * conosce: da sola non si instrada. Con l'[Station.idNazionale] della sua gemella
 * le soluzioni tornano. E' la conferma end-to-end di [Station.perNazionale].
 */
class IndirizzoNazionaleTest {

    private val trenord = TrenordRepository(NetworkModule.trenordApi, NetworkModule.json)
    private val journeys = JourneyRepository(NetworkModule.lefrecceApi, trenord)
    private val soloRfi = setOf(DataSource.TRENITALIA)
    private val quando = LocalDate.now().plusDays(1).atTime(8, 0)

    /**
     * Sorrento-EAV, il caso da cui e' nato: il bus+Freccia era sparito.
     *
     * **E' un servizio stagionale.** Il bus+Freccia e' il FrecciaLink Sorrento -
     * Napoli Afragola, che d'inverno non circola: il 05/12/2026 Le Frecce stessa,
     * dalla sua Sorrento, rispondeva «nessuna soluzione» su ogni data fino al
     * 24/03/2027 e tre soluzioni dal 25 (LK028 + FR 9556). Quindi si chiede prima
     * a lei: se lei non ha niente, il test non ha niente da provare e si salta.
     * Il meccanismo, intanto, lo prova Chiasso qui sotto, tutto l'anno.
     */
    @Test
    fun `con l'id nazionale Le Frecce torna a instradare Sorrento-EAV`() = runBlocking {
        val eavSenza = Station("EAV62", 9_000_000_062, "Sorrento", 40.625848, 14.379731)
        val eavCon = eavSenza.copy(idNazionale = SORRENTO_NAZIONALE)
        val sorrento = Station(null, SORRENTO_NAZIONALE, "Sorrento", 40.625544, 14.379272)

        val senza = cerca(eavSenza, ROMA)
        assertTrue("senza id nazionale il codice sintetico non si instrada", senza == 0)

        val diretta = cerca(sorrento, ROMA)
        assumeTrue("FrecciaLink Sorrento fuori stagione: Le Frecce stessa non ha soluzioni il $quando", diretta > 0)

        val con = cerca(eavCon, ROMA)
        println("\n=== Sorrento-EAV -> Roma: senza id=$senza, con id=$con, Sorrento nazionale=$diretta ===")
        assertTrue("con id nazionale tornano le soluzioni (bus+Freccia)", con > 0)
    }

    /**
     * Lo stesso meccanismo su una tratta che c'e' tutto l'anno: Chiasso,
     * nell'orario svizzero col codice italiano e un id sintetico. Il 05/12/2026,
     * per il 06 e il 07/12, dieci soluzioni con l'id nazionale e nessuna senza.
     */
    @Test
    fun `con l'id nazionale Le Frecce instrada Chiasso dell'orario svizzero`() = runBlocking {
        val svizzeraSenza = Station("S01301", 9_208_505_307, "Chiasso (CH)")
        val svizzeraCon = svizzeraSenza.copy(idNazionale = 830_001_301)

        val senza = cerca(svizzeraSenza, MILANO)
        val con = cerca(svizzeraCon, MILANO)
        println("\n=== Chiasso (CH) -> Milano Centrale: senza id=$senza, con id=$con ===")
        assertTrue("senza id nazionale il codice sintetico non si instrada", senza == 0)
        assertTrue("con id nazionale tornano le soluzioni", con > 0)
    }

    private suspend fun cerca(da: Station, a: Station): Int =
        journeys.searchAll(da, a, quando, sources = soloRfi).journeys.size

    private companion object {
        const val SORRENTO_NAZIONALE = 830_013_838L
        val ROMA = Station("S08409", 830_008_409, "Roma Termini", 41.9010, 12.5015)
        val MILANO = Station("S01700", 830_001_700, "Milano Centrale")
    }
}
