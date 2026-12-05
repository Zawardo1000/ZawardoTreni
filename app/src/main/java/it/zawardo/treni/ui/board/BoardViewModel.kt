package it.zawardo.treni.ui.board

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import it.zawardo.treni.ServiceLocator
import it.zawardo.treni.domain.model.adessoInItalia
import it.zawardo.treni.ui.common.reteFuoriRfi
import it.zawardo.treni.domain.model.istanteInItalia
import it.zawardo.treni.domain.model.oggiInItalia
import it.zawardo.treni.domain.model.oraInItalia
import it.zawardo.treni.domain.model.riportaNelGiorno
import it.zawardo.treni.domain.model.BoardEntry
import it.zawardo.treni.domain.model.DataSource
import it.zawardo.treni.domain.model.Imprese
import it.zawardo.treni.domain.model.FiltroFonti
import it.zawardo.treni.domain.model.NearbyStation
import it.zawardo.treni.domain.model.Station
import it.zawardo.treni.domain.model.SuggerimentiStazioni
import it.zawardo.treni.domain.model.StopStatus
import it.zawardo.treni.domain.model.TrainState
import it.zawardo.treni.domain.model.conBinarioDa
import it.zawardo.treni.domain.model.conRitardoDa
import it.zawardo.treni.domain.model.stessaStazione
import it.zawardo.treni.domain.model.minutesFrom
import it.zawardo.treni.domain.model.terminus
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import it.zawardo.treni.data.mapper.ROME
import it.zawardo.treni.domain.model.TrainStatus
import it.zawardo.treni.domain.model.stillCatchable
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ensureActive
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

enum class BoardMode { DEPARTURES, ARRIVALS }

data class BoardUiState(
    /**
     * Quante volte il tabellone e' stato ricaricato da capo.
     *
     * Serve alle righe: la verifica per riga — destinazione e binario corretti —
     * parte da un effetto legato alla riga, e le chiavi della lista non cambiano
     * fra un ricaricamento e l'altro. Senza questo contatore fra le sue chiavi,
     * dopo «aggiorna» le righe gia' a schermo tornavano ai dati grezzi del
     * tabellone e non si correggevano piu'.
     */
    val generazione: Int = 0,
    val station: Station? = null,
    val query: String = "",
    val suggestions: List<Station> = emptyList(),
    /** Le stazioni proposte dal mirino: si mostrano al posto dei suggerimenti. */
    val nearby: List<NearbyStation> = emptyList(),
    /** Il campo stazione resta sempre visibile: si cambia senza tornare indietro. */
    val suggestionsOpen: Boolean = false,
    val mode: BoardMode = BoardMode.DEPARTURES,
    val loading: Boolean = false,
    val entries: List<BoardEntry> = emptyList(),
    val message: String? = null,
    val locatingNearest: Boolean = false,
    val loadingMore: Boolean = false,
    val noMore: Boolean = false,
    /** Serve a non paginare prima del primo caricamento. */
    val loadedOnce: Boolean = false,
    /**
     * Le righe ([chiaveRiga]) di cui si sta chiedendo il binario vero alla
     * corsa: intanto la pillola mostra quello del tabellone, con la rotella.
     */
    val binariInArrivo: Set<String> = emptySet(),
    /**
     * Da quando il tabellone conta, se non e' adesso: data e ora italiane.
     *
     * Arriva toccando una fermata di una corsa ([BoardViewModel.preselect]) e
     * resta cambiando stazione o fra partenze e arrivi, come nella ricerca
     * restano data e ora. Si torna ad adesso col pulsante apposta, o da se'
     * quando quell'ora e' passata.
     */
    val dalle: LocalDateTime? = null,
    /**
     * Le reti che qui avrebbero dei treni ma un tabellone solo di adesso, e che
     * quindi su [dalle] non si chiedono: vanno nominate, o sembrerebbe che in
     * quelle ore non passino.
     */
    val soloAdesso: List<String> = emptyList(),
    /**
     * Il giorno di ogni riga ([chiaveRiga]), per l'intestazione che separa i
     * giorni quando l'elenco scavalca la mezzanotte. Vedi [Riga.quando].
     */
    val giorni: Map<String, LocalDate> = emptyMap(),
)

/**
 * Una riga di tabellone col momento in cui passa, **giorno compreso**.
 *
 * La riga dice solo l'ora, e finche' si filtrava e si ordinava con quella il
 * giorno andava indovinato: uno scarto oltre le dodici ore era «la mezzanotte in
 * mezzo». Regge per le finestre di un'ora e mezza di ViaggiaTreno, non per un
 * orario di giornata intera: il 05/12/2026 alle 22 il tabellone ARST di Nuoro
 * dava l'AT628 delle 08:10 di sabato come il treno di domenica mattina — e la
 * domenica a Nuoro non ne passa nessuno — mentre alle 6 del mattino quello delle
 * 18:45 risultava gia' partito. Col giorno scritto, il dubbio non c'e' piu'.
 */
internal class Riga(val entry: BoardEntry, val quando: LocalDateTime) {
    /** Tabella piu' ritardo: dice se il treno si prende ancora, e in che ordine viene. */
    val reale: LocalDateTime get() = quando.plusMinutes(entry.delayMinutes.toLong())
}

/**
 * Quando la corsa passa di qui, secondo la tabella.
 *
 * Il giorno, se la fonte lo sa, e' [giornoCerto]: un orario di giornata intera
 * (ARST, EAV fuori dal monitor) risponde per il giorno chiesto, e tutte le sue
 * righe sono di quel giorno — negli orari imbarcati nessuna corsa passa dopo la
 * mezzanotte, misurato il 05/12/2026. Altrimenti si legge dalla finestra: vedi
 * [giornoDa]. Una riga senza ora resta alla finestra, cioe' si mostra.
 */
internal fun BoardEntry.quandoDa(at: LocalDateTime, giornoCerto: LocalDate? = null): LocalDateTime {
    val ora = scheduledTime?.let { runCatching { LocalTime.parse(it) }.getOrNull() } ?: return at
    return (giornoCerto ?: giornoDa(at)).atTime(ora)
}

