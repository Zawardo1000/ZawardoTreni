package it.zawardo.treni.service

import it.zawardo.treni.ui.common.ORA_DEL_GIORNO
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import it.zawardo.treni.R
import it.zawardo.treni.ServiceLocator
import it.zawardo.treni.domain.model.reteConStazioniProprie
import it.zawardo.treni.domain.model.oggiInItalia
import it.zawardo.treni.domain.model.adessoInItalia
import it.zawardo.treni.domain.model.DataSource
import it.zawardo.treni.domain.model.Stop
import it.zawardo.treni.domain.model.StopStatus
import it.zawardo.treni.domain.model.TrainRef
import it.zawardo.treni.domain.model.TrainState
import it.zawardo.treni.domain.model.TrainStatus
import it.zawardo.treni.domain.model.variazione
import it.zawardo.treni.domain.model.indiceFermata
import it.zawardo.treni.domain.model.stessoBinario
import it.zawardo.treni.ui.common.stateLabel
import it.zawardo.treni.ui.train.CaricatoreCorsa
import it.zawardo.treni.ui.MainActivity
import it.zawardo.treni.ui.TrattaViaggio
import it.zawardo.treni.ui.comeJson
import it.zawardo.treni.ui.tratteDaJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * Segui treno: sorveglia la partenza dalla **tua** stazione e avvisa quando lo
 * scarto cambia di oltre 3 minuti.
 *
 * Fin quando, lo sceglie chi tocca la campanella ([OpzioniSegui], dal
 * 28/10/2026). Di serie il monitoraggio si chiude quando il treno lascia la
 * stazione dove sali: lo scopo e' prenderlo, e da li' non c'e' piu' niente su
 * cui agire. Chi lo vuole fino alla discesa lo chiede, e allora a bordo i
 * ritardi aggiornano la notifica in silenzio e puo' suonare un «preparati a
 * scendere».
 *
 * **Una notifica sola.** Non un avviso per ogni novita' accanto alla notifica
 * permanente: la permanente stessa si aggiorna, mette la novita' in testa, e
 * suona solo quando la novita' e' di quelle su cui si agisce — vedi [annuncia].
 *
 * **Un viaggio, non un treno.** Su una soluzione con cambio le corse si seguono
 * *tutte insieme*, in una notifica sola: mentre sei sul primo treno la cosa che
 * ti interessa e' se la coincidenza regge, e quella la sa solo chi guarda tutti
 * e due. Ogni tratta esce dalla notifica quando hai superato la stazione dove
 * scendi — vedi [Sorvegliata.finita] — e quando esce l'ultima la notifica se ne
 * va da sola. Sulla corsa singola, dove non esiste una discesa dichiarata, la
 * regola resta quella di sempre: si chiude alla partenza da dove sali.
 *
 * **Perche' un foreground service.** L'intervallo periodico minimo di
 * WorkManager e' 15 minuti, imposto dal sistema; JobScheduler e AlarmManager in
 * Doze non scendono sotto i ~9 minuti. Per stare al minuto resta solo questa
 * strada, e Android in cambio pretende una notifica permanente.
 *
 * **Perche' il wake lock.** Un foreground service tiene vivo il processo ma non
 * tiene sveglia la CPU: `delay()` non e' una sveglia. A schermo spento il giro
 * salta e riprende solo riaccendendo, che e' precisamente il modo in cui questa
 * funzione risulta inutile. Ma tenerla sveglia serve solo a ridosso di un evento:
 * prima dorme, e a svegliarla e' una sveglia di sistema — vedi [dormi].
 *
 * **Come si contiene il consumo.** Non riducendo l'affidabilita', ma diradando
 * le chiamate quando non servono: il costo dominante e' la radio che si accende,
 * non la CPU inattiva. Un'ora prima della partenza il ritardo non cambia di
 * minuto in minuto, negli ultimi dieci si'. Con piu' tratte ognuna ha la sua
 * scadenza: la coincidenza di fra due ore non si interroga al minuto solo
 * perche' il treno su cui sei sta per partire.
 */
class TrainFollowService : Service() {

    /**
     * Una corsa sotto osservazione, con la memoria di cio' che e' gia' stato
     * annunciato.
     *
     * Lo stato degli avvisi e' per corsa e non per servizio: due treni dello
     * stesso viaggio hanno ritardi e binari propri, e una soglia condivisa
     * avrebbe fatto tacere il secondo ogni volta che si era appena parlato del
     * primo.
     */
    private class Sorvegliata(val tratta: TrattaViaggio) {

        /** Scarto dell'ultimo avviso emesso, non dell'ultimo rilevamento. */
        var lastAlertedDelay: Int? = null

        /**
         * Una lettura di questa corsa ha gia' visto il treno muoversi. Da li' un
         * ritardo dedotto non e' una notizia ma un buco nei dati: vedi `maybeAlert`.
         */
        var vistaMuoversi = false

        /** La soppressione si annuncia una volta sola, non a ogni giro. */
        var alertedCancellation = false

        /**
         * Il binario dell'ultimo avviso sulla fermata di salita.
         *
         * Serve a distinguere le due cose che succedono al binario: la **prima
         * assegnazione**, che nelle stazioni grandi arriva un quarto d'ora prima
         * della partenza, e il **cambio**, che arriva quando sei gia' sul
         * marciapiede sbagliato. La prima si annuncia perche' e' quello che
         * stavi aspettando, il secondo perche' altrimenti perdi il treno.
         */
        var lastAlertedPlatform: String? = null

        /**
         * Distingue "binario non ancora letto" da "binario che non c'e'".
         *
         * Senza, il primo giro senza binario e la prima assegnazione sarebbero
         * indistinguibili, e l'avviso che serve davvero — quello che dice da
         * dove parti — non partirebbe mai.
         */
        var platformRead = false

        /** L'ultima lettura riuscita, che e' cio' che si scrive in notifica. */
        var status: TrainStatus? = null
        var boarding: Stop? = null
        var alighting: Stop? = null

        /** Corsa gia' risolta: si fa una volta sola, all'avvio. */
        var ref: TrainRef? = null
        var risolta = false

        /** Quando tocca di nuovo a questa corsa: vedi `prossimoGiro`. */
        var prossimoGiro: Long = 0L

        /**
         * Letture andate a vuoto **prima** di aver mai visto questa corsa.
         *
         * Serve a non restare accesi per sempre dietro a un numero che nessuna
         * fonte conosce: capita su un viaggio misto, dove una gamba puo' stare
         * fuori da ogni servizio in tempo reale. Dopo qualche tentativo quella
         * corsa esce di scena in silenzio — non c'e' niente da annunciare, non
         * si e' mai saputo niente — e le altre proseguono.
         */
        var vuoti = 0

        /** Finita: e' uscita dalla notifica e non si interroga piu'. */
        var finita = false

        /** Il «preparati a scendere» e' suonato, o non serve piu': vedi `controllaDiscesa`. */
        var preparata = false

        val numero: String get() = tratta.numero.orEmpty()

        /**
         * Vero se si sale da una rete con stazioni proprie — EAV, ARST,
         * Ferrotramviaria — che ViaggiaTreno non ha: vedi come si legge in
         * [comeNelDettaglio]. Il codice di salita basta a riconoscerla, perche'
         * quelle stazioni hanno un codice sintetico tutto loro.
         */
        val reteSua: Boolean get() = reteConStazioniProprie(tratta.salitaRfi)

        /**
         * Vero se di questa corsa **nessuno rileva i passaggi**: le reti con
         * stazioni proprie, e Italo quando la corsa viene dal tabellone invece
         * che dal suo dettaglio. Vedi `haFinito`: li' la fine la da' l'orologio.
         */
        val senzaRilevamenti: Boolean
            get() = (reteSua || status?.category.equals("Italo", ignoreCase = true)) &&
                status?.stops?.none { it.detected } != false

        /**
         * La corsa come la apre il dettaglio: la cascata intera, che comprende
         * le reti con stazioni proprie (orario del giorno, e il ritardo dove la
         * rete lo pubblica, come il pianificatore EAV) e Italo, che ViaggiaTreno
         * non ha.
         */
        suspend fun comeNelDettaglio(giorno: LocalDate): TrainStatus? = CaricatoreCorsa(
            trainNumber = numero,
            date = giorno,
            boardingCode = tratta.salitaRfi,
            boardingAt = tratta.partenzaNota,
            boardingName = tratta.salitaNome,
            alightingCode = tratta.discesaRfi,
            alightingName = tratta.discesaNome,
            origineCorsa = tratta.origineRfi,
        ).carica()

