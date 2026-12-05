package it.zawardo.treni.data.repository

import it.zawardo.treni.data.remote.gtfs.GtfsCsv
import it.zawardo.treni.data.mapper.ROME
import it.zawardo.treni.data.remote.eav.EavApi
import it.zawardo.treni.data.remote.eav.EavBoardParser
import it.zawardo.treni.data.remote.eav.EavOrario
import it.zawardo.treni.data.remote.eav.EavStations
import it.zawardo.treni.domain.model.BoardEntry
import it.zawardo.treni.domain.model.DataSource
import it.zawardo.treni.domain.model.Journey
import it.zawardo.treni.domain.model.Leg
import it.zawardo.treni.domain.model.Station
import it.zawardo.treni.domain.model.Stop
import it.zawardo.treni.domain.model.StopStatus
import it.zawardo.treni.domain.model.TrainStatus
import it.zawardo.treni.domain.model.TrainRef
import it.zawardo.treni.domain.model.TrainState
import it.zawardo.treni.domain.model.projectedBy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * EAV, la quinta sorgente: Circumvesuviana, Cumana, Circumflegrea e suburbane
 * napoletane.
 *
 * Copre l'ultimo buco davvero grande. Le linee EAV non sono su RFI, quindi non
 * le conosce ne' ViaggiaTreno ne' il BFF Le Frecce: prima di questa classe
 * Sorrento, Pompei Scavi, Ercolano e Castellammare per l'app non esistevano, e
 * chi si muove nel golfo di Napoli non aveva nulla.
 *
 * A differenza delle altre quattro, **le stazioni sono sue**: hanno codici
 * sintetici `EAV<id>` (vedi [EavStations]) e non compaiono nel catalogo RFI.
 * Fuori da quelle [covers] dice di no senza spendere una chiamata.
 *
 * **Tre fonti, non una.** Il tabellone e' quel che EAV pubblica in tempo reale
 * per una stazione, e copre solo oggi e solo le stazioni che hanno un monitor.
 * Il **pianificatore** ([ritardiFraStazioni]) dice invece il ritardo di una
 * corsa, e regge anche quando il monitor non risponde — il 20/09/2026
 * `orariotreni.eavsrl.it` dava 503 su tutto, e il pianificatore rispondeva.
 * Tutto il resto — i giorni futuri, e le ventiquattro stazioni delle altre
 * reti EAV — viene dall'orario ufficiale imbarcato ([EavOrario]). Dove entrambe
 * potrebbero rispondere comanda il tabellone: sa cose che l'orario non puo'
 * sapere.
 *
 * **Le due cadono a turno, e nessuna delle tre schermate deve restare a secco.**
 * Il 20/09/2026 il monitor dava 503 su tutto e reggeva il pianificatore; il
 * 22/09 il pianificatore rispondeva vuoto su ogni tratta e reggeva il monitor;
 * il 28/09 il monitor tornava dieci righe vuote su nove stazioni su nove e
 * reggeva di nuovo il pianificatore. In tre osservazioni su otto giorni non
 * sono mai state giu' insieme. Per questo il ritardo di una corsa si chiede
 * prima al pianificatore e poi al monitor ([ritardiFraStazioni]), e il
 * **tabellone** fa la strada opposta: monitor, e se tace pianificatore
 * ([conRitardiDelPianificatore]). Ne segue che perfino una stazione senza
 * monitor puo' portare il tempo reale, per oggi. Dove non risponde nessuno le
 * righe escono con [BoardEntry.realtime] falso: quel ritardo non e' zero, e'
 * sconosciuto.
 */