/**
 * Il giorno in cui la corsa passa di qui, letto dalla finestra che l'ha portata.
 *
 * La riga dice solo l'ora, e l'unica data certa e' quella della finestra [at]:
 * ogni chiamata copre un'ora e mezza attorno a un istante noto, quindi la corsa
 * sta a meno di mezza giornata da li', e il giorno si legge senza ambiguita'. Non
 * dal giorno della corsa ([TrainRef.departureDateMillis]): e' quello in cui parte
 * dall'origine, e un treno partito alle 23:50 passa di qui il giorno dopo.
 *
 * Conta l'orario di tabella, cioe' quello scritto a sinistra della riga:
 * l'intestazione dice di che giorno sono le ore che si leggono. Col ritardo, un
 * treno delle 23:50 a +20 sarebbe finito sotto «domenica» mostrando «23:50».
 * Ci finisce comunque se lo precede un treno di domenica, perche' le righe vanno
 * in ordine di partenza reale ([Riga.reale]): li' l'ordine vale piu' del titolo.
 */
internal fun BoardEntry.giornoDa(at: LocalDateTime): LocalDate {
    val ora = scheduledTime?.let { runCatching { LocalTime.parse(it) }.getOrNull() }
        ?: return at.toLocalDate()
    val scarto = riportaNelGiorno(ChronoUnit.MINUTES.between(at.toLocalTime(), ora).toInt())
    return at.plusMinutes(scarto.toLong()).toLocalDate()
}

/**
 * Come si riconosce una riga di tabellone. Il numero da solo non basta, perche'
 * due treni diversi possono condividerlo; nemmeno numero e giorno, perche' una
 * corsa circolare ripassa dalla stessa stazione.
 */
fun chiaveRiga(e: BoardEntry): String =
    e.trainRef.number + "|" + e.trainRef.departureDateMillis + "|" + e.scheduledTime

@OptIn(FlowPreview::class)
class BoardViewModel : ViewModel() {

    private val stationsRepo = ServiceLocator.stationRepository
    private val trains = ServiceLocator.trainStatusRepository
    private val trenord = ServiceLocator.trenordRepository
    private val italo = ServiceLocator.italoRepository
    private val fnb = ServiceLocator.fnbRepository
    private val svizzera = ServiceLocator.svizzeraRepository
    private val eav = ServiceLocator.eavRepository
    private val arst = ServiceLocator.arstRepository
    /** Il registro delle reti con stazioni proprie, per i suggerimenti. */
    private val fonteLocali = ServiceLocator.fontiStazioniLocali
    private val store = ServiceLocator.searchStore
    private val preferite = ServiceLocator.stationFavorites

    private val _state = MutableStateFlow(BoardUiState())
    val state: StateFlow<BoardUiState> = _state.asStateFlow()

    private val queries = MutableStateFlow("")