        /**
         * Il nome della stazione come lo scriviamo in notifica: quello del
         * viaggio se c'e', altrimenti quello della corsa. Seguendo un treno
         * solo dal tabellone il primo non esiste, e "Parte da  alle 18:09"
         * sarebbe una frase con un buco in mezzo.
         */
        val nomeSalita: String
            get() = tratta.salitaNome.ifBlank { boarding?.stationName.orEmpty() }

        val nomeDiscesa: String
            get() = tratta.discesaNome.ifBlank { alighting?.stationName.orEmpty() }

        /**
         * L'evento che questa corsa sta aspettando, e da cui dipende ogni quanto
         * la si interroga: la partenza da dove sali finche' non sei salito, poi
         * l'arrivo dove scendi.
         */
        fun prossimoEvento(): LocalDateTime? {
            val salito = boarding?.let { it.status == StopStatus.DONE || it.actualDeparture != null }
            return if (salito == true) {
                alighting?.effectiveArrival ?: alighting?.scheduledArrival ?: tratta.arrivoNoto
            } else {
                boarding?.effectiveDeparture ?: boarding?.scheduledDeparture ?: tratta.partenzaNota
            }
        }
    }

    private val job = SupervisorJob()
    private val scope = CoroutineScope(job)
    private var pollJob: Job? = null

    private var sorvegliate: List<Sorvegliata> = emptyList()

    private var opzioni = OpzioniSegui()

    /** L'ultima cosa successa, che la notifica mette in testa: vedi [annuncia]. */
    private class Novita(val titolo: String, val dettaglio: String?, val quando: Long)

    private var novita: Novita? = null

    /** Fra le novita' di questo giro ce n'e' una che deve suonare. */
    private var daSuonare = false

    /** Ora dell'ultimo giro riuscito: e' cio' che dice se il servizio e' vivo. */
    private var lastPollAt: LocalDateTime? = null

    private var wakeLock: PowerManager.WakeLock? = null

    /** Interrompe l'attesa del giro quando suona la sveglia: vedi [dormi]. */
    private val risveglio = Channel<Unit>(Channel.CONFLATED)

    private val svegliaDelGiro = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Il sistema tiene sveglia la CPU solo finche' dura questo metodo.
            if (pollJob?.isActive != true) return
            acquireWakeLock()
            risveglio.trySend(Unit)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels(this)
        ContextCompat.registerReceiver(
            this,
            svegliaDelGiro,
            IntentFilter(ACTION_GIRO),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopFollowing()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_AGGIORNA) {
            if (pollJob?.isActive == true) aggiorna(opzioniDaJson(intent.getStringExtra(EXTRA_OPZIONI)))
            // REDELIVER anche qui: rifatto dopo l'avvio, al riavvio del processo
            // ritrova le scelte nuove e non quelle di partenza.
            return START_REDELIVER_INTENT
        }

        val tratte = intent?.getStringExtra(EXTRA_TRATTE)?.let { tratteDaJson(it) }
            .orEmpty()
            .filter { it.numero != null }
        if (tratte.isEmpty()) return START_NOT_STICKY
        val nuove = opzioniDaJson(intent?.getStringExtra(EXTRA_OPZIONI))

        // Riavvio sullo stesso viaggio: non azzerare lo storico degli avvisi,
        // altrimenti la soglia dei 3 minuti riparte da capo.
        val stesse = sorvegliate.map { it.tratta } == tratte
        if (stesse && pollJob?.isActive == true) {
            aggiorna(nuove)
            return START_REDELIVER_INTENT
        }

        sorvegliate = tratte.map { Sorvegliata(it) }
        imposta(nuove)
        novita = null
        daSuonare = false
        lastPollAt = null

        // L'ultimo messaggio del viaggio di prima: da qui parla quello nuovo.
        NotificationManagerCompat.from(this).cancel(NOTIF_FINALE_ID)
        startForegroundSafely(
            buildOngoing(titolo(), "Ricerca dello stato in corso…", null, null, suona = false),
        )
        _followed.value = tratte.mapNotNull { it.numero }.toSet()
        acquireWakeLock()
        armaGuardia()
        startPolling()