class EavRepository(
    private val api: EavApi,
    /** Dove l'aggiornamento deposita l'orario. Null = si usa solo l'imbarcato. */
    private val cartella: File? = null,
) : FonteStazioniLocale {

    override fun suggerisci(query: String): List<Station> = search(query)

    /**
     * L'orario, letto una volta e tenuto.
     *
     * Trentaquattro KB compressi e poche centinaia di oggetti: rileggerlo a
     * ogni tabellone sarebbe uno spreco, tenerlo non pesa. [ricarica] serve a
     * riprenderlo dopo un aggiornamento, che e' l'unico momento in cui cambia.
     */
    @Volatile
    private var orario: EavOrario? = null
    private val lucchetto = Any()

    private fun orario(): EavOrario? {
        orario?.let { return it }
        return synchronized(lucchetto) {
            orario ?: EavOrario.carica(cartella)?.also { orario = it }
        }
    }

    /** Rilegge l'orario da disco: da chiamare dopo un aggiornamento riuscito. */
    fun ricarica() {
        synchronized(lucchetto) { orario = null }
    }

    /** Vero se il codice indirizza una stazione EAV. */
    fun covers(stationCode: String?): Boolean = EavStations.isEav(stationCode)

    /**
     * Vero se di quella stazione esiste un tabellone in tempo reale.
     *
     * Non coincide con [covers]: EAV ha stazioni che stanno nell'orario ma non
     * sui monitor, e viceversa. Chi mostra un tabellone deve chiedere questo,
     * non quello, per non mandare una richiesta che tornera' vuota.
     */
    fun hasBoard(stationCode: String?): Boolean =
        EavStations.byCodice(stationCode)?.tabellone == true

    /** Vero se quella stazione compare nell'orario, quindi e' pianificabile. */
    fun canPlan(stationCode: String?): Boolean =
        EavStations.byCodice(stationCode)?.orario == true

    /** Il nome della stazione dietro un codice EAV, per le intestazioni. */
    fun stationName(stationCode: String?): String? = EavStations.byCodice(stationCode)?.nome

    /**
     * Partenze o arrivi di una stazione EAV, gia' nel modello del tabellone.
     *
     * Vuoto fuori dalla rete EAV, senza interrogare nessuno.
     *
     * [date] non viene passata all'endpoint perche' l'endpoint non la accetta:
     * decide invece **quale delle due fonti** risponde. Per oggi il tabellone,
     * per gli altri giorni l'orario — mai il tabellone spacciato per un altro
     * giorno, che e' l'errore che ViaggiaTreno faceva fare col REG 11813.
     * Oltre la copertura dell'orario si risponde vuoto, perche' oltre non si sa
     * nulla: non perche' non ci siano treni.
     */
    suspend fun board(
        stationCode: String,
        arrivals: Boolean = false,
        date: LocalDate = LocalDate.now(ROME),
    ): List<BoardEntry> = tabellone(stationCode, arrivals, date).righe

    /**
     * Le stesse righe di [board], e da quale delle due fonti vengono.
     *
     * Chi le mette in fila ha bisogno di saperlo, perche' le due fonti dicono il
     * giorno in modo diverso. Il monitor mostra le prossime corse, vicine ad
     * adesso: una riga delle 00:10 vista alle 23:50 e' di domani, e il giorno si
     * legge dall'ora. L'orario da' **tutta la giornata** di [date]: li' una riga
     * delle 08:10 e' di quel giorno anche alle 22, e leggerla dall'ora la faceva
     * diventare il treno di domani mattina — visto il 05/12/2026 sull'orario
     * ARST di Nuoro, che e' fatto allo stesso modo. Vedi `BoardViewModel.fetch`.
     */
    suspend fun tabellone(
        stationCode: String,
        arrivals: Boolean = false,
        date: LocalDate = LocalDate.now(ROME),
    ): TabelloneEav = withContext(Dispatchers.IO) {
        val stazione = EavStations.byCodice(stationCode) ?: return@withContext TabelloneEav(emptyList(), dallOrario = false)
        val oggi = date == LocalDate.now(ROME)

        /*
         * Il tabellone vero solo dove e quando esiste.
         *
         * Non copre due casi, ed entrambi sono normali: le ventiquattro
         * stazioni delle altre reti EAV — Piscinola-Aversa, Piedimonte Matese,
         * Benevento — che i monitor non hanno affatto, e qualunque giorno che
         * non sia oggi, perche' l'endpoint una data non la accetta. In tutti e
         * due si ripiega sull'orario ufficiale, che quelle risposte le ha.
         */
        /*
         * Se il tabellone risponde, e' lui a comandare: ha i ritardi e le
         * soppressioni, che l'orario non puo' sapere. Si ripiega sull'orario
         * solo quando non risponde affatto — rete assente, servizio giu' —
         * invece di lasciare la schermata vuota.
         */
        if (stazione.tabellone && oggi) {
            val righe = dalMonitor(stazione.id, arrivals, date)
            if (righe.isNotEmpty()) return@withContext TabelloneEav(righe, dallOrario = false)
        }

        val daOrario = dallOrario(stazione.id, arrivals, date)
        TabelloneEav(
            if (oggi) conRitardiDelPianificatore(daOrario, stazione.id, arrivals) else daOrario.map { it.voce },
            dallOrario = true,
        )
    }

    /** Le righe di un tabellone EAV, e se vengono dall'orario del giorno chiesto: vedi [tabellone]. */
    class TabelloneEav(val righe: List<BoardEntry>, val dallOrario: Boolean)

    /**
     * Il tabellone del monitor, e nient'altro: vuoto se non risponde.
     *
     * Separato da [board] perche' lo legge anche [ritardiDalMonitor], e passare
     * di li' vorrebbe dire ricorsione — `board` chiederebbe i ritardi, i ritardi
     * chiederebbero `board`. Qui non c'e' nessun ripiego, per costruzione.
     */
    private suspend fun dalMonitor(codLoc: Int, arrivals: Boolean, date: LocalDate): List<BoardEntry> {
        val corpo = runCatching {
            api.tabellone(
                codLoc = codLoc,
                tipoLista = if (arrivals) EavApi.ARRIVI else EavApi.PARTENZE,
            ).string()
        }.getOrNull()
        return EavBoardParser.parse(corpo, millis(date))
    }

    /**
     * I ritardi del pianificatore sulle righe che vengono dall'orario, quando il
     * monitor tace.
     *
     * **Le due fonti EAV cadono a turno, e il tabellone finora ne usava una
     * sola.** Il 28/09/2026 il monitor rispondeva dieci righe vuote su nove
     * stazioni su nove — partenze, arrivi e perfino l'endpoint di riserva
     * `moova` — mentre il pianificatore dava le sue corse regolarmente: la
     * ricerca e il dettaglio avevano i ritardi, e chi stava in banchina no. Il
     * 22/09 era successo l'opposto. In tre osservazioni su otto giorni una
     * delle due era giu' due volte, e non sono mai state giu' insieme.
     *
     * Il pianificatore ragiona per **relazione**, non per stazione: si chiede
     * una tratta per ogni capolinea diverso fra quelli che il tabellone mostra
     * — a Porta Nolana sono una manciata — e si tengono le destinazioni piu'
     * frequenti, [CAPI_AL_PIU], per non trasformare un tabellone in una raffica
     * di richieste. Sugli arrivi la relazione e' al contrario: li' l'altro capo
     * e' l'origine della corsa.
     *
     * Le righe che il pianificatore non conosce restano com'erano, cioe' orario
     * previsto dichiarato tale. Non si inventa un ritardo zero.
     */
    private suspend fun conRitardiDelPianificatore(
        righe: List<RigaDaOrario>,
        stazione: Int,
        arrivals: Boolean,
    ): List<BoardEntry> {
        if (righe.isEmpty()) return emptyList()
        val quando = LocalDateTime.now(ROME).minusMinutes(RITARDI_DA_PRIMA)
        val capi = righe.mapNotNull { it.altroCapo }
            .groupingBy { it }.eachCount()
            .entries.sortedByDescending { it.value }
            .take(CAPI_AL_PIU)
            .map { it.key }

        val ritardi = mutableMapOf<String, RitardoEav>()
        for (capo in capi) {
            if (capo == stazione) continue
            val da = if (arrivals) capo else stazione
            val a = if (arrivals) stazione else capo
            ritardi += ritardiFraStazioni(EavStations.PREFIX + da, EavStations.PREFIX + a, quando)
        }
        if (ritardi.isEmpty()) return righe.map { it.voce }

        return righe.map { r ->
            val suo = ritardi[r.voce.trainRef.number] ?: return@map r.voce
            r.voce.copy(
                delayMinutes = suo.minuti,
                state = when {
                    suo.soppressa -> TrainState.CANCELLED
                    suo.minuti > 0 -> TrainState.DELAYED
                    else -> TrainState.REGULAR
                },
                realtime = true,
            )
        }
    }

    /** Una riga dall'orario, con l'altro capo del suo viaggio: serve al pianificatore. */
    private data class RigaDaOrario(val voce: BoardEntry, val altroCapo: Int?)

    /**
     * Il tabellone ricostruito dall'orario ufficiale.
     *
     * Ogni riga esce con [BoardEntry.realtime] falso, ed e' la differenza che
     * conta: qui il ritardo non e' zero, e' **sconosciuto**. Il modello vuole un
     * intero e zero e' l'unico che si possa scrivere, ma spacciarlo per
     * puntualita' misurata sarebbe inventare — e su una rete dove le
     * soppressioni sono all'ordine del giorno, come si e' visto, sarebbe anche
     * la bugia piu' dannosa possibile.
     */
    private fun dallOrario(codLoc: Int, arrivals: Boolean, date: LocalDate): List<RigaDaOrario> {
        val o = orario() ?: return emptyList()
        if (!o.copre(date)) return emptyList()

        return o.passaggi(codLoc, date, partenze = !arrivals).map { p ->
            val minuti = if (arrivals) p.fermata.arrivo else p.fermata.partenza
            // L'altro capo del viaggio: l'origine sugli arrivi, il capolinea
            // sulle partenze. Serve due volte — per il nome che si legge e per
            // la tratta da chiedere al pianificatore (`conRitardiDelPianificatore`).
            val capo = if (arrivals) p.origineCodLoc else p.corsa.fermate.last().codLoc
            val altroCapo = if (arrivals) {
                EavStations.byId(p.origineCodLoc)?.nome
            } else {
                p.corsa.destinazione.ifBlank { EavStations.byId(p.corsa.fermate.last().codLoc)?.nome }
            }
            RigaDaOrario(
            BoardEntry(
                trainRef = TrainRef(
                    number = p.corsa.numero,
                    // Nessun codice d'origine: EAV non ha un servizio a cui
                    // chiedere l'andamento di una corsa per riferimento.
                    originCode = "",
                    departureDateMillis = millis(date),
                ),
                label = p.corsa.numero,
                category = EavStations.LINEE["L" + p.corsa.linea] ?: ("Linea " + p.corsa.linea),
                direction = altroCapo,
                scheduledTime = GtfsCsv.orologio(minuti),
                delayMinutes = 0,
                scheduledPlatform = null,
                actualPlatform = null,
                state = TrainState.REGULAR,
                inStation = false,
                realtime = false,
            ),
                altroCapo = capo,
            )
        }
    }

    /**
     * Il dettaglio di una corsa EAV, ricostruito dall'orario.
     *
     * Serve ad aprire una corsa che il tempo reale non copre — le sue, sempre, e
     * quelle di domani. Le fermate escono con l'orario **previsto** e nient'altro:
     * niente ritardo, niente binario reale, perche' EAV non li pubblica. Il
     * [TrainStatus.notice] lo dice a chiare lettere, cosi' quegli orari non
     * sembrano misurati. Meglio un elenco fermate onesto che una schermata che
     * dice "nessun dato".
     */
    /**
     * Il ritardo e le soppressioni delle corse dirette fra due stazioni, per
     * numero di treno: l'unico modo di sapere come va una corsa EAV.
     *
     * Il monitor risponde per una stazione sola e non dice niente del resto del
     * percorso; il pianificatore da' il ritardo della corsa (confrontati il
     * 19/09/2026 con cinque treni del tabellone di Garibaldi: gli stessi numeri).
     * Vale solo per oggi: per un altro giorno il campo c'e' ma e' zero, e uno
     * zero che vuol dire "non si sa" e' peggio di niente.
     *
     * **Due fonti, in quest'ordine.** Il pianificatore per primo, perche' sa
     * tutta la corsa; se non risponde corse, il monitor della stazione di salita
     * ([ritardiDalMonitor]), che per l'unica cosa che qui serve — il ritardo da
     * dove sali — basta e avanza. Le due cadono a turno, e finche' ne resta in
     * piedi una i ritardi EAV si sanno.
     *
     * Vuoto se tacciono tutt'e due, se le stazioni non sono EAV o se il giorno
     * non e' oggi: chi chiama resta con l'orario di tabella, come prima.
     */
    suspend fun ritardiFraStazioni(
        fromCode: String,
        toCode: String,
        quando: LocalDateTime,
    ): Map<String, RitardoEav> = withContext(Dispatchers.IO) {
        if (quando.toLocalDate() != LocalDate.now(ROME)) return@withContext emptyMap()
        val da = EavStations.byCodice(fromCode)?.id ?: return@withContext emptyMap()
        val a = EavStations.byCodice(toCode)?.id ?: return@withContext emptyMap()
        if (da == a) return@withContext emptyMap()

        val risposta = runCatching {
            api.pianificatore(
                origine = da,
                destinazione = a,
                data = quando.format(GIORNO_PIANIFICATORE),
                ora = quando.format(ORA_PIANIFICATORE),
            )
        }.getOrNull()

        val dalPianificatore = risposta?.corse.orEmpty()
            .flatMap { it.percorsi }
            .mapNotNull { tratto ->
                val numero = tratto.codice?.toString() ?: return@mapNotNull null
                numero to RitardoEav(
                    minuti = tratto.ritardo ?: 0,
                    soppressa = tratto.soppressa,
                    fonte = FonteRitardo.PIANIFICATORE,
                )
            }
            .toMap()

        if (dalPianificatore.isNotEmpty()) return@withContext dalPianificatore
        ritardiDalMonitor(fromCode)
    }

    /**
     * I ritardi EAV dal **monitor della stazione da cui sali**, quando il
     * pianificatore tace.
     *
     * Il pianificatore resta la fonte principale, perche' sa come va la corsa
     * lungo tutto il percorso. Ma puo' smettere: il 22/09/2026 rispondeva 200
     * con JSON valido e `CorsePercorso` vuoto — su ogni tratta e su ogni data
     * provata, dal 21 al 24 — mentre il monitor mostrava le partenze da Porta
     * Nolana come sempre. I treni c'erano; a mancare era solo chi lo raccontava.
     * Due giorni prima era successo l'opposto, col monitor a 503 e il
     * pianificatore in piedi: le due fonti EAV cadono a turno, e tenerne una
     * sola significa restare senza ritardi a ogni caduta.
     *
     * Per quello che serve qui il monitor e' anzi **piu' preciso**: il ritardo
     * che vogliamo e' quello alla fermata dove sali, e il monitor parla proprio
     * di quella — il limite che lo rende insufficiente altrove (vedi la sua
     * documentazione) qui non morde.
     *
     * Solo le righe col tempo reale: [board] ripiega sull'orario quando il
     * monitor non risponde, e li' lo zero non e' puntualita', e' ignoranza.
     * Prenderlo per un ritardo misurato direbbe «in orario» di una corsa di cui
     * non si sa niente.
     */
    private suspend fun ritardiDalMonitor(fromCode: String): Map<String, RitardoEav> {
        /*
         * **Il monitor, non [board].** Passare di li' sarebbe una ricorsione:
         * `board`, quando il monitor tace, chiede i ritardi al pianificatore, e
         * i ritardi — se anche il pianificatore tacesse per quella tratta —
         * tornerebbero a chiedere `board`. Provato il 28/09/2026: con quattro
         * destinazioni per tabellone la chiamata non si avvita e basta, esplode.
         *
         * Qui si legge il monitor e si accetta il vuoto, che e' esattamente il
         * caso in cui chi chiama deve arrangiarsi altrove.
         */
        val stazione = EavStations.byCodice(fromCode)?.takeIf { it.tabellone } ?: return emptyMap()
        return dalMonitor(stazione.id, arrivals = false, date = LocalDate.now(ROME))
            .filter { it.realtime }
            .associate {
                it.trainRef.number to RitardoEav(
                    minuti = it.delayMinutes,
                    soppressa = it.state == TrainState.CANCELLED,
                    fonte = FonteRitardo.MONITOR,
                )
            }
    }

    /** Chi ha detto il ritardo: le due fonti EAV non sono intercambiabili a parole. */
    enum class FonteRitardo(val comeSiChiama: String) {
        PIANIFICATORE("pianificatore EAV"),
        MONITOR("tabellone EAV della stazione di partenza"),
    }

    /**
     * Come va una corsa EAV oggi: dal pianificatore, o dal monitor della
     * stazione di salita se il pianificatore tace. Vedi [ritardiFraStazioni].
     *
     * La [fonte] viaggia col dato perche' finisce scritta a schermo: l'app dice
     * sempre da dove viene un numero, e quando le fonti sono due dirne una a
     * caso sarebbe peggio che tacere.
     */
    data class RitardoEav(
        val minuti: Int,
        val soppressa: Boolean,
        val fonte: FonteRitardo = FonteRitardo.PIANIFICATORE,
    )

    suspend fun dettaglioCorsa(
        numero: String,
        date: LocalDate = LocalDate.now(ROME),
        /** Dove si sale e dove si scende, se chi chiama lo sa: servono al ritardo. */
        salita: String? = null,
        discesa: String? = null,
    ): TrainStatus? {
        val o = orario() ?: return null
        if (!o.copre(date)) return null
        val c = o.corsa(numero, date) ?: return null
        val mezzanotte = date.atStartOfDay()

        val stops = c.fermate.mapIndexed { i, f ->
            val naz = EavStations.byId(f.codLoc)
            Stop(
                index = i + 1,
                stationName = naz?.nome ?: "Fermata ${f.codLoc}",
                stationCode = naz?.codice,
                // Il capolinea non ha arrivo in ingresso ne' partenza in uscita.
                scheduledArrival = if (i == 0) null else mezzanotte.plusMinutes(f.arrivo.toLong()),
                actualArrival = null,
                arrivalDelayMinutes = 0,
                scheduledDeparture = if (i == c.fermate.lastIndex) null else mezzanotte.plusMinutes(f.partenza.toLong()),
                actualDeparture = null,
                departureDelayMinutes = 0,
                scheduledPlatform = null,
                actualPlatform = null,
                status = StopStatus.FUTURE,
                // Orari di tabella, non rilevati: dirlo evita che sembrino precisi.
                detected = false,
            )
        }
        if (stops.size < 2) return null

        return TrainStatus(
            number = numero,
            category = EavStations.LINEE["L" + c.linea] ?: ("Linea " + c.linea),
            label = numero,
            origin = stops.first().stationName,
            destination = c.destinazione.ifBlank { stops.last().stationName },
            delayMinutes = 0,
            // Nessuna fermata risulta effettuata: e' quel che dice l'orario, e
            // non e' un giudizio sulla puntualita'. Quello lo nega `realtime`.
            state = TrainState.NOT_DEPARTED,
            lastDetectionStation = null,
            lastDetectionTime = null,
            notice = "EAV non pubblica il tempo reale di questa corsa: " +
                "fermate e orari sono quelli di tabella.",
            stops = stops,
            realtime = false,
        ).conRitardoDelPianificatore(numero, date, salita, discesa, stops.first().scheduledDeparture)
    }

    /**
     * Il ritardo di oggi dal pianificatore, quando si sa da dove a dove si va.
     *
     * E' l'unica fonte EAV che dica come va **questa corsa**: il monitor parla
     * della stazione che guardi e basta. Le fermate restano quelle di tabella,
     * spostate del ritardo come per ogni altra corsa non ancora rilevata
     * ([projectedBy]), e la corsa lo dichiara nel suo avviso: EAV i passaggi non
     * li rileva, quindi quegli orari sono una stima, non una misura.
     *
     * Se il pianificatore non risponde, o la corsa non e' fra le sue, resta
     * l'orario di tabella con l'avviso di prima.
     */
    private suspend fun TrainStatus.conRitardoDelPianificatore(
        numero: String,
        date: LocalDate,
        salita: String?,
        discesa: String?,
        partenza: LocalDateTime?,
    ): TrainStatus {
        if (salita == null || discesa == null || date != LocalDate.now(ROME)) return this
        /*
         * Da poco **prima** della partenza, non da adesso e non dall'ora esatta:
         * la finestra del pianificatore comincia dall'ora chiesta ed esclude chi
         * parte in quel minuto. Chiedendo le 09:13 per la corsa delle 09:13, il
         * 20/09/2026, tornavano le tre successive e non lei.
         */
        /*
         * Di una corsa gia' finita non si dice "in orario": il pianificatore
         * continua a elencarla con ritardo zero, che li' vuol dire "non la seguo
         * piu'", non "e' andata liscia". Resta l'orario di tabella.
         */
        val fine = stops.lastOrNull()?.let { it.scheduledArrival ?: it.scheduledDeparture }
        if (fine != null && fine.isBefore(LocalDateTime.now(ROME))) return this

        val quando = (partenza ?: LocalDateTime.now(ROME)).minusMinutes(ANTICIPO_PIANIFICATORE)
        val suo = ritardiFraStazioni(salita, discesa, quando)[numero] ?: return this
        return copy(
            delayMinutes = suo.minuti,
            state = when {
                suo.soppressa -> TrainState.CANCELLED
                suo.minuti > 0 -> TrainState.DELAYED
                else -> TrainState.REGULAR
            },
            notice = if (suo.soppressa) {
                "Corsa soppressa secondo il ${suo.fonte.comeSiChiama}."
            } else {
                "Ritardo di oggi dal ${suo.fonte.comeSiChiama}. I passaggi EAV non li rileva: " +
                    "gli orari sono quelli di tabella, spostati del ritardo."
            },
            stops = stops.map { it.projectedBy(suo.minuti) },
            realtime = true,
        )
    }

    /**
     * Gli stessi ritardi sulle soluzioni dell'elenco: una chiamata sola per
     * ricerca, e ogni riga prende quello della sua corsa.
     */
    suspend fun conRitardi(
        viaggi: List<Journey>,
        fromCode: String,
        toCode: String,
        quando: LocalDateTime,
    ): List<Journey> {
        if (viaggi.isEmpty()) return viaggi
        /*
         * **Si chiede da prima dell'ora cercata**, non da quell'ora: la finestra del
         * pianificatore comincia *dopo* il momento chiesto (vedi
         * [ritardiFraStazioni]), e chi cerca alle 10:52 vuole sapere anche del
         * treno delle 10:38 che con dodici minuti di ritardo prende ancora —
         * altrimenti quella corsa resta senza ritardo, e senza ritardo viene
         * scartata come gia' partita. L'anticipo e' quello della finestra dei
         * ritardi nazionali, un'ora: e' la stessa domanda.
         */
        val ritardi = ritardiFraStazioni(fromCode, toCode, quando.minusMinutes(RITARDI_DA_PRIMA))
        if (ritardi.isEmpty()) return viaggi
        return viaggi.map { viaggio ->
            val numero = viaggio.legs.firstOrNull { it.isTrain }?.trainNumber ?: return@map viaggio
            val suo = ritardi[numero] ?: return@map viaggio
            viaggio.copy(delayMinutes = suo.minuti, cancelled = suo.soppressa)
        }
    }

    /** Il giorno piu' lontano su cui l'orario sappia rispondere. */
    fun ultimoGiorno(): LocalDate? = orario()?.ultimoGiorno

    /** Quando e' stato generato l'orario in uso. */
    fun generato(): LocalDate? = orario()?.generato

    private fun millis(date: LocalDate): Long =
        date.atStartOfDay(ZoneId.of("Europe/Rome")).toInstant().toEpochMilli()

    /**
     * La fermata EAV piu' vicina a un punto, se e' abbastanza vicina da avere
     * senso proporla.
     *
     * Il limite esiste perche' la rete e' regionale: a Milano la stazione EAV
     * "piu' vicina" sarebbe comunque a duecento chilometri, e proporla sarebbe
     * peggio che non rispondere. Dieci chilometri coprono l'area servita senza
     * invadere il resto d'Italia.
     */
    fun nearest(latitude: Double, longitude: Double, maxMeters: Double = 10_000.0): Station? =
        EavStations.piuVicina(latitude, longitude)
            ?.takeIf { it.second <= maxMeters }
            ?.first
            ?.toStation()

    /** Le fermate EAV che corrispondono a quello che si sta digitando. */
    fun search(query: String, limit: Int = 12): List<Station> =
        EavStations.cerca(query, limit).map { it.toStation() }

    /**
     * I viaggi diretti EAV fra due sue stazioni, in un giorno.
     *
     * E' il feeder di un viaggio misto: Sorrento→Napoli per poi cambiare
     * sull'alta velocita'. Nasce dall'orario imbarcato, quindi le gambe escono
     * senza tempo reale (`realtime = false`) e la data puo' essere anche futura,
     * finche' l'orario la copre. Vuoto se una delle due stazioni non e' EAV, o
     * se non c'e' corsa diretta: un misto con due cambi sulla sola rete di
     * adduzione non lo costruiamo.
     */
    fun itinerario(
        fromCode: String,
        toCode: String,
        date: LocalDate = LocalDate.now(ROME),
    ): List<Journey> {
        val da = EavStations.byCodice(fromCode) ?: return emptyList()
        val a = EavStations.byCodice(toCode) ?: return emptyList()
        val o = orario() ?: return emptyList()
        if (!o.copre(date)) return emptyList()

        val giornoMillis = millis(date)
        return o.collegamenti(da.id, a.id, date).map { c ->
            val partenza = date.atStartOfDay().plusMinutes(c.partenza.toLong())
            val arrivo = date.atStartOfDay().plusMinutes(c.arrivo.toLong())
            val leg = Leg(
                trainNumber = c.corsa.numero,
                category = EavStations.LINEE["L" + c.corsa.linea] ?: ("Linea " + c.corsa.linea),
                from = da.toStation(),
                to = a.toStation(),
                departure = partenza,
                arrival = arrivo,
                source = DataSource.EAV,
            )
            Journey(
                departure = partenza,
                arrival = arrivo,
                duration = java.time.Duration.between(partenza, arrivo),
                legs = listOf(leg),
            )
        }
    }

    /** Tutte le fermate EAV, per chi voglia elencarle per linea. */
    fun allStations(): List<Station> = EavStations.tutte.map { it.toStation() }

    private companion object {
        /**
         * Base degli id sintetici, ben sopra a quelli del BFF Le Frecce.
         *
         * Il resto dell'app identifica le stazioni con un `locationId` che
         * arriva da Trenitalia e sta intorno a 8,3 · 10⁸. Partendo da 9 · 10⁹ le
         * stazioni EAV non possono collidere con nessuna di quelle, oggi ne'
         * quando il BFF ne aggiungera' altre.
         */
        const val LOCATION_ID_BASE = 9_000_000_000L

        /** Di quanto si chiede prima della partenza, per non restare fuori dalla finestra. */
        const val ANTICIPO_PIANIFICATORE = 10L

        /**
         * Da quanto prima dell'ora cercata si chiedono i ritardi delle corse, in
         * minuti: vedi [conRitardi]. Un'ora, come la finestra dei treni ancora
         * prendibili sulla rete nazionale.
         */
        const val RITARDI_DA_PRIMA = 60L

        /**
         * Quante destinazioni diverse si chiedono al pianificatore per un
         * tabellone, le piu' frequenti.
         *
         * Il pianificatore ragiona per relazione, quindi un tabellone costa una
         * chiamata per capolinea. A Porta Nolana le destinazioni di dieci righe
         * sono una manciata; il tetto serve a una stazione di nodo, dove
         * altrimenti un tabellone diventerebbe una raffica.
         */
        const val CAPI_AL_PIU = 4

        /** I formati che il pianificatore vuole: giorno e ora, separati. */
        val GIORNO_PIANIFICATORE: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy")
        val ORA_PIANIFICATORE: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    }

    /**
     * La fermata EAV nel modello comune.
     *
     * [Station.rfiCode] porta il codice sintetico invece di un vero codice RFI,
     * che per queste stazioni non esiste. Non e' un abuso del campo: quel campo
     * e' gia' "il codice con cui si chiede il tempo reale", e per EAV quello e'.
     * La conseguenza voluta e' che [Station.trackable] resti vero, perche' una
     * stazione EAV il suo tabellone ce l'ha.
     */
    private fun EavStations.Stazione.toStation() = Station(
        rfiCode = codice,
        locationId = LOCATION_ID_BASE + id,
        name = nome,
        latitude = lat,
        longitude = lon,
    )
}