    /** Le stazioni preferite, per aprirle senza ricercarle. */
    val favorites: StateFlow<List<Station>> = preferite.observe()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * Preferita o no, letto dal database e non tenuto a parte: la stellina resta
     * d'accordo con l'elenco anche se la stazione viene tolta da li'.
     */
    val isFavorite: StateFlow<Boolean> = combine(favorites, _state) { elenco, s ->
        val code = s.station?.rfiCode ?: return@combine false
        elenco.any { it.rfiCode.equals(code, ignoreCase = true) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /**
     * Da che ora chiedere il prossimo blocco.
     *
     * ViaggiaTreno non pagina: `/partenze` restituisce una finestra di circa due
     * ore attorno all'orario richiesto. Per vedere piu' avanti si rifa' la
     * chiamata spostando l'orario, e si concatenano i blocchi.
     */
    private var nextFrom: ZonedDateTime = istanteInItalia()

    /*
     * Queste tre devono restare sopra `init`.
     *
     * Il blocco `init` arriva a chiamare `load()`, e le proprieta' si
     * inizializzano in ordine di dichiarazione: una dichiarata piu' in basso, a
     * quel punto, e' ancora null. Il compilatore non lo segnala e il guasto e'
     * un crash all'apertura del tabellone.
     */

    /** Corse gia' interrogate: una volta a testa, anche scorrendo avanti e indietro. */
    private val verificate = mutableSetOf<String>()

    /** Il caricamento in corso: ne vive uno solo per volta. Vedi [load]. */
    private var caricamento: Job? = null

    /**
     * Il blocco successivo in corso, che [load] ferma come ferma [caricamento]:
     * anche lui sposta [nextFrom], e aggiunge righe alla lista.
     */
    private var altri: Job? = null

    /** L'ultima apertura da fuori, stazione e passaggio: vedi [preselect]. */
    private var ultimaRichiesta: Pair<String?, LocalDateTime?>? = null

    /** Numeri gia' chiesti a Trenord cercando i soppressi: si chiedono una volta sola. */
    private val chieste = mutableSetOf<String>()

    /**
     * L'orario di stazione di Trenord, chiesto una volta per caricamento.
     *
     * Serve a due cose: ritrovare i soppressi ([recuperaSoppresse]) e sapere
     * quali treni sono di Trenord, a cui chiedere il binario
     * ([conBinariTrenord]). Tenuto qui, le due non lo scaricano due volte in
     * parallelo prima che la cache del repository si riempia.
     */
    private var orarioTrenord: Deferred<List<BoardEntry>>? = null

    /**
     * Poche richieste per volta. Una schermata mostra una decina di righe e
     * lanciarle tutte insieme vorrebbe dire dieci connessioni per uno sguardo.
     */
    private val limite = Semaphore(3)

    /** Le reti accese: il tabellone non interroga quelle spente. */
    private var sources: Set<DataSource> = DataSource.defaultEnabled

    init {
        viewModelScope.launch { ServiceLocator.settings.enabledSources.collect { sources = it } }
        viewModelScope.launch {
            queries.debounce(250).distinctUntilChanged().collect { suggest(it) }
        }
        // Se nella scheda Tratta e' gia' stata scelta una partenza, il tabellone
        // si apre su quella e carica subito: aprire un campo vuoto sarebbe un
        // passaggio in piu' per un'informazione gia' nota.
        ServiceLocator.currentDeparture.value?.let { select(it) }
    }

    /**
     * Apre il tabellone su una stazione decisa da fuori, oggi arrivando da una
     * fermata toccata nel dettaglio corsa o nella pagina di un viaggio.
     *
     * [passaggio] e' quando il treno passa di li', e il tabellone si apre su
     * quell'ora invece che su adesso. Segnalato il 05/12/2026: alle 22, cercando
     * un viaggio per domani alle 6 e toccando la stazione del cambio, si vedevano
     * i treni di stasera, e scorrendo non si arrivava a domani mattina. Si parte
     * un quarto d'ora prima del passaggio ([ANTICIPO_MINUTI]), per vedere anche
     * le alternative appena prima; e se quell'ora e' vicina ([VICINO_MINUTI]) si
     * resta su adesso, che la copre gia' e ha in piu' i tabelloni dal vivo.
     *
     * La stessa richiesta due volte si ignora, o ogni ricomposizione
     * ricaricherebbe e rimetterebbe l'ora dopo un «Torna ad adesso». Una stazione
     * gia' mostrata invece no, se cambia l'ora: all'avvio il tabellone apre da se'
     * la partenza scelta nella ricerca, che spesso e' proprio la fermata toccata.
     */
    fun preselect(station: Station, passaggio: LocalDateTime? = null) {
        val richiesta = station.rfiCode to passaggio
        if (richiesta == ultimaRichiesta) return
        ultimaRichiesta = richiesta
        val dalle = passaggio
            ?.minusMinutes(ANTICIPO_MINUTI)
            ?.truncatedTo(ChronoUnit.MINUTES)
            ?.takeIf { it.isAfter(adessoInItalia().plusMinutes(VICINO_MINUTI)) }
        val s = _state.value
        if (s.station?.rfiCode == station.rfiCode && s.dalle == dalle) return
        _state.update { it.copy(dalle = dalle) }
        select(station)
    }

    /** Lascia l'ora scelta e torna ai treni di adesso. */
    fun tornaAdesso() {
        if (_state.value.dalle == null) return
        _state.update { it.copy(dalle = null, soloAdesso = emptyList()) }
        load()
    }

    /**
     * L'ora da cui contare, o null per adesso. Un'ora ormai passata torna
     * adesso: chi lascia il tabellone aperto e poi aggiorna vuole i treni di ora,
     * non quelli gia' partiti.
     */
    private fun dalleValido(): LocalDateTime? {
        val dalle = _state.value.dalle ?: return null
        if (dalle.isAfter(adessoInItalia())) return dalle
        _state.update { it.copy(dalle = null, soloAdesso = emptyList()) }
        return null
    }

    /** L'ora che fa da «adesso» per ordinare e filtrare: [dalle], se c'e'. */
    private fun riferimento(dalle: LocalDateTime?): LocalTime = dalle?.toLocalTime() ?: oraInItalia()

    /**
     * Le righe da mostrare. Su adesso quelle che si fanno ancora in tempo a
     * prendere, con la regola di [stillCatchable]; su un'altra ora quelle da
     * quell'ora in poi, e basta: il «non ancora partito dall'origine», che su
     * adesso salva un treno in ritardo, su un giorno futuro vale per tutte le
     * righe, e le terrebbe anche prima dell'ora scritta in testa.
     *
     * Si confronta il momento intero, giorno compreso ([Riga.reale]), non l'ora
     * sola come fa [stillCatchable]: vedi [Riga].
     */
    private fun List<Riga>.daMostrare(dalle: LocalDateTime?): List<Riga> {
        val da = dalle ?: adessoInItalia()
        return filter {
            (dalle == null && it.entry.state == TrainState.NOT_DEPARTED) ||
                ChronoUnit.MINUTES.between(da, it.reale) >= 0
        }
    }

    /**
     * Le reti che qui risponderebbero, ma solo per adesso: su un'altra ora non si
     * chiedono ([fetch]) e si nominano ([BoardUiState.soloAdesso]).
     */
    private fun soloAdessoQui(code: String): List<String> = listOfNotNull(
        DataSource.ITALO.label.takeIf { DataSource.ITALO in sources && italo.covers(code) },
        DataSource.FNB.label.takeIf { DataSource.FNB in sources && fnb.covers(code) },
        DataSource.SVIZZERA.label.takeIf { DataSource.SVIZZERA in sources && svizzera.covers(code) },
    )

    fun onQueryChange(text: String) {
        _state.update { it.copy(query = text, suggestionsOpen = true, nearby = emptyList()) }
        queries.value = text
    }

    private suspend fun suggest(query: String) {
        if (query.length < 2) {
            _state.update { it.copy(suggestions = emptyList()) }
            return
        }
        /*
         * Le reti fuori da RFI si cercano in locale.
         *
         * Il loro elenco di fermate viaggia dentro l'app, quindi la ricerca non
         * costa una chiamata e risponde anche senza rete. Vanno unite agli
         * altri suggerimenti e non mostrate a parte: chi scrive "Andria" vuole
         * Andria, e non deve sapere di chi sia la ferrovia per trovarla.
         */
        // Solo le reti accese: spegnerne una ne toglie le stazioni dai
        // suggerimenti, invece di proporre fermate che poi non danno tabellone.
        val locali = FiltroFonti.fontiLocali(sources)
            .flatMap { fonteLocali[it]?.suggerisci(query).orEmpty() }

        val offline = runCatching { store.suggestOffline(query) }.getOrDefault(emptyList())
        _state.update {
            it.copy(suggestions = SuggerimentiStazioni.unisci(locali, offline))
        }
        val remote = runCatching { stationsRepo.search(query) }.getOrNull() ?: return
        runCatching { store.cacheAll(remote) }
        _state.update {
            it.copy(suggestions = SuggerimentiStazioni.unisci(locali, remote + offline))
        }
    }

    fun select(station: Station) {
        if (!station.trackable) {
            // Senza codice RFI non esiste tabellone: meglio dirlo che mostrare una lista vuota.
            _state.update {
                it.copy(
                    station = station,
                    query = station.name,
                    suggestionsOpen = false,
                    suggestions = emptyList(),
                    nearby = emptyList(),
                    entries = emptyList(),
                    message = "Per questa fermata non esiste un tabellone in tempo reale.",
                )
            }
            return
        }
        _state.update {
            it.copy(
                station = station,
                query = station.name,
                suggestionsOpen = false,
                suggestions = emptyList(),
                nearby = emptyList(),
            )
        }
        viewModelScope.launch { runCatching { store.cache(station) } }
        load()
    }

    /** Svuota il campo per digitare un'altra stazione, senza perdere il tabellone. */
    fun clearQuery() {
        _state.update {
            it.copy(query = "", suggestions = emptyList(), nearby = emptyList(), suggestionsOpen = true)
        }
    }

    fun closeSuggestions() {
        _state.update {
            it.copy(suggestionsOpen = false, suggestions = emptyList(), nearby = emptyList())
        }
    }

    fun toggleFavorite() {
        val station = _state.value.station ?: return
        val wanted = !isFavorite.value
        viewModelScope.launch {
            preferite.toggle(station, wanted, System.currentTimeMillis())
        }
    }

    fun removeFavorite(rfiCode: String) {
        viewModelScope.launch { preferite.remove(rfiCode) }
    }

    fun setMode(mode: BoardMode) {
        if (_state.value.mode == mode) return
        _state.update { it.copy(mode = mode) }
        load()
    }

    fun load() {
        val station = _state.value.station ?: return
        val code = station.rfiCode ?: return

        /*
         * Un caricamento alla volta. Senza, la risposta lenta della stazione di
         * prima — ViaggiaTreno va in HTTP e non e' veloce — atterrava sulla
         * stazione appena scelta: titolo e campo dicevano Brescia e le righe
         * erano di Milano. E i due giri si rubavano anche `nextFrom`, `chieste`
         * e l'orario Trenord, che sono di questa lettura, non della schermata.
         */
        caricamento?.cancel()
        altri?.cancel()

        val dalle = dalleValido()
        nextFrom = dalle?.atZone(ROME) ?: istanteInItalia()
        verificate.clear()
        chieste.clear()
        val arriviQui = _state.value.mode == BoardMode.ARRIVALS
        caricamento = viewModelScope.launch {
            /*
             * Le reti accese **prima** di chiedere, come fa gia' la ricerca.
             *
             * Le impostazioni si leggono in asincrono, e fino alla prima
             * emissione [sources] vale il default — dove, fra le opzionali, c'e'
             * solo Trenord. Il tabellone pero' partiva subito, e cosi' la prima
             * apertura su una stazione di una rete locale non interrogava quella
             * rete affatto: il 22/09/2026 Napoli Porta Nolana si apriva con
             * «Nessun treno tracciato in questa fascia oraria», e bastava
             * «Aggiorna» per popolarla. Il messaggio era anche la bugia
             * peggiore, perche' diceva che i treni non erano tracciati mentre
             * nessuno li aveva chiesti.
             */
            sources = runCatching { ServiceLocator.settings.enabledSources.first() }
                .getOrDefault(sources)
            // Dipende dalle fonti, quindi si decide qui e non prima. Resta
            // appeso al viewModelScope, non a questo caricamento: lo aspettano
            // anche i soppressi, che sopravvivono al giro che li ha chiesti.
            orarioTrenord = if (DataSource.TRENORD in sources) {
                viewModelScope.async {
                    runCatching { trenord.timetable(code, arriviQui) }.getOrDefault(emptyList())
                }
            } else {
                null
            }
            _state.update {
                it.copy(
                    loading = true,
                    // Il blocco successivo fermato qui sopra non lo rimette a posto da se'.
                    loadingMore = false,
                    message = null,
                    noMore = false,
                    generazione = it.generazione + 1,
                    soloAdesso = if (dalle == null) emptyList() else soloAdessoQui(code),
                )
            }

            /*
             * Se la finestra contiene solo corse gia' andate si sposta avanti da
             * sola. Succede a fine giornata e nelle stazioni piccole: lasciare
             * una lista vuota bloccherebbe anche lo scorrimento infinito, che
             * senza righe non ha nulla su cui scattare.
             */
            var grezzi = fetch(code, nextFrom, dalle)
            var righe = grezzi.daMostrare(dalle)
            var tentativi = 0
            while (righe.isEmpty() && grezzi.isNotEmpty() && tentativi < EXTRA_WINDOWS) {
                tentativi++
                nextFrom = nextFrom.plusMinutes(WINDOW_MINUTES)
                grezzi = fetch(code, nextFrom, dalle)
                righe = grezzi.daMostrare(dalle)
            }
            // Le fonti si mangiano l'annullamento nei loro runCatching: un giro
            // fermato a meta' arriverebbe fin qui con le righe di prima.
            ensureActive()
            val entries = righe.map { it.entry }

            /*
             * Se si e' andati avanti, la prima finestra aveva corse: tutte gia'
             * passate. Conta anche se l'ultima e' vuota — la notte dopo l'ultimo
             * treno, la domenica di una linea feriale — o si direbbe «nessun treno
             * tracciato» a una stazione dove i treni oggi ci sono stati.
             */
            val avanzato = grezzi.isNotEmpty() || tentativi > 0
            _state.update {
                it.copy(
                    loading = false,
                    entries = entries,
                    giorni = righe.associate { r -> key(r.entry) to r.quando.toLocalDate() },
                    loadedOnce = true,
                    /*
                     * Vuoto puo' voler dire tre cose diverse e l'utente ha
                     * diritto di distinguerle: nessun treno, treni che esistono
                     * ma di cui nessuna fonte pubblica ritardi, oppure una
                     * giornata finita.
                     */
                    message = when {
                        entries.isNotEmpty() -> null
                        // «Per oggi» su un'altra ora non sarebbe vero: si dice da quando.
                        avanzato && dalle != null ->
                            (if (_state.value.mode == BoardMode.ARRIVALS) "Qui non arriva nulla"
                            else "Da qui non parte nulla") +
                                " nelle ore dopo le " + dalle.toLocalTime() + "."
                        avanzato ->
                            (if (_state.value.mode == BoardMode.ARRIVALS) "Qui non arriva piu' nulla per oggi."
                            else "Da qui non parte piu' nulla per oggi.") +
                                System.lineSeparator() + System.lineSeparator() +
                                "Le corse rimaste in questa fascia sono gia' passate."
                        else ->
                            "Nessun treno tracciato in questa fascia oraria." +
                                System.lineSeparator() + System.lineSeparator() +
                                "Il tabellone mostra solo corse con ritardo e binario " +
                                "rilevati. Se la stazione e' interessata da lavori o " +
                                "sospensioni, la ricerca per tratta indica cosa circola " +
                                "e da quando."
                    },
                )
            }

            recuperaSoppresse(code)
        }
    }

    /**
     * Blocco successivo: si sposta la finestra in avanti e si concatena.
     *
     * Le finestre si sovrappongono di qualche minuto, quindi i doppioni vanno
     * tolti: senza, lo stesso treno comparirebbe due volte a cavallo fra un
     * blocco e l'altro.
     *
     * **Una finestra vuota non e' la fine.** Lo era, e la notte bastava a
     * chiudere l'elenco: a Monza, scorrendo dalle 22, ci si fermava alle 00:32
     * con «Fine dell'elenco», e il primo treno del mattino non arrivava mai
     * (riprodotto il 05/12/2026). Si va avanti finche' non torna qualcosa, fino
     * a [NOTTE_MINUTI]: oltre, la stazione e' davvero senza treni.
     */
    fun loadMore() {
        val s = _state.value
        val code = s.station?.rfiCode ?: return
        if (s.loading || s.loadingMore || s.noMore || !s.loadedOnce) return

        altri = viewModelScope.launch {
            _state.update { it.copy(loadingMore = true) }
            val dalle = _state.value.dalle
            val seen = _state.value.entries.mapTo(mutableSetOf()) { key(it) }
            var fresh: List<Riga>
            var saltati = 0L
            do {
                nextFrom = nextFrom.plusMinutes(WINDOW_MINUTES)
                saltati += WINDOW_MINUTES
                fresh = fetch(code, nextFrom, dalle).daMostrare(dalle).filter { key(it.entry) !in seen }
                // Come in [load]: un giro fermato non deve aggiungere niente.
                ensureActive()
            } while (fresh.isEmpty() && saltati < NOTTE_MINUTI)

            _state.update {
                it.copy(
                    loadingMore = false,
                    entries = it.entries + fresh.map { r -> r.entry },
                    giorni = it.giorni + fresh.associate { r -> key(r.entry) to r.quando.toLocalDate() },
                    noMore = fresh.isEmpty(),
                )
            }

            recuperaSoppresse(code)
        }
    }

    /**
     * Le sorgenti del tabellone, interrogate insieme.
     *
     * ViaggiaTreno copre l'intera rete RFI, comprese le stazioni del Passante
     * milanese. Le altre tre esistono perche' quella rete non e' tutta la
     * ferrovia italiana: Italo circola su RFI ma non viene pubblicato,
     * Ferrotramviaria e la Vigezzina non ci circolano affatto.
     *
     * Ognuna sa dire da sola se la stazione la riguarda, e fuori dal proprio
     * territorio non tocca la rete: a Roma Termini le tre aggiunte costano zero
     * chiamate.
     */
    private suspend fun fetch(code: String, at: ZonedDateTime, dalle: LocalDateTime?): List<Riga> = coroutineScope {
        val arrivi = _state.value.mode == BoardMode.ARRIVALS
        /*
         * Italo, Ferrotramviaria e le svizzere hanno un tabellone di adesso e
         * basta: su un'altra ora le loro righe sarebbero di adesso spacciate per
         * quell'ora, e su un altro giorno quelle di stasera date per domani.
         * Restano fuori, e la schermata lo dice ([soloAdessoQui]).
         */
        val soloAdesso = dalle == null

        /*
         * Sulle reti che non sono RFI non si chiede a ViaggiaTreno.
         *
         * Non e' solo una chiamata sprecata: quei codici — `FNB1110`, `VIG…` —
         * non sono codici RFI, e mandarli a ViaggiaTreno significa interrogarlo
         * per una stazione che per lui non esiste.
         */
        /*
         * Per la Svizzera si guarda `soloSvizzera`, non `covers`.
         *
         * Chiasso e Bellinzona hanno anche un codice RFI: la stazione e' una
         * sola e il suo tabellone si compone di due fonti. Trattarle come fuori
         * rete spegnerebbe ViaggiaTreno proprio dove ha qualcosa da dire — a
         * Chiasso quattordici corse verso l'Italia.
         */
        /*
         * E basta il prefisso, senza il registro ([reteFuoriRfi]). Una fermata
         * nuova di una di quelle reti, che il registro ancora non ha, arriva lo
         * stesso da dentro una corsa: Andria Nord (`FNB1171`), dal 13/12/2026 sui
         * bus fra Andria e Barletta, toccata nel percorso si sarebbe aperta come
         * stazione RFI, chiedendo a ViaggiaTreno. I codici veri di RFI e di
         * Trenord sono `S` e cinque cifre (Le Frecce, il catalogo RFI e `CodiciTrenord`,
         * controllati il 05/12/2026): con quei prefissi c'e' solo cio' che l'app inventa.
         */
        val fuoriRete = reteFuoriRfi(code) != null ||
            fnb.covers(code) || svizzera.soloSvizzera(code) || eav.covers(code) || arst.covers(code)

        val rfi = async {
            if (DataSource.TRENITALIA !in sources || fuoriRete) emptyList()
            else if (arrivi) trains.arrivals(code, at) else trains.departures(code, at)
        }
        /*
         * Italo va chiesto a parte, perche' su ViaggiaTreno non c'e'.
         *
         * Non e' una lacuna occasionale: di NTV quel tabellone non ha una riga,
         * ne' oggi ne' mai. A Roma Termini significava mostrare i Frecciarossa
         * e non gli Italo dallo stesso binario. Fuori dalle 59 stazioni che
         * servono, [ItaloRepository.covers] dice di no e non si chiede niente.
         */
        val ntv = async {
            if (soloAdesso && DataSource.ITALO in sources && italo.covers(code)) {
                runCatching { italo.board(code, arrivi) }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
        }

        /*
         * Ferrotramviaria: la Bari - Barletta e il servizio per l'aeroporto.
         *
         * Bitonto, Terlizzi, Ruvo, Corato e Andria sulla rete nazionale non
         * hanno stazione: quei treni non stanno in nessuna delle altre
         * sorgenti. Fuori dalle sue 26 fermate [FnbRepository.covers] dice di no
         * e non si chiede niente.
         */
        val nordBarese = async {
            if (soloAdesso && DataSource.FNB in sources && fnb.covers(code)) {
                runCatching { fnb.board(code, arrivi) }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
        }

        /*
         * La Vigezzina, che sta nell'orario svizzero e non in quello italiano.
         *
         * Gli arrivi escono come orario e basta: l'origine c'e', il tempo reale
         * di quel tabellone no. Vedi [SvizzeraRepository].
         */
        val vigezzina = async {
            if (soloAdesso && DataSource.SVIZZERA in sources && svizzera.covers(code)) {
                runCatching { svizzera.board(code, arrivi) }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
        }

        /*
         * EAV: Circumvesuviana, Cumana, Circumflegrea e suburbane napoletane.
         *
         * Sorrento, Pompei Scavi ed Ercolano non sono su RFI: quelle corse non
         * stanno in nessun'altra sorgente. Fuori dalle sue fermate
         * [EavRepository.covers] dice di no e non si chiede niente.
         *
         * Riceve la data come ARST, e per lo stesso motivo: ha un orario oltre
         * al tabellone, quindi sa rispondere anche per i giorni futuri e per le
         * stazioni delle altre reti EAV, che un monitor non ce l'hanno. Quelle
         * righe escono con `realtime = false`. Senza passargliela, il tabellone
         * di domani mostrava le corse di oggi.
         */
        val vesuviana = async {
            if (DataSource.EAV in sources && eav.covers(code)) {
                runCatching { eav.tabellone(code, arrivi, at.toLocalDate()) }.getOrNull()
            } else {
                null
            }
        }

        /*
         * ARST: le ferrovie sarde, e l'unica sorgente che non sia in tempo reale.
         *
         * Non c'e' niente da interrogare — ARST non pubblica tabelloni — quindi
         * qui non si tocca la rete: si legge l'orario imbarcato. Ne segue che e'
         * anche l'unica a saper rispondere per un giorno diverso da oggi, ed e'
         * il motivo per cui riceve la data invece di limitarsi ad "adesso".
         *
         * Le sue righe escono con `realtime = false`: il tabellone le mostra
         * come orario previsto, non come corse confermate puntuali.
         */
        val sardegna = async {
            if (DataSource.ARST in sources && arst.covers(code)) {
                runCatching { arst.board(code, arrivi, at.toLocalDate()) }
                    .getOrDefault(emptyList())
            } else {
                emptyList()
            }
        }

        /*
         * Il giorno di ogni riga: vedi [Riga]. Le finestre — ViaggiaTreno, Italo,
         * Ferrotramviaria, le svizzere, il monitor EAV — danno corse vicine all'ora
         * chiesta, e il giorno si legge da li'. Gli orari di giornata intera — ARST
         * sempre, EAV quando il monitor tace o il giorno non e' oggi — rispondono
         * per il giorno chiesto, e quello e' il giorno di tutte le loro righe.
         */
        val finestra = at.toLocalDateTime()
        val eavRisposta = vesuviana.await()
        val dallaFinestra = rfi.await() + ntv.await() + nordBarese.await() + vigezzina.await() +
            eavRisposta?.takeUnless { it.dallOrario }?.righe.orEmpty()
        val dallOrario = sardegna.await() + eavRisposta?.takeIf { it.dallOrario }?.righe.orEmpty()
        (
            dallaFinestra.map { Riga(it, it.quandoDa(finestra)) } +
                dallOrario.map { Riga(it, it.quandoDa(finestra, giornoCerto = finestra.toLocalDate())) }
            )
            .distinctBy { key(it.entry) }
            .sortedBy { it.reale }
    }


    /**
     * Rimette in tabellone le corse soppresse.
     *
     * ViaggiaTreno un treno soppresso lo cancella dall'esistenza: non e' fra le
     * partenze, `cercaNumeroTreno` non lo trova e `andamentoTreno` risponde 204.
     * Chi quel treno lo stava aspettando non lo vede barrato, non lo vede
     * affatto, e il tabellone gli racconta che non era previsto. Verificato sull'
     * S5 11862 del 27 agosto 2026, soppresso da Pioltello a Varese: per
     * ViaggiaTreno non e' mai esistito.
     *
     * Trenord invece la corsa la tiene, con le fermate marcate soppresse. Si
     * prende quindi il suo orario di stazione, si guarda chi manca nella fascia
     * gia' mostrata, e a quei pochi si chiede com'e' andata: chi risulta
     * soppresso torna in elenco, al proprio posto e barrato.
     *
     * Costa una chiamata per stazione, 17 KB compressi e tenuta cinque minuti,
     * piu' una piccola per ogni sospetto. Fuori dall'area Trenord l'orario torna
     * vuoto e non si chiede altro: Roma Termini non paga niente.
     */
    private fun recuperaSoppresse(code: String) {
        if (DataSource.TRENORD !in sources) return
        /*
         * L'orario di stazione di Trenord e' quello di oggi, e di oggi e' lo stato
         * che si chiede ai sospetti. Su un tabellone di un altro giorno direbbe
         * soppresso domani un treno che e' saltato stamattina.
         */
        val dalle = _state.value.dalle
        if (dalle != null && dalle.toLocalDate() != oggiInItalia()) return
        viewModelScope.launch {
            val arrivi = _state.value.mode == BoardMode.ARRIVALS
            // Lo stesso orario che dice a chi chiedere i binari: vedi [orarioTrenord].
            val orario = orarioTrenord?.let { runCatching { it.await() }.getOrNull() }
                ?: runCatching { trenord.timetable(code, arrivi) }.getOrDefault(emptyList())
            if (orario.isEmpty()) return@launch

            val ora = riferimento(dalle)
            val mostrate = _state.value.entries
            /*
             * Solo dentro la fascia gia' in elenco. Oltre, il tabellone non
             * arriva ancora, e interrogare corse che nessuno sta guardando
             * sarebbe traffico speso per righe che non compariranno.
             *
             * Se l'elenco e' vuoto vale la finestra di una pagina: e' il caso in
             * cui questo serve di piu', perche' una stazione dove ViaggiaTreno
             * non mostra niente puo' essere una stazione dove oggi e' soppresso
             * tutto.
             */
            val finestra = mostrate.maxOfOrNull { it.minutesFrom(ora) } ?: WINDOW_MINUTES.toInt()
            val gia = mostrate.mapTo(mutableSetOf()) { it.trainRef.number }

            /*
             * E solo fino a mezzanotte, per lo stesso motivo: ora che lo scorrimento
             * scavalca la notte ([loadMore]), la fascia mostrata arriva a domani
             * mattina, e le corse di quelle ore nell'orario di oggi sono quelle gia'
             * fatte stamattina.
             */
            val minutoDiOra = ora.toSecondOfDay() / 60
            val sospette = orario
                .filter { it.trainRef.number !in gia && it.trainRef.number !in chieste }
                .filter { val m = it.minutesFrom(ora); m in 0..finestra && minutoDiOra + m < MINUTI_GIORNO }
                .take(MAX_SOSPETTE)
            if (sospette.isEmpty()) return@launch
            chieste += sospette.map { it.trainRef.number }

            val soppresse = coroutineScope {
                sospette.map { riga ->
                    async {
                        val stato = runCatching {
                            limite.withPermit { trenord.trainStatus(riga.trainRef.number) }
                        }.getOrNull() ?: return@async null

                        /*
                         * Due cose diverse, e chi aspetta in stazione ha diritto
                         * di distinguerle: la corsa cancellata del tutto, e la
                         * corsa che oggi circola ma qui non ferma piu' perche' e'
                         * limitata. In entrambi i casi quel treno non lo prendi.
                         */
                        val quiSoppressa = stato.stops
                            .firstOrNull { stessaStazione(it.stationCode, code) }
                            ?.status == StopStatus.CANCELLED
                        val comeSta = when {
                            stato.state == TrainState.CANCELLED -> TrainState.CANCELLED
                            quiSoppressa -> TrainState.PARTIALLY_CANCELLED
                            else -> return@async null
                        }

                        riga.copy(
                            state = comeSta,
                            // Su una corsa soppressa per intero non resta un
                            // capolinea vivo: vale quello di tabella, e negli
                            // arrivi e' l'origine della corsa.
                            direction = stato.terminus(arrivi)
                                ?: (if (arrivi) stato.origin ?: stato.stops.firstOrNull()?.stationName else null)
                                ?: riga.direction,
                            label = stato.label.ifBlank { riga.label },
                        )
                    }
                }.awaitAll().filterNotNull()
            }
            if (soppresse.isEmpty()) return@launch

            _state.update { s ->
                val chiavi = s.entries.mapTo(mutableSetOf()) { key(it) }
                val nuove = soppresse.filter { key(it) !in chiavi }
                // Sono di oggi per costruzione: prima di mezzanotte, vedi sopra.
                val giorni = s.giorni + nuove.associate { key(it) to (dalle?.toLocalDate() ?: oggiInItalia()) }
                // In ordine col giorno di ogni riga, come in [fetch]: con l'ora sola,
                // le righe a piu' di dodici ore da adesso finirebbero in cima.
                val da = dalle ?: adessoInItalia()
                if (nuove.isEmpty()) s
                else s.copy(
                    entries = (s.entries + nuove).sortedBy { e -> Riga(e, e.quandoDa(da, giorni[key(e)])).reale },
                    giorni = giorni,
                    // Il messaggio spiegava un elenco vuoto che adesso non lo e' piu'.
                    message = if (s.entries.isEmpty()) null else s.message,
                )
            }
        }
    }

    /**
     * Chiede alla corsa com'e' davvero: dove finisce, e da che binario parte.
     *
     * Il tabellone di ViaggiaTreno sbaglia su tutte e due le cose, e la stessa
     * chiamata le corregge insieme.
     *
     * La destinazione: il REG 12977 da Acireale risulta diretto a Bicocca,
     * mentre il record della corsa dice Catania Aeroporto Fontanarossa in ogni
     * campo, orario compreso, e Bicocca non e' fra le sue fermate. Sul
     * tabellone di Acireale capita a due righe su dieci: troppo per fidarsi,
     * troppo poco per rinunciare al tabellone.
     *
     * Il binario: il tabellone arriva dopo il dettaglio, e un binario appena
     * assegnato ce l'ha solo la corsa. Il REG 22096 a Catania Centrale era nero
     * qui e verde aprendolo — vedi `conBinarioDa`. Sui treni Trenord si chiede
     * anche a Trenord, come fa il dettaglio: vedi [conBinariTrenord].
     *
     * Mentre si chiede, la pillola mostra il binario del tabellone con la
     * rotella accanto ([BoardUiState.binariInArrivo]): quel numero e' ancora
     * soltanto cio' che si sapeva, e chi guarda deve poterlo capire senza
     * aspettare di vederlo cambiare colore.
     *
     * Si domanda solo per le righe che l'utente ha davanti, una volta per corsa
     * e poche per volta: il tabellone compare subito col dato grezzo e si
     * corregge da se'. Chi non scorre non paga nulla.
     */
    fun verifica(entry: BoardEntry) {
        // Le corse Italo non stanno su ViaggiaTreno: chiederle sarebbe una
        // chiamata che fallisce sempre, e la destinazione l'hanno gia' detta loro.
        if (entry.trainRef.originCode.isBlank()) return
        // Una corsa che parte da domani in poi un andamento non ce l'ha ancora:
        // ViaggiaTreno risponde 204, e ogni riga di un tabellone di domani
        // costerebbe una chiamata a vuoto.
        val giorno = Instant.ofEpochMilli(entry.trainRef.departureDateMillis).atZone(ROME).toLocalDate()
        if (giorno.isAfter(oggiInItalia())) return
        val chiave = key(entry)
        if (chiave in verificate) return
        verificate += chiave
        val arrivi = _state.value.mode == BoardMode.ARRIVALS
        val stazione = _state.value.station?.rfiCode
        val orario = orarioTrenord
        _state.update { it.copy(binariInArrivo = it.binariInArrivo + chiave) }

        viewModelScope.launch {
            try {
                val nazionale = runCatching { limite.withPermit { trains.status(entry.trainRef) } }
                    .getOrNull() ?: return@launch
                val corsa = conBinariTrenord(nazionale, entry, stazione, orario)
                val vera = corsa.terminus(arrivi)?.takeIf { it.isNotBlank() }

                _state.update { s ->
                    s.copy(
                        entries = s.entries.map { riga ->
                            if (key(riga) != chiave) return@map riga
                            // Un treno fermo all'origine: la riga lo porta a zero,
                            // la corsa col ritardo che ha davvero.
                            val conBinario = (stazione?.let { riga.conBinarioDa(corsa, it) } ?: riga)
                                .conRitardoDa(corsa)
                            // Lo stesso nome in un'altra grafia non e' una correzione:
                            // resta quella del tabellone, gia' resa leggibile.
                            if (vera == null || vera.equals(riga.direction, ignoreCase = true)) conBinario
                            else conBinario.copy(direction = vera)
                        },
                    )
                }
            } finally {
                _state.update { it.copy(binariInArrivo = it.binariInArrivo - chiave) }
            }
        }
    }

    /**
     * I binari che ViaggiaTreno non ha, chiesti a Trenord: solo per i suoi
     * treni, e solo se a mancare e' proprio l'effettivo di questa stazione.
     *
     * Nelle stazioni lombarde il binario vero di un regionale spesso lo ha
     * soltanto Trenord — sul REG 2934 a Milano Centrale ViaggiaTreno dava il
     * programmato e Trenord l'effettivo, vedi `completaBinari` — e senza
     * chiederlo il tabellone lo diceva previsto dove il dettaglio lo dava
     * confermato. Lo stesso difetto del REG 22096 a Catania, da un'altra fonte.
     *
     * Quali treni siano suoi lo dice la corsa stessa, col `codiceCliente` di
     * ViaggiaTreno ([TrainStatus.impresa]): un Frecciarossa a Milano Centrale, o
     * qualunque treno a Catania, non costa nessuna chiamata. Dove la corsa non lo
     * dice resta l'orario di stazione di Trenord, che il tabellone scarica
     * comunque per i soppressi ([orarioTrenord]).
     */
    private suspend fun conBinariTrenord(
        corsa: TrainStatus,
        entry: BoardEntry,
        stazione: String?,
        orario: Deferred<List<BoardEntry>>?,
    ): TrainStatus {
        if (DataSource.TRENORD !in sources || stazione == null || orario == null) return corsa
        // Col ritardo dedotto si chiede comunque: Trenord puo' averlo visto partire.
        if (!corsa.ritardoDedotto && entry.conBinarioDa(corsa, stazione).actualPlatform != null) return corsa
        when (corsa.impresa) {
            Imprese.TRENORD -> Unit
            null -> {
                val suoi = runCatching { orario.await() }.getOrDefault(emptyList())
                if (suoi.none { it.trainRef.number == entry.trainRef.number }) return corsa
            }
            else -> return corsa
        }
        val giorno = Instant.ofEpochMilli(entry.trainRef.departureDateMillis).atZone(ROME).toLocalDate()
        return runCatching { limite.withPermit { trains.completaBinari(corsa, giorno) } }
            .getOrDefault(corsa)
    }

    private fun key(e: BoardEntry) = chiaveRiga(e)

    private companion object {
        /** Ampiezza della finestra restituita da ViaggiaTreno, misurata. */
        const val WINDOW_MINUTES = 90L

        /** Quante finestre saltare quando sono tutte di corse gia' andate. */
        const val EXTRA_WINDOWS = 2

        /**
         * Il vuoto piu' lungo che lo scorrimento attraversa prima di dire «Fine
         * dell'elenco»: la notte di una stazione piccola, dall'ultimo treno della
         * sera al primo del mattino. Sono al piu' sei finestre, una chiamata
         * ciascuna, e solo a chi scorre fin li'.
         */
        const val NOTTE_MINUTI = 8 * 60L

        /** Il tabellone aperto da una corsa parte un quarto d'ora prima del passaggio. */
        const val ANTICIPO_MINUTI = 15L

        /**
         * Sotto questo scarto da adesso il tabellone resta su adesso: la sua prima
         * finestra copre gia' quell'ora, e ha in piu' i tabelloni che sanno solo
         * il presente.
         */
        const val VICINO_MINUTI = 30L

        const val MINUTI_GIORNO = 24 * 60

        /**
         * Quanti sospetti interrogare per volta.
         *
         * I soppressi sono pochi anche nelle giornate storte: alzare il tetto
         * significherebbe pagare chiamate per corse che semplicemente non sono
         * tracciate, non per corse cancellate.
         */
        const val MAX_SOSPETTE = 6
    }

    /**
     * Propone le stazioni piu' vicine, senza aprirne nessuna.
     *
     * Chiamata dopo che il permesso e' stato concesso: la posizione arriva dalla
     * UI. La piu' vicina in linea d'aria non e' sempre quella che serve: dentro
     * un nodo urbano ce ne sono tre nel raggio di un chilometro, e quale sia la
     * propria lo sa solo chi ci sta in mezzo.
     */
    fun proposeNearest(latitude: Double, longitude: Double) {
        viewModelScope.launch {
            _state.update { it.copy(locatingNearest = true, message = null) }
            val vicine = runCatching { stationsRepo.nearest(latitude, longitude) }
                .getOrDefault(emptyList())
            _state.update { it.copy(locatingNearest = false) }
            when {
                vicine.isEmpty() -> _state.update {
                    it.copy(message = "Nessuna stazione trovata nei dintorni.")
                }
                // Con una sola candidata non c'e' niente da scegliere.
                vicine.size == 1 -> select(vicine.first().station)
                else -> _state.update {
                    it.copy(nearby = vicine, suggestions = emptyList(), suggestionsOpen = true)
                }
            }
        }
    }

    fun onLocationUnavailable(reason: String) {
        _state.update { it.copy(locatingNearest = false, message = reason) }
    }

    fun setLocating(active: Boolean) {
        _state.update { it.copy(locatingNearest = active) }
    }
}