        // REDELIVER e non STICKY: con STICKY il sistema puo' riavviare il servizio
        // con Intent nullo, e senza le tratte non saprebbe cosa seguire.
        return START_REDELIVER_INTENT
    }

    /**
     * Android 15 concede ai foreground service `dataSync` 6 ore ogni 24, poi
     * chiama questo metodo. Chi non lo implementa non viene fermato: viene
     * terminato con un ANR.
     *
     * Con la chiusura alla partenza non dovrebbe mai scattare, ma una rete che
     * non risponde per mezza giornata basterebbe ad arrivarci.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        notifyStoppedByBudget()
        termina()
    }

    @Deprecated("Sostituito da onTimeout(startId, fgsType) in Android 15")
    override fun onTimeout(startId: Int) {
        notifyStoppedByBudget()
        termina()
    }

    private fun imposta(nuove: OpzioniSegui) {
        opzioni = nuove
        _opzioni.value = nuove
    }

    /**
     * Il pannello riaperto mentre si segue: cambiano le scelte, non la memoria
     * degli avvisi. Un avviso di discesa diverso deve poter suonare anche se il
     * precedente aveva gia' suonato, e il giro riparte subito: la fermata nuova
     * puo' essere fra due minuti, e il ciclo poteva dormire per cinque.
     */
    private fun aggiorna(nuove: OpzioniSegui) {
        if (nuove.avvisoDiscesa != opzioni.avvisoDiscesa) sorvegliate.forEach { it.preparata = false }
        imposta(nuove)
        sorvegliate.forEach { it.prossimoGiro = 0L }
        startPolling()
    }

    // ------------------------------------------------------------- polling

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            val trains = ServiceLocator.trainStatusRepository

            /*
             * Letto una volta sola: e' un interruttore, non un dato che cambia
             * durante la corsa, e questo giro deve costare il meno possibile.
             */
            val trenordAcceso = DataSource.TRENORD in runCatching {
                ServiceLocator.settings.enabledSources.first()
            }.getOrDefault(DataSource.defaultEnabled)

            while (isActive) {
                withContext(Dispatchers.Main.immediate) {
                    getSystemService(AlarmManager::class.java)?.cancel(svegliaGiro())
                    risveglio.tryReceive()
                    acquireWakeLock()
                }
                val ora = System.currentTimeMillis()
                /*
                 * Solo le corse scadute. Ognuna ha la sua cadenza: quella su cui
                 * stai per salire si guarda al minuto, la coincidenza di fra due
                 * ore ogni cinque. Interrogarle tutte insieme moltiplicherebbe
                 * per tre le accensioni della radio senza dire niente di nuovo.
                 */
                val daFare = sorvegliate.filter { !it.finita && it.prossimoGiro <= ora }

                for (corsa in daFare) {
                    val giorno = corsa.tratta.giorno
                    if (!corsa.risolta && !corsa.reteSua) {
                        /*
                         * La corsa si risolve UNA volta sola. Risolverla a ogni
                         * giro costava una chiamata in piu' al minuto, ma
                         * soprattutto era fragile: lo stesso numero puo' avere
                         * piu' corse, e la scelta poteva cambiare spostando la
                         * notifica su un altro treno senza preavviso.
                         */
                        corsa.ref = runCatching {
                            trains.resolveFor(
                                corsa.numero, giorno, corsa.tratta.salitaRfi, corsa.tratta.partenzaNota,
                                origine = corsa.tratta.origineRfi,
                            )
                        }.getOrNull()
                        // Un giro annullato non ha risolto niente: vedi sotto.
                        ensureActive()
                        corsa.risolta = true
                    }

                    // Vero solo se la corsa l'ha data ViaggiaTreno: e' l'unico caso
                    // in cui ha senso chiedere a Trenord di completarne i binari.
                    var daViaggiaTreno = false
                    val status = runCatching {
                        val letto = if (corsa.reteSua) {
                            /*
                             * Le reti con stazioni proprie — EAV, ARST,
                             * Ferrotramviaria — ViaggiaTreno non le ha affatto:
                             * chiedergliele e' una chiamata buttata, e la notifica
                             * restava per sempre su «Ricerca dello stato in corso…»
                             * finche' il viaggio non smetteva di farsi seguire da
                             * solo (visto il 20/09/2026 seguendo Sorrento-Roma, con
                             * la Circumvesuviana in testa). Quelle corse le sa la
                             * loro rete, e la cascata che le interroga e' la stessa
                             * del dettaglio.
                             */
                            corsa.comeNelDettaglio(giorno)
                        } else {
                            val nazionale = corsa.ref?.let { trains.status(it) }
                                ?: trains.statusByNumber(
                                    corsa.numero,
                                    giorno,
                                    corsa.tratta.salitaRfi,
                                    corsa.tratta.partenzaNota,
                                    origine = corsa.tratta.origineRfi,
                                )
                            daViaggiaTreno = nazionale != null
                            /*
                             * Dove ViaggiaTreno tace resta la cascata intera, la
                             * stessa del dettaglio: e' il caso di **Italo**, che
                             * ViaggiaTreno non pubblica affatto e che dentro un
                             * viaggio misto e' proprio la gamba lunga. Senza, la sua
                             * notifica restava su «Ricerca dello stato in corso…»
                             * fino a spegnersi da sola.
                             */
                            nazionale ?: corsa.comeNelDettaglio(giorno)
                        }
                        /*
                         * Il binario e' la meta' del motivo per cui si segue un treno,
                         * e ViaggiaTreno da solo spesso non ce l'ha. Ma a Trenord si
                         * chiedono **solo le corse di ViaggiaTreno**: un numero EAV o
                         * Italo li' e' un altro treno, e i suoi binari finirebbero su
                         * questa corsa (e' il guasto dell'EAV 2093, in CLAUDE.md).
                         */
                        letto?.let {
                            if (trenordAcceso && daViaggiaTreno) trains.completaBinari(it, giorno) else it
                        }
                    }.getOrNull()

                    /*
                     * `runCatching` si mangia anche l'annullamento: senza questo
                     * controllo un giro annullato a meta' chiamata crede che la
                     * fonte abbia taciuto, e prosegue come se niente fosse.
                     */
                    ensureActive()

                    /*
                     * La scadenza si sposta anche quando la fonte tace, e prima
                     * di ogni altra cosa: senza, una corsa che non risponde
                     * resterebbe eternamente scaduta e il ciclo la richiederebbe
                     * ogni secondo — con la radio accesa a ogni giro.
                     */
                    corsa.prossimoGiro = prossimoGiro(corsa)
                    if (status == null) {
                        // L'avviso di discesa si regge anche sull'ultima lettura
                        // buona: vedi `controllaDiscesa`.
                        controllaDiscesa(corsa)
                        if (corsa.status == null && ++corsa.vuoti >= LETTURE_A_VUOTO) {
                            corsa.finita = true
                            /*
                             * E lo si dice. Prima la notifica spariva in silenzio,
                             * ferma su «Ricerca dello stato in corso…»: succede
                             * toccando la campanella dove non prende — nel
                             * sottopasso di una stazione, per dirne una — e chi
                             * l'aveva accesa restava convinto di essere seguito.
                             */
                            notifyMai(corsa)
                        }
                        continue
                    }

                    lastPollAt = adessoInItalia()
                    corsa.status = status
                    corsa.boarding = status.fermata(corsa.tratta.salitaRfi, corsa.tratta.partenzaNota)
                    corsa.alighting = discesaDi(corsa, status)

                    maybeAlert(corsa)
                    controllaDiscesa(corsa)

                    if (haFinito(corsa)) {
                        corsa.finita = true
                        notifyFinished(corsa)
                    }
                    // Ricalcolata con la lettura fresca: adesso si sa se sei
                    // gia' salito, e quindi quale evento si sta aspettando.
                    corsa.prossimoGiro = prossimoGiro(corsa)
                }

                /*
                 * La notifica si scrive sul thread principale, lo stesso di «Smetti
                 * di seguire», cosi' i due non si incrociano: un giro annullato
                 * qui non entra. Provato il 31/10/2026 con la chiamata appesa:
                 * l'annullamento svegliava il giro mentre `chiudi` stava ancora
                 * rilasciando il wake lock, e il giro ripubblicava la notifica a
                 * servizio chiuso, non piu' scorribile e col pulsante che non
                 * comandava piu' niente.
                 */
                val attesa = withContext(Dispatchers.Main.immediate) {
                    val vive = sorvegliate.filter { !it.finita }
                    if (vive.isEmpty()) {
                        termina()
                        return@withContext null
                    }

                    if (daFare.isNotEmpty()) {
                        armaGuardia()
                        updateOngoing(vive)
                        _followed.value = vive.map { it.numero }.toSet()
                    }

                    // Si dorme fino alla prima scadenza, non un secondo di piu'.
                    (vive.minOf { it.prossimoGiro } - System.currentTimeMillis())
                        .coerceIn(1_000L, POLL_FAR_MS)
                        .also { if (vive.none(::aRidosso)) dormi(it) }
                } ?: return@launch
                withTimeoutOrNull(attesa) { risveglio.receive() }
            }
        }
    }

    /**
     * Quando una corsa esce di scena.
     *
     * Le corse di cui nessuno rileva i passaggi — EAV, ARST, Ferrotramviaria,
     * Italo dal tabellone — fanno eccezione e si chiudono sull'orologio: vedi
     * sotto.
     *
     * Per le altre, il treno smette di riguardarti quando hai **superato la
     * stazione dove scendi**: prima no, perche' finche' ci sei sopra il suo
     * ritardo e' quello che decide se prendi la coincidenza. Con «smetti quando
     * parte» ([OpzioniSegui.finoAllaPartenza]) l'ultimo treno, o l'unico, si
     * chiude invece quando lascia la stazione da cui sali, che e' anche la
     * sola regola possibile quando una discesa non c'e'. Senza nemmeno la
     * salita, si chiude quando arriva a destinazione.
     */
    private fun haFinito(corsa: Sorvegliata): Boolean {
        /*
         * «Smetti quando parte» vale per l'ultimo treno: quelli prima arrivano
         * al cambio comunque, perche' il loro ritardo dice se la coincidenza
         * regge, ed e' la ragione per seguire un viaggio invece di un treno.
         */
        val allaPartenza = opzioni.finoAllaPartenza && corsa === sorvegliate.lastOrNull()
        /*
         * Le corse di cui nessuno rileva i passaggi — EAV, ARST, Ferrotramviaria,
         * e Italo quando il suo dettaglio tace — non dicono mai che una fermata e'
         * stata fatta: restano «da fare» anche un'ora dopo essere arrivate, e
         * nessuna delle prove qui sotto scatterebbe mai. Li' la fine la da'
         * l'orologio: passato l'orario previsto di dove scendi, con un margine,
         * non c'e' piu' niente da annunciare. Senza, seguirne una avrebbe tenuto
         * acceso il servizio per sempre.
         */
        if (corsa.senzaRilevamenti) {
            val arrivo = if (allaPartenza) {
                null
            } else {
                corsa.alighting?.let { it.projectedArrival ?: it.scheduledArrival } ?: corsa.tratta.arrivoNoto
            }
            val fine = arrivo
                ?: corsa.boarding?.let { it.projectedDeparture ?: it.scheduledDeparture }
                ?: corsa.tratta.partenzaNota
                ?: return false
            return adessoInItalia().isAfter(fine.plusMinutes(MARGINE_SENZA_RILEVAMENTI))
        }
        val discesa = corsa.alighting.takeUnless { allaPartenza }
        if (discesa != null) {
            return discesa.status == StopStatus.DONE ||
                discesa.status == StopStatus.CANCELLED ||
                discesa.actualArrival != null ||
                corsa.status?.state == TrainState.ARRIVED ||
                arrivoMaiRilevato(corsa, discesa)
        }
        val salita = corsa.boarding
        if (salita != null) {
            return salita.status == StopStatus.DONE ||
                salita.status == StopStatus.CANCELLED ||
                salita.actualDeparture != null
        }
        return corsa.status?.state == TrainState.ARRIVED
    }

    /**
     * La fonte risponde, ma dell'arrivo non dice niente ben oltre l'ora prevista:
     * un capolinea senza rilevamento non ha fermate dopo di se' che lo chiudano, e
     * il servizio resterebbe acceso fino al limite di Android.
     */
    private fun arrivoMaiRilevato(corsa: Sorvegliata, discesa: Stop): Boolean =
        arrivoPrevisto(corsa, discesa)
            ?.plusMinutes(MARGINE_ARRIVO_NON_RILEVATO)
            ?.isBefore(adessoInItalia()) == true

    /**
     * A meno di [MINUTI_SVEGLI] minuti dall'evento atteso o dal «preparati a
     * scendere» la CPU resta sveglia, perche' li' l'avviso non puo' tardare. Di un
     * evento che non si sa quando sia non si puo' dire che sia lontano.
     */
    private fun aRidosso(corsa: Sorvegliata): Boolean {
        val evento = corsa.prossimoEvento() ?: return true
        val adesso = adessoInItalia()
        return listOfNotNull(evento, istanteAvviso(corsa))
            .any { Duration.between(adesso, it).toMinutes() < MINUTI_SVEGLI }
    }

    /**
     * Lontano dagli eventi il wake lock si lascia: la CPU si spegne fra un giro e
     * l'altro, e a riaccenderla e' la sveglia. Inesatta, perche' quella esatta da
     * Android 14 l'utente deve autorizzarla a mano: da accesa il giro parte comunque
     * in orario, da spenta puo' tardare fino al 75% dell'attesa, che lontano dagli
     * eventi e' sopportabile. Vedi [aRidosso].
     */
    private fun dormi(attesa: Long) {
        getSystemService(AlarmManager::class.java)?.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + attesa,
            svegliaGiro(),
        )
        releaseWakeLock()
    }

    private fun svegliaGiro(): PendingIntent = PendingIntent.getBroadcast(
        this,
        1,
        Intent(ACTION_GIRO).setPackage(packageName),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /**
     * Frequenza adattiva. Il consumo dipende soprattutto da quante volte si
     * accende la radio: lontano dall'evento il ritardo non cambia di minuto in
     * minuto, e interrogare ogni 60 secondi sarebbe spreco puro.
     */
    private fun pollIntervalMs(corsa: Sorvegliata): Long {
        val quando = corsa.prossimoEvento() ?: return POLL_NEAR_MS
        val minutes = Duration.between(adessoInItalia(), quando).toMinutes()
        return when {
            minutes > 30 -> POLL_FAR_MS
            minutes > 10 -> POLL_MID_MS
            else -> POLL_NEAR_MS
        }
    }

    /**
     * Il prossimo giro di questa corsa: la cadenza solita, oppure prima se
     * prima tocca al «preparati a scendere». Svegliarsi proprio in quell'istante
     * e rileggere, invece di aspettare il giro, e' cio' che tiene l'avviso entro
     * il minuto anche quando la cadenza e' di cinque.
     */
    private fun prossimoGiro(corsa: Sorvegliata): Long {
        val ora = System.currentTimeMillis()
        val solito = ora + pollIntervalMs(corsa)
        val avviso = istanteAvviso(corsa)
            ?.let { ora + Duration.between(adessoInItalia(), it).toMillis() }
            // Gia' passato vuol dire che si aspetta la partenza: vale la cadenza.
            ?.takeIf { it > ora + ANTICIPO_MINIMO_MS }
            ?: return solito
        return minOf(avviso, solito)
    }

    /** La fermata di una stazione dentro la corsa, scelta anche per orario. */
    private fun TrainStatus.fermata(codice: String?, quando: LocalDateTime?): Stop? =
        stops.getOrNull(indiceFermata(codice, quando))

    /**
     * Dove scendi da questa corsa: quella del viaggio, se c'e'.
     *
     * Sulla corsa presa dal tabellone una discesa non c'e', e se la si segue
     * oltre la partenza la si ricava: la fermata scelta per l'avviso, che e'
     * dove scendi (la tendina arriva fino al capolinea apposta), e in mancanza
     * il capolinea. Chi smette alla partenza non ne ha bisogno.
     */
    private fun discesaDi(corsa: Sorvegliata, status: TrainStatus): Stop? {
        corsa.tratta.discesaRfi?.let { return status.fermata(it, corsa.tratta.arrivoNoto) }
        if (opzioni.finoAllaPartenza) return null
        val avviso = opzioni.avvisoDiscesa
        if (avviso != null && !avviso.ogniDiscesa && avviso.numero == corsa.numero) {
            status.fermata(avviso.stazioneRfi, avviso.arrivoNoto)?.let { return it }
        }
        return status.stops.lastOrNull()
    }

    /** La fermata del «preparati a scendere» su questa corsa, se ne ha una. */
    private fun fermataDiAvviso(corsa: Sorvegliata): Stop? {
        if (opzioni.finoAllaPartenza) return null
        val avviso = opzioni.avvisoDiscesa ?: return null
        if (avviso.ogniDiscesa) return corsa.alighting
        if (avviso.numero != corsa.numero) return null
        return corsa.status?.fermata(avviso.stazioneRfi, avviso.arrivoNoto)
    }

    /**
     * L'arrivo previsto: quello della fonte, e dove non c'e' la tabella spostata
     * del ritardo della corsa — che e' la stessa previsione, fatta da noi.
     */
    private fun arrivoPrevisto(corsa: Sorvegliata, fermata: Stop): LocalDateTime? =
        fermata.projectedArrival
            ?: fermata.scheduledArrival?.plusMinutes((corsa.status?.delayMinutes ?: 0).toLong())

    /** Quando suonera' il «preparati a scendere», con la previsione di adesso. */
    private fun istanteAvviso(corsa: Sorvegliata): LocalDateTime? {
        if (corsa.preparata) return null
        val minuti = opzioni.avvisoDiscesa?.minuti ?: return null
        val fermata = fermataDiAvviso(corsa) ?: return null
        return arrivoPrevisto(corsa, fermata)?.minusMinutes(minuti.toLong())
    }

    /**
     * Il treno ha lasciato la stazione dove sali: rilevato, o almeno passata
     * l'ora prevista — le reti senza rilevamenti la partenza non la dicono mai.
     * Senza una salita nota si e' gia' a bordo.
     */
    private fun partito(corsa: Sorvegliata): Boolean {
        val salita = corsa.boarding ?: return true
        if (salita.status == StopStatus.DONE || salita.actualDeparture != null) return true
        val ora = salita.effectiveDeparture ?: salita.scheduledDeparture ?: return false
        return !adessoInItalia().isBefore(ora)
    }

    /**
     * «Preparati a scendere»: suona una volta, al primo giro in cui all'arrivo
     * previsto alla fermata scelta mancano i minuti chiesti.
     *
     * Previsto e non rilevato: tabella piu' ritardo. Se poi il treno accelera o
     * rallenta l'avviso resta quello che e' stato, e non si ripete quando i
     * minuti tornano sotto la soglia (deciso con l'utente il 28/10/2026).
     *
     * Si guarda anche quando la lettura va a vuoto, sull'ultima riuscita: a
     * pochi minuti dalla fermata, in galleria, e' proprio quando la rete manca.
     */
    private fun controllaDiscesa(corsa: Sorvegliata) {
        if (corsa.preparata) return
        val minuti = opzioni.avvisoDiscesa?.minuti ?: return
        val fermata = fermataDiAvviso(corsa) ?: return
        val nome = fermata.stationName
        if (fermata.status == StopStatus.CANCELLED) {
            corsa.preparata = true
            // Se e' la discesa lo dice la chiusura (`notifyFinished`), e suona li'.
            if (fermata != corsa.alighting) {
                annuncia(corsa, "Fermata di $nome soppressa", "Il treno non ferma a $nome.", suona = true)
            }
            return
        }
        // Gia' passata: troppo tardi per prepararsi, e dirlo sarebbe una beffa.
        if (fermata.status == StopStatus.DONE || fermata.actualArrival != null) {
            corsa.preparata = true
            return
        }
        // Finche' non sei partito non c'e' niente da cui scendere, anche su un
        // tratto piu' corto dei minuti scelti.
        if (!partito(corsa)) return
        val previsto = arrivoPrevisto(corsa, fermata) ?: return
        val secondi = Duration.between(adessoInItalia(), previsto).seconds
        if (secondi > minuti * 60L) return

        corsa.preparata = true
        val mancano = (secondi + 59) / 60
        val quando = when {
            mancano <= 0 -> "In arrivo a $nome"
            mancano == 1L -> "A $nome fra un minuto"
            else -> "A $nome fra $mancano minuti"
        }
        val binario = fermata.platform?.let { ", binario $it" }.orEmpty()
        annuncia(
            corsa,
            "Preparati a scendere",
            "$quando: arrivo previsto alle ${previsto.format(ORA_DEL_GIORNO)}$binario.",
            suona = true,
        )
    }

    // -------------------------------------------------------- notifiche

    private fun titolo(): String {
        val vive = sorvegliate.filter { !it.finita }
        val prima = vive.firstOrNull() ?: sorvegliate.firstOrNull()
        val ultima = sorvegliate.lastOrNull()
        return when {
            prima == null || ultima == null -> "Treno seguito"
            // Viaggio con cambi: il titolo e' dove stai andando, non il numero
            // del treno su cui sei — quello cambia per strada.
            sorvegliate.size > 1 -> "${prima.tratta.salitaNome} → ${ultima.tratta.discesaNome}"
            else -> prima.status?.label?.takeIf { it.isNotBlank() } ?: "Treno ${prima.numero}"
        }
    }

    private fun updateOngoing(vive: List<Sorvegliata>) {
        /*
         * Due orari diversi, e servono entrambi:
         *  - dove e quando il treno e' stato rilevato da RFI;
         *  - quando NOI abbiamo controllato l'ultima volta.
         * Il secondo e' l'unico modo per accorgersi che il polling si e' fermato.
         */
        val corrente = vive.first()
        val detection = corrente.status?.lastDetectionStation?.let { st ->
            val at = corrente.status?.lastDetectionTime?.format(ORA_DEL_GIORNO)
            if (at != null) "$st alle $at" else st
        }
        val checked = lastPollAt?.format(ORA_DEL_GIORNO)?.let { "aggiornato $it" }
        val sub = listOfNotNull(detection, checked).joinToString(" · ").ifBlank { null }

        /*
         * Nella riga sola c'e' la corsa che stai prendendo adesso; aprendo la
         * notifica ci sono tutte quelle ancora davanti a te, una per riga. E'
         * la ragione per cui si segue un viaggio invece di un treno: mentre sei
         * sul primo, il ritardo che ti interessa e' quello che decide se prendi
         * il secondo.
         */
        val righe = vive.map { corsa ->
            val descrizione = describe(corsa)
            if (vive.size > 1) "${etichetta(corsa)} · $descrizione" else descrizione
        }

        /*
         * Con una novita' in testa il titolo e' lei — e' quella che si legge a
         * schermo bloccato quando il telefono suona — e la sua spiegazione apre
         * il testo esteso, sopra le corse.
         */
        val inTesta = novitaInTesta()
        val esteso = (listOfNotNull(inTesta?.dettaglio) + righe)
            .takeIf { it.size > 1 }
            ?.joinToString("\n")

        val suona = daSuonare
        daSuonare = false
        if (!hasNotificationPermission()) return
        NotificationManagerCompat.from(this).notify(
            NOTIF_ONGOING_ID,
            buildOngoing(
                inTesta?.titolo ?: titolo(),
                righe.first(),
                sub,
                esteso,
                suona = suona,
                quando = inTesta?.quando,
            ),
        )
    }

    private fun etichetta(corsa: Sorvegliata): String =
        corsa.status?.label?.takeIf { it.isNotBlank() } ?: corsa.tratta.etichetta

    /**
     * Il testo parla della **tua** partenza finche' non sei salito, poi della
     * tua discesa: il ritardo globale della corsa e' un'informazione peggiore,
     * perche' quello che ti riguarda e' a che ora passa da te.
     */
    private fun describe(corsa: Sorvegliata): String {
        val status = corsa.status ?: return "Ricerca dello stato in corso…"
        val parola = stateWord(status.state)
        // Una variazione non toglie l'orario: sta davanti, e il resto segue.
        // Prima «Percorso variato» era tutto il testo, anche a +193.
        if (parola != null && !status.state.variazione) return parola
        val orario = orarioTuo(corsa, status)
        return if (parola != null) "$parola · $orario" else orario
    }

    /*
     * Il ritardo di un treno che nessuno ha visto partire e' il tempo passato
     * dall'ora di partenza: la notifica lo scrive, ma dice che e' una stima. Vedi
     * `TrainStatus.ritardoDedotto`.
     */
    private fun orarioTuo(corsa: Sorvegliata, status: TrainStatus): String {
        val orario = orarioTuoSenzaNota(corsa, status)
        return if (status.ritardoDedotto) "$orario · nessun rilevamento" else orario
    }

    private fun orarioTuoSenzaNota(corsa: Sorvegliata, status: TrainStatus): String {
        val salita = corsa.boarding
        val salito = salita != null &&
            (salita.status == StopStatus.DONE || salita.actualDeparture != null)

        if (!salito && salita != null) {
            val time = salita.effectiveDeparture?.format(ORA_DEL_GIORNO)
                ?: salita.scheduledDeparture?.format(ORA_DEL_GIORNO)
            val delay = salita.departureDelayMinutes
            val where = corsa.nomeSalita
            val suffix = when {
                delay > 0 -> " (+$delay)"
                delay < 0 -> " (${delay})"
                else -> ""
            }
            /*
             * Il binario nel testo fisso e non solo nell'avviso: chi ha
             * silenziato il telefono, o e' arrivato in stazione dopo, trova
             * comunque nella notifica permanente la cosa che deve sapere.
             */
            val binario = salita.platform?.let {
                if (salita.platformChanged) " · bin. $it (era ${salita.scheduledPlatform})"
                else " · bin. $it"
            }.orEmpty()

            if (time != null) return "Parte da $where alle $time$suffix$binario"
        }

        val discesa = corsa.alighting
        if (salito && discesa != null) {
            val time = discesa.effectiveArrival?.format(ORA_DEL_GIORNO)
                ?: discesa.scheduledArrival?.format(ORA_DEL_GIORNO)
            val delay = discesa.arrivalDelayMinutes
            val suffix = when {
                delay > 0 -> " (+$delay)"
                delay < 0 -> " (${delay})"
                else -> ""
            }
            val binario = discesa.platform?.let { " · bin. $it" }.orEmpty()
            if (time != null) {
                return "Arrivo a ${corsa.nomeDiscesa} alle $time$suffix$binario"
            }
        }

        return when {
            status.delayMinutes > 0 -> "Ritardo ${status.delayMinutes} min"
            status.delayMinutes < 0 -> "In anticipo di ${-status.delayMinutes} min"
            else -> "In orario"
        }
    }

    /**
     * La parola di stato nella notifica: **la stessa dell'app**, da
     * `stateLabel`, perche' notifica e schermata non possono chiamare la stessa
     * cosa in due modi.
     *
     * L'unica eccezione e' «non ancora partito», che qui si tace: nella notifica
     * la partenza e' gia' scritta per esteso («Parte da Milano alle 18:09»), e
     * ripeterla come stato la renderebbe una riga piu' lunga senza dire niente
     * di nuovo.
     */
    private fun stateWord(state: TrainState): String? =
        if (state == TrainState.NOT_DEPARTED) null else stateLabel(state)

    /**
     * Vero se, dentro il viaggio seguito, dopo questa tratta ce n'e' un'altra
     * ancora da prendere: e' la differenza fra un diretto e una coincidenza.
     */
    private fun haUnaCoincidenzaDopo(corsa: Sorvegliata): Boolean {
        val i = sorvegliate.indexOf(corsa)
        return i >= 0 && sorvegliate.drop(i + 1).any { !it.finita }
    }

    /**
     * Avvisa solo se lo scarto rispetto all'**ultimo avviso** supera la soglia.
     * Confrontarlo con l'ultimo rilevamento farebbe suonare il telefono a ogni
     * oscillazione di un minuto.
     *
     * E suona solo finche' c'e' qualcosa da fare: salito a bordo, se dopo questa
     * tratta non c'e' un cambio da prendere, la novita' si scrive ma tace (vedi
     * [haUnaCoincidenzaDopo]).
     */
    private fun maybeAlert(corsa: Sorvegliata) {
        val status = corsa.status ?: return
        val boarding = corsa.boarding
        val salito = boarding != null &&
            (boarding.status == StopStatus.DONE || boarding.actualDeparture != null)

        /*
         * **A bordo il ritardo non suona, a meno che ci sia un cambio da prendere.**
         *
         * Su un viaggio diretto, quando sei salito non c'e' piu' niente su cui
         * agire: il treno ti porta comunque, e far suonare il telefono a ogni
         * oscillazione del ritardo sarebbe rumore. Fino al 28/10/2026 a bordo si
         * taceva del tutto (deciso con l'utente il 20/09/2026); da allora chi sceglie
         * di farsi seguire fino alla discesa i ritardi li vede aggiornarsi nella
         * notifica, **in silenzio**, e a suonare e' il «preparati a scendere». Se
         * invece dopo questa tratta ce n'e' un'altra, il ritardo con cui arrivi
         * e' esattamente cio' che decide se la prendi, e suona.
         *
         * Il ritardo del treno **successivo**, finche' non ci sali, lo annuncia la
         * sua sorvegliata, con la sua partenza: quella regola non cambia.
         */
        val aBordoSenzaCambi = salito && !haUnaCoincidenzaDopo(corsa)
        /*
         * Lo scarto che conta e' quello dell'evento che stai aspettando: la tua
         * partenza finche' non sei salito, il tuo arrivo da li' in poi — la stessa
         * regola con cui la notifica scrive l'orario (`orarioTuo`).
         *
         * Prima si guardava sempre la partenza, e quel numero appena sali si
         * congela: il treno accumulava venti minuti fra Milano e Verona, la
         * notifica li mostrava, ma nessun avviso suonava piu' — proprio mentre il
         * ritardo stava mangiando la coincidenza.
         */
        val current = when {
            salito -> corsa.alighting?.arrivalDelayMinutes ?: status.delayMinutes
            boarding != null -> boarding.departureDelayMinutes
            else -> status.delayMinutes
        }

        /*
         * La soppressione si annuncia **sempre**, anche se sei gia' a bordo e non
         * hai coincidenze: un treno soppresso mentre sei sopra vuol dire che si
         * ferma, ed e' la cosa piu' urgente che questa funzione possa dire.
         */
        if (status.state == TrainState.CANCELLED && !corsa.alertedCancellation) {
            corsa.alertedCancellation = true
            corsa.lastAlertedDelay = current
            annuncia(corsa, "Treno soppresso", null, suona = true)
            return
        }

        // Da qui in giu' si parla di ritardi e binari. A bordo di un diretto, con
        // «smetti quando parte», questo e' l'ultimo giro: non c'e' niente da dire.
        if (aBordoSenzaCambi && opzioni.finoAllaPartenza) return

        // Corsa conclusa: un ritardo che suonasse adesso prenderebbe il posto di
        // «Arrivato», che nello stesso giro tace (`annuncia`).
        if (haFinito(corsa)) return

        /*
         * Il binario prima del ritardo. Se cambiano insieme, quello che ti fa
         * alzare e camminare e' il binario; il ritardo resta da dire e lo dira'
         * il giro dopo, perche' uscendo di qui `lastAlertedDelay` non e' stato
         * aggiornato e lo scarto risultera' ancora nuovo.
         */
        if (alertPlatform(corsa)) return

        /*
         * Un ritardo dedotto dopo una lettura misurata e' un giro in cui le fonti
         * hanno taciuto, non un treno tornato fermo all'origine: annunciarlo
         * sarebbe «da +3 a +60», e al giro dopo il contrario. Il riferimento
         * resta quello misurato.
         */
        if (status.stops.any { it.actualArrival != null || it.actualDeparture != null }) corsa.vistaMuoversi = true
        if (status.ritardoDedotto && corsa.vistaMuoversi) return

        val previous = corsa.lastAlertedDelay
        if (previous == null) {
            // Prima lettura: si stabilisce il riferimento, non si suona.
            corsa.lastAlertedDelay = current
            return
        }
        if (kotlin.math.abs(current - previous) <= DELAY_THRESHOLD_MIN) return

        corsa.lastAlertedDelay = current
        /*
         * La coda dell'avviso parla dello stesso evento del numero: la tua
         * partenza finche' non sei salito, il tuo arrivo da li' in poi. Prima
         * diceva sempre la partenza, e a bordo annunciava un ritardo in arrivo
         * spiegandolo con un orario di partenza passato da un'ora.
         */
        val tail = if (salito) {
            corsa.alighting?.effectiveArrival?.format(ORA_DEL_GIORNO)
                ?.let { " Arrivo a ${corsa.nomeDiscesa} previsto alle $it." }
        } else {
            boarding?.effectiveDeparture?.format(ORA_DEL_GIORNO)
                ?.let { " Partenza da ${corsa.nomeSalita} prevista alle $it." }
        }.orEmpty()
        /*
         * Un ritardo dedotto cresce di un minuto al minuto, e supera la soglia da
         * solo: l'avviso suona lo stesso, perche' il treno puo' essere fermo
         * davvero, ma dice su cosa si regge.
         */
        val stima = if (status.ritardoDedotto) {
            " È una stima: nessuna fonte ha rilevato il treno, che potrebbe essere partito."
        } else {
            ""
        }
        annuncia(
            corsa,
            when {
                current > 0 -> "Ritardo di $current min"
                current < 0 -> "Anticipo di ${-current} min"
                else -> "Di nuovo in orario"
            },
            "Prima: ${describeDelay(previous)}.$tail$stima",
            suona = !aBordoSenzaCambi,
        )
    }

    /**
     * Avvisa quando il binario da cui parti compare o cambia. Restituisce vero
     * se ha suonato.
     *
     * Sono due eventi, non uno. Nelle stazioni grandi il binario **non esiste**
     * fino a un quarto d'ora dalla partenza: il primo avviso e' quello che stavi
     * aspettando, ed e' il motivo per cui sei rimasto seduto invece di piantarti
     * sotto il tabellone. Il secondo, il cambio, e' quello che ti evita di
     * correre da un capo all'altro dell'atrio.
     *
     * Solo la fermata di salita: il binario di una stazione dove non passi non
     * e' un tuo problema. E solo finche' non sei salito, perche' dopo quel
     * binario non serve piu' a niente.
     */
    private fun alertPlatform(corsa: Sorvegliata): Boolean {
        val status = corsa.status ?: return false
        // Su una corsa soppressa il binario non e' piu' una notizia.
        if (status.state == TrainState.CANCELLED) return false
        val stop = corsa.boarding ?: return false
        if (stop.status != StopStatus.FUTURE) return false

        val current = stop.platform
        if (!corsa.platformRead) {
            // Prima lettura: come per il ritardo, si prende il riferimento e
            // non si suona. Anche quando e' null, ed e' il caso interessante:
            // e' da li' che si riconoscera' la prima assegnazione.
            corsa.platformRead = true
            corsa.lastAlertedPlatform = current
            return false
        }
        // La stessa banchina scritta in due modi non e' un cambio: ViaggiaTreno
        // dice "2" dove Trenord dice "II", e le due letture si alternano a
        // seconda di quale delle due fonti abbia risposto per prima.
        if (current == null || stessoBinario(current, corsa.lastAlertedPlatform)) return false

        val previous = corsa.lastAlertedPlatform
        corsa.lastAlertedPlatform = current
        val where = corsa.nomeSalita
        if (previous == null) {
            annuncia(corsa, "Binario $current a $where", null, suona = true)
        } else {
            annuncia(corsa, "Cambio binario: ora il $current", "A $where, prima era il $previous.", suona = true)
        }
        return true
    }

    private fun describeDelay(minutes: Int): String = when {
        minutes > 0 -> "$minutes min di ritardo"
        minutes < 0 -> "${-minutes} min di anticipo"
        else -> "orario regolare"
    }

    /**
     * Una corsa esce di scena, e lo dice. Se dietro ne restano altre lo dice
     * anche: il monitoraggio non e' finito, e' finito **per quel treno**.
     */
    private fun notifyFinished(corsa: Sorvegliata) {
        val restano = sorvegliate.count { !it.finita }
        val discesa = corsa.alighting.takeUnless { opzioni.finoAllaPartenza && corsa === sorvegliate.lastOrNull() }
        val salita = corsa.boarding
        val coda = if (restano > 0) {
            "Continuo a seguire " + if (restano == 1) "la coincidenza." else "le $restano corse successive."
        } else {
            "Monitoraggio terminato."
        }
        if (discesa != null && discesa.status == StopStatus.CANCELLED) {
            // L'unica chiusura su cui si deve agire: scendi prima, o cambi strada.
            annuncia(corsa, "Fermata di ${corsa.nomeDiscesa} soppressa", coda, suona = true)
            return
        }
        /*
         * Le altre chiusure si scrivono e tacciono: sei salito, sei arrivato, o
         * il treno e' partito senza di te — e in quel caso lo sai gia'.
         */
        val titolo = when {
            discesa != null && !corsa.senzaRilevamenti && discesa.status != StopStatus.DONE &&
                discesa.actualArrival == null && corsa.status?.state != TrainState.ARRIVED ->
                "Arrivo a ${corsa.nomeDiscesa} non rilevato"
            discesa != null -> {
                val at = discesa.effectiveArrival?.format(ORA_DEL_GIORNO)
                // «Verso le» dove l'arrivo non l'ha rilevato nessuno e l'ora e' una stima.
                val alle = if (discesa.actualArrival != null) "alle" else "verso le"
                if (at != null) "Arrivato a ${corsa.nomeDiscesa} $alle $at" else "Arrivato a ${corsa.nomeDiscesa}"
            }
            salita != null -> {
                val at = salita.actualDeparture?.format(ORA_DEL_GIORNO)
                if (at != null) "Partito da ${corsa.nomeSalita} alle $at" else "Partito da ${corsa.nomeSalita}"
            }
            else -> "Arrivato a ${corsa.status?.destination.orEmpty()}"
        }
        annuncia(corsa, titolo, coda, suona = false)
    }

    /** Quando di una corsa non si e' mai saputo niente e si smette di chiederlo. */
    private fun notifyMai(corsa: Sorvegliata) {
        annuncia(
            corsa,
            "Nessuna notizia del treno",
            "Di questa corsa non risulta nulla: nessuna fonte la conosce, o la rete non " +
                "rispondeva. Ho smesso di controllarla — riapri la corsa e tocca di nuovo " +
                "la campanella per riprovare.",
            suona = true,
        )
    }

    private fun notifyStoppedByBudget() {
        annuncia(
            null,
            "Monitoraggio interrotto",
            "Android limita a 6 ore al giorno il monitoraggio in background. " +
                "Riapri l'app e tocca di nuovo la campanella per riprendere.",
            suona = true,
        )
    }

    /**
     * Una novita': va in testa alla notifica al prossimo aggiornamento, e se
     * [suona] lo fa suonare e vibrare. Non e' una notifica nuova — e' la stessa,
     * riscritta.
     *
     * Cosa suona, deciso con l'utente il 28/10/2026: cio' su cui si agisce. Binario
     * e ritardo **prima di salire**, la soppressione, il «preparati a scendere», e
     * a bordo il ritardo solo se c'e' una coincidenza che dipende da lui. Il resto
     * — il ritardo a bordo di un diretto, la partenza, l'arrivo — si scrive e
     * tace.
     *
     * Due novita' nello stesso giro, una sola in testa: una silenziosa non copre
     * quella che sta per suonare, che altrimenti suonerebbe per un testo che non
     * si vede.
     */
    private fun annuncia(corsa: Sorvegliata?, titolo: String, dettaglio: String?, suona: Boolean) {
        if (!suona && daSuonare) return
        // In un viaggio la novita' dice di quale treno parla.
        val chi = corsa?.takeIf { sorvegliate.size > 1 }?.let { "${etichetta(it)} · " }.orEmpty()
        novita = Novita(chi + titolo, dettaglio, System.currentTimeMillis())
        if (suona) daSuonare = true
    }

    /**
     * La novita' resta in testa per [NOVITA_IN_TESTA_MS], poi lascia il posto al
     * nome della corsa. Non si perde niente: ritardo e binario li scrive gia' la
     * riga sotto, aggiornata a ogni giro, e una novita' vecchia di mezz'ora in
     * testa direbbe una cosa che non e' piu' vera.
     */
    private fun novitaInTesta(): Novita? =
        novita?.takeIf { System.currentTimeMillis() - it.quando < NOVITA_IN_TESTA_MS }

    /**
     * La notifica dopo l'ultimo giro: non sparisce, diventa l'ultimo messaggio —
     * «Arrivato a Lecco alle 19:42», «Partito da Milano Centrale alle 18:11» — e
     * si puo' scorrere via.
     */
    private fun buildFinale(): Notification {
        val ultima = novita
        val testo = ultima?.dettaglio ?: "Monitoraggio terminato."
        return NotificationCompat.Builder(this, CHANNEL_SEGUI)
            .setSmallIcon(R.mipmap.ic_launcher_foreground)
            .setContentTitle(ultima?.titolo ?: titolo())
            .setContentText(testo)
            .setStyle(NotificationCompat.BigTextStyle().bigText(testo))
            .setGroup(GRUPPO_SEGUI)
            .setSilent(!daSuonare)
            .setOnlyAlertOnce(!daSuonare)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()
    }

    private fun buildOngoing(
        title: String,
        text: String,
        sub: String?,
        /** Le altre corse del viaggio: si leggono aprendo la notifica. */
        esteso: String?,
        /** Vero solo per una novita' che deve farsi sentire: vedi [annuncia]. */
        suona: Boolean,
        /** L'ora della novita' in testa, che la notifica mostra. */
        quando: Long? = null,
    ): Notification =
        NotificationCompat.Builder(this, CHANNEL_SEGUI)
            .setSmallIcon(R.mipmap.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setSubText(sub)
            .apply { esteso?.let { setStyle(NotificationCompat.BigTextStyle().bigText(it)) } }
            .apply { if (quando != null) setWhen(quando).setShowWhen(true) else setShowWhen(false) }
            .setOngoing(true)
            /*
             * La scadenza la conta il sistema, anche ad app morta, e ogni giro la
             * sposta. Finche' il servizio vive la notifica e' protetta; se il
             * servizio non c'e' piu', se ne va da sola invece di restare per giorni.
             */
            .setTimeoutAfter(SCADENZA_PERMANENTE_MS)
            /*
             * Il canale suona; ogni aggiornamento dice se stavolta deve farlo.
             * `setSilent` e non solo `setOnlyAlertOnce`: quest'ultimo tace sugli
             * aggiornamenti ma suona alla prima pubblicazione, e la prima e'
             * «Ricerca dello stato in corso…». Il gruppo e' fisso perche'
             * `setSilent` senza gruppo ne inventa uno, e la notifica cambierebbe
             * gruppo a ogni avviso.
             */
            .setGroup(GRUPPO_SEGUI)
            .setSilent(!suona)
            .setOnlyAlertOnce(!suona)
            .setContentIntent(openAppIntent())
            .addAction(
                0,
                "Smetti di seguire",
                PendingIntent.getService(
                    this,
                    1,
                    Intent(this, TrainFollowService::class.java).setAction(ACTION_STOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .build()

    /**
     * Toccare la notifica apre **quel** viaggio, non genericamente l'app: la
     * pagina unica se le tratte sono piu' d'una, il dettaglio della corsa se e'
     * una sola. Gli extra viaggiano nell'Intent e MainActivity li trasforma in
     * navigazione.
     */
    private fun openAppIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val vive = sorvegliate.filter { !it.finita }.ifEmpty { sorvegliate }
        if (vive.size > 1) {
            intent.putExtra(EXTRA_OPEN_VIAGGIO, vive.map { it.tratta }.comeJson())
        } else {
            val sola = vive.firstOrNull()
            intent.putExtra(EXTRA_OPEN_TRAIN, sola?.numero)
            intent.putExtra(
                EXTRA_OPEN_DATE,
                sola?.tratta?.giornoEpoch ?: oggiInItalia().toEpochDay(),
            )
            /*
             * E la tratta intera, non il solo numero: dice da dove sali e dove
             * scendi. Senza quelle due, una corsa di un giorno futuro non si sa
             * nemmeno cercare — la si cerca per tratta — e lo stesso numero puo'
             * essere di due treni diversi nello stesso giorno.
             */
            sola?.let { intent.putExtra(EXTRA_OPEN_TRATTA, listOf(it.tratta).comeJson()) }
        }
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    // ------------------------------------------------------------- ciclo di vita

    private fun startForegroundSafely(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ONGOING_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIF_ONGOING_ID, notification)
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            // Tetto di guardia: se qualcosa andasse storto il lock non resta
            // appeso a consumare batteria per sempre.
            acquire(MAX_FOLLOW_MS)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun hasNotificationPermission(): Boolean =
        NotificationManagerCompat.from(this).areNotificationsEnabled()

    /**
     * Chi smette di seguire non vuole un messaggio di commiato: la notifica se ne va.
     *
     * Anche a mano, perche' `stopForeground` toglie solo la notifica di un servizio
     * in primo piano: se quello di prima non c'e' piu' e il tocco ne ha avviato uno
     * nuovo, una notifica rimasta indietro non se ne andrebbe mai.
     */
    private fun stopFollowing() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        NotificationManagerCompat.from(this).cancel(NOTIF_ONGOING_ID)
        chiudi()
    }

    /**
     * Fine naturale, o imposta da Android: resta l'ultimo messaggio ([buildFinale]).
     *
     * Una notifica sua, non la permanente riscritta: se la riscrittura non
     * arrivasse, resterebbe per sempre l'ultimo stato del viaggio col pulsante di
     * un servizio che non c'e' piu'. Cosi' la permanente se ne va comunque.
     */
    private fun termina() {
        val finale = buildFinale()
        stopForeground(STOP_FOREGROUND_REMOVE)
        val notifiche = NotificationManagerCompat.from(this)
        notifiche.cancel(NOTIF_ONGOING_ID)
        if (hasNotificationPermission()) notifiche.notify(NOTIF_FINALE_ID, finale)
        chiudi()
    }

    /**
     * Se questo servizio muore senza passare da [chiudi], nessun suo codice puo'
     * dirlo: lo dice la sveglia, che ogni giro sposta in avanti ([GuardiaSegui]).
     */
    private fun armaGuardia() {
        getSystemService(AlarmManager::class.java)?.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + SCADENZA_PERMANENTE_MS,
            sveglia(),
        )
    }

    private fun sveglia(): PendingIntent = PendingIntent.getBroadcast(
        this,
        0,
        Intent(this, GuardiaSegui::class.java).putExtra(GuardiaSegui.EXTRA_NOME, titolo()),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun chiudi() {
        pollJob?.cancel()
        getSystemService(AlarmManager::class.java)?.run {
            cancel(sveglia())
            cancel(svegliaGiro())
        }
        releaseWakeLock()
        sorvegliate = emptyList()
        novita = null
        daSuonare = false
        _followed.value = emptySet()
        _opzioni.value = null
        stopSelf()
    }

    override fun onDestroy() {
        unregisterReceiver(svegliaDelGiro)
        releaseWakeLock()
        _followed.value = emptySet()
        _opzioni.value = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val ACTION_STOP = "it.zawardo.treni.FOLLOW_STOP"
        private const val ACTION_AGGIORNA = "it.zawardo.treni.FOLLOW_AGGIORNA"
        private const val ACTION_GIRO = "it.zawardo.treni.FOLLOW_GIRO"
        private const val EXTRA_TRATTE = "tratte"

        /** Letti da MainActivity per aprire direttamente cio' che si sta seguendo. */
        const val EXTRA_OPEN_TRAIN = "open_train_number"
        const val EXTRA_OPEN_DATE = "open_train_epoch_day"
        const val EXTRA_OPEN_VIAGGIO = "open_viaggio"

        /** La tratta della corsa sola, per aprirla sapendo salita e discesa. */
        const val EXTRA_OPEN_TRATTA = "open_train_tratta"

        private const val EXTRA_OPZIONI = "opzioni"

        /** Il canale della notifica unica: suona, ma solo quando [annuncia] lo chiede. */
        private const val CHANNEL_SEGUI = "segui_treno"

        /**
         * I due canali di prima del 28/10/2026, la permanente muta e gli avvisi a
         * parte. Si cancellano: restando, comparirebbero nelle impostazioni di
         * Android come interruttori che non comandano piu' niente.
         */
        private val CANALI_DISMESSI = listOf("follow_ongoing", "follow_alerts")

        private const val GRUPPO_SEGUI = "segui_treno"
        private const val NOTIF_ONGOING_ID = 1001

        /** L'ultimo messaggio, a servizio chiuso: vedi `termina`. */
        private const val NOTIF_FINALE_ID = 1002

        /** Oltre l'attesa piu' lunga fra due giri ([POLL_FAR_MS]) e una lettura lenta. */
        private const val SCADENZA_PERMANENTE_MS = 15 * 60_000L

        /** Quanto una novita' resta in testa alla notifica: vedi `novitaInTesta`. */
        private const val NOVITA_IN_TESTA_MS = 10 * 60_000L

        /**
         * Sotto questo anticipo il «preparati a scendere» non anticipa il giro:
         * vuol dire che l'istante e' gia' passato e si aspetta la partenza, e
         * risvegliarsi ogni secondo per scoprirlo sarebbe un ciclo a vuoto.
         */
        private const val ANTICIPO_MINIMO_MS = 5_000L

        /** Ultimi dieci minuti: qui cambiano binario e ritardo, si guarda spesso. */
        private const val POLL_NEAR_MS = 60_000L

        /** Fra dieci e trenta minuti: cambia qualcosa, ma non ogni minuto. */
        private const val POLL_MID_MS = 120_000L

        /** Oltre la mezz'ora: il dato e' quasi fermo, la radio puo' riposare. */
        private const val POLL_FAR_MS = 300_000L

        /** Si avvisa oltre i 3 minuti di scarto, non a ogni sussulto. */
        private const val DELAY_THRESHOLD_MIN = 3

        /**
         * Dopo cinque letture a vuoto una corsa mai vista si lascia perdere: e'
         * un numero che quelle fonti non conoscono, non una rete che tossisce.
         * Una corsa gia' letta almeno una volta non si molla mai per un buco.
         */
        private const val LETTURE_A_VUOTO = 5

        /**
         * Quanto si aspetta, oltre l'orario previsto, prima di dare per conclusa
         * una corsa di una rete che i passaggi non li rileva: vedi `haFinito`.
         */
        private const val MARGINE_SENZA_RILEVAMENTI = 10L

        /** Quanto si aspetta un arrivo che la fonte non dice: vedi `arrivoMaiRilevato`. */
        private const val MARGINE_ARRIVO_NON_RILEVATO = 30L

        private const val WAKE_LOCK_TAG = "ZawardoTreni:segui-treno"

        /** Quanto prima di un evento la CPU smette di dormire: vedi `aRidosso`. */
        private const val MINUTI_SVEGLI = 15L

        /** Limite di guardia del wake lock: nessuna attesa dura otto ore. */
        private const val MAX_FOLLOW_MS = 8 * 60 * 60 * 1000L

        /**
         * I numeri seguiti in questo momento, che sono meno di quelli di
         * partenza: una corsa esce dall'insieme appena l'hai lasciata. Serve
         * alle schermate per accendere la campanella sul treno giusto.
         */
        private val _followed = MutableStateFlow<Set<String>>(emptySet())
        val followed: StateFlow<Set<String>> = _followed.asStateFlow()

        /** Le scelte in corso, per riaprire il pannello della campanella com'era. */
        private val _opzioni = MutableStateFlow<OpzioniSegui?>(null)
        val opzioni: StateFlow<OpzioniSegui?> = _opzioni.asStateFlow()

        /** La tratta di una corsa sola: dal tabellone, dalla ricerca per numero, dal dettaglio. */
        fun trattaSola(
            trainNumber: String,
            date: LocalDate,
            boardingRfi: String? = null,
            boardingName: String? = null,
            alightingRfi: String? = null,
            alightingName: String? = null,
        ) = TrattaViaggio(
            numero = trainNumber,
            etichetta = "Treno $trainNumber",
            treno = true,
            giornoEpoch = date.toEpochDay(),
            salitaRfi = boardingRfi,
            salitaNome = boardingName.orEmpty(),
            // Dal tabellone una discesa non c'e': se si segue oltre la
            // partenza la si ricava dalle scelte, vedi `discesaDi`.
            discesaRfi = alightingRfi,
            discesaNome = alightingName.orEmpty(),
            // Orari ignoti: qui non c'e' un viaggio, c'e' un numero.
            partenzaEpochSec = 0L,
            arrivoEpochSec = 0L,
        )

        /** Il viaggio intero: le corse si seguono insieme e si dimettono una per volta. */
        fun start(context: Context, tratte: List<TrattaViaggio>, opzioni: OpzioniSegui = OpzioniSegui()) {
            if (tratte.isEmpty()) return
            val intent = Intent(context, TrainFollowService::class.java)
                .putExtra(EXTRA_TRATTE, tratte.comeJson())
                .putExtra(EXTRA_OPZIONI, opzioni.comeJson())
            ContextCompat.startForegroundService(context, intent)
        }

        /**
         * Le scelte nuove per cio' che si sta gia' seguendo, qualunque sia: dal
         * dettaglio di un treno di un viaggio seguito, «Aggiorna» non deve
         * sostituire il viaggio con quel treno solo.
         */
        fun aggiorna(context: Context, opzioni: OpzioniSegui) {
            context.startService(
                Intent(context, TrainFollowService::class.java)
                    .setAction(ACTION_AGGIORNA)
                    .putExtra(EXTRA_OPZIONI, opzioni.comeJson()),
            )
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, TrainFollowService::class.java).setAction(ACTION_STOP),
            )
        }

        /** Il servizio non c'e' piu' e non l'ha detto: vedi [GuardiaSegui]. */
        fun avvisaInterruzione(context: Context, nome: String) {
            val notifiche = NotificationManagerCompat.from(context)
            notifiche.cancel(NOTIF_ONGOING_ID)
            if (!notifiche.areNotificationsEnabled()) return
            val testo = "Android ha chiuso il monitoraggio prima della fine: da qui non ricevi " +
                "piu' avvisi. Riapri l'app per vedere dov'e' il treno."
            notifiche.notify(
                NOTIF_FINALE_ID,
                NotificationCompat.Builder(context, CHANNEL_SEGUI)
                    .setSmallIcon(R.mipmap.ic_launcher_foreground)
                    .setContentTitle("$nome · monitoraggio interrotto")
                    .setContentText(testo)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(testo))
                    .setGroup(GRUPPO_SEGUI)
                    .setAutoCancel(true)
                    .setContentIntent(
                        PendingIntent.getActivity(
                            context,
                            2,
                            Intent(context, MainActivity::class.java),
                            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                        ),
                    )
                    .build(),
            )
        }

        fun createChannels(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_SEGUI,
                    "Treno seguito",
                    /*
                     * Un canale che suona, per una notifica che quasi sempre tace:
                     * l'importanza di un canale l'app non la puo' cambiare per un
                     * singolo invio, il silenzio si'. Vedi `buildOngoing`.
                     */
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "La tua partenza aggiornata. Suona per binario, ritardo prima " +
                        "di salire, soppressione e «preparati a scendere»"
                    enableVibration(true)
                },
            )
            // Un canale con sopra la notifica di un foreground service non si
            // puo' cancellare: succede solo aggiornando l'app mentre segue, e li'
            // si riprova al prossimo avvio.
            CANALI_DISMESSI.forEach { runCatching { nm.deleteNotificationChannel(it) } }
        }
    }
}
