package it.zawardo.treni.ui.board

import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import it.zawardo.treni.domain.model.BoardEntry
import it.zawardo.treni.ui.TrainRoute
import it.zawardo.treni.domain.model.Station
import it.zawardo.treni.domain.model.TrainState
import it.zawardo.treni.ui.common.NomeStazione
import it.zawardo.treni.ui.common.SectionHeader
import it.zawardo.treni.ui.common.StationPicker
import it.zawardo.treni.ui.common.TreniTopBar
import it.zawardo.treni.ui.theme.TreniBrand
import it.zawardo.treni.domain.model.soppressione
import it.zawardo.treni.ui.common.BinarioPillola
import it.zawardo.treni.ui.theme.Cifre
import androidx.compose.ui.unit.sp
import it.zawardo.treni.ui.common.currentLocation
import it.zawardo.treni.ui.common.GIORNO_BREVE
import it.zawardo.treni.ui.common.GIORNO_INTERO
import it.zawardo.treni.ui.common.ORA_DEL_GIORNO
import it.zawardo.treni.domain.model.oggiInItalia
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import java.util.Locale
import it.zawardo.treni.ui.common.delayLabel
import it.zawardo.treni.ui.common.lateColor
import it.zawardo.treni.ui.common.rememberLocationRequester
import it.zawardo.treni.ui.common.stateColor
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.launch

/**
 * Quando la corsa passa di qui, come data e ora: il giorno della riga piu'
 * l'orario di tabella. Null se la riga non porta un orario leggibile.
 */
private fun BoardEntry.oraDiPassaggio(): java.time.LocalDateTime? {
    val ora = scheduledTime?.let { runCatching { java.time.LocalTime.parse(it) }.getOrNull() } ?: return null
    return dateInRome().atTime(ora)
}

private fun BoardEntry.dateInRome(): LocalDate =
    Instant.ofEpochMilli(trainRef.departureDateMillis).atZone(ROME_ZONE).toLocalDate()

private val ROME_ZONE: ZoneId = ZoneId.of("Europe/Rome")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BoardScreen(
    onOpenTrain: (TrainRoute) -> Unit,
    initialRfi: String? = null,
    initialName: String? = null,
    /** Quando il treno passa dalla fermata toccata: vedi [BoardViewModel.preselect]. */
    initialPassaggio: java.time.LocalDateTime? = null,
    onBack: (() -> Unit)? = null,
    vm: BoardViewModel = viewModel(),
) {
    // Arrivando da una fermata del dettaglio corsa il tabellone si apre gia'
    // su quella stazione, senza farla ridigitare, e sull'ora in cui il treno ci passa.
    if (initialRfi != null) {
        LaunchedEffect(initialRfi, initialPassaggio) {
            vm.preselect(Station(initialRfi, 0L, initialName ?: initialRfi), initialPassaggio)
        }
    }
    val state by vm.state.collectAsState()
    val favorites by vm.favorites.collectAsState()
    val isFavorite by vm.isFavorite.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    // Stesso scorrimento automatico dei risultati di ricerca: arrivando in
    // fondo si chiede la finestra oraria successiva.
    val listState = rememberLazyListState()
    val atEnd by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: return@derivedStateOf false
            info.totalItemsCount > 0 && last >= info.totalItemsCount - 2
        }
    }
    LaunchedEffect(atEnd, state.entries.size) {
        if (atEnd) vm.loadMore()
    }

    val requestLocation = rememberLocationRequester { granted ->
        if (!granted) {
            vm.onLocationUnavailable("Permesso posizione negato.")
        } else {
            vm.setLocating(true)
            scope.launch {
                val loc = currentLocation(context)
                if (loc == null) {
                    vm.onLocationUnavailable("Posizione non disponibile. Il GPS è attivo?")
                } else {
                    vm.proposeNearest(loc.latitude, loc.longitude)
                }
            }
        }
    }

    // La lista da cui si sceglie: i suggerimenti scritti, oppure le stazioni
    // che il mirino ha appena proposto.
    val listaAperta = state.suggestionsOpen &&
        (state.suggestions.isNotEmpty() || state.nearby.isNotEmpty())

    // Svuotare il campo e' il gesto di chi vuole un'altra stazione: da li' le
    // preferite tornano a portata, senza doverne scrivere il nome.
    val scegliendo = state.station == null || (state.suggestionsOpen && !listaAperta)

    Scaffold(
        topBar = {
            TreniTopBar(
                title = state.station?.name ?: initialName ?: "Tabellone stazione",
                // Come nei risultati: un tabellone che non e' «adesso» lo dice in testa.
                subtitle = state.dalle?.let {
                    it.format(GIORNO_BREVE) + ", dalle " + it.format(ORA_DEL_GIORNO)
                },
                onBack = onBack,
                actions = {
                    // Solo dove un tabellone esiste: una fermata senza codice RFI
                    // non e' consultabile, e preferirla non vorrebbe dire nulla.
                    if (state.station?.rfiCode != null) {
                        IconButton(onClick = vm::toggleFavorite) {
                            Icon(
                                if (isFavorite) Icons.Filled.Star else Icons.Filled.StarBorder,
                                contentDescription = if (isFavorite) "Togli dalle preferite"
                                else "Aggiungi alle preferite",
                                // Ambra quando e' salvata; altrimenti eredita il
                                // bianco della barra.
                                tint = if (isFavorite) TreniBrand.star else LocalContentColor.current,
                            )
                        }
                    }
                    if (state.station != null) {
                        IconButton(onClick = vm::load) {
                            Icon(Icons.Filled.Refresh, contentDescription = "Aggiorna")
                        }
                    }
                },
            )
        },
    ) { inner ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(inner)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Il campo resta sempre in cima: si cambia stazione senza tornare indietro.
            OutlinedTextField(
                value = state.query,
                onValueChange = vm::onQueryChange,
                label = { Text("Stazione") },
                singleLine = true,
                leadingIcon = { Icon(Icons.Filled.Search, null) },
                trailingIcon = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (state.query.isNotEmpty()) {
                            IconButton(onClick = vm::clearQuery) {
                                Icon(Icons.Filled.Clear, contentDescription = "Cancella")
                            }
                        }
                        if (state.locatingNearest) {
                            CircularProgressIndicator(
                                Modifier.size(20.dp).padding(end = 8.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            IconButton(onClick = requestLocation) {
                                Icon(Icons.Filled.MyLocation, contentDescription = "Stazione più vicina")
                            }
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )

            if (listaAperta) {
                // Attaccata al campo, che qui sta gia' in cima: la lista resta
                // sopra la tastiera invece di finirci sotto.
                StationPicker(
                    suggestions = state.suggestions,
                    nearby = state.nearby,
                    loading = false,
                    untrackedNote = "Senza tabellone in tempo reale",
                    onPick = { s ->
                        keyboard?.hide()
                        focus.clearFocus(force = true)
                        vm.select(s)
                    },
                )
            } else if (scegliendo) {
                /*
                 * Il momento in cui servono e' questo: nessun tabellone aperto,
                 * oppure il campo appena svuotato per cambiare stazione. Sono
                 * l'unica cosa che si puo' fare senza digitare.
                 */
                if (favorites.isNotEmpty()) {
                    SectionHeader(
                        icon = Icons.Filled.Star,
                        title = "Preferite",
                        tint = MaterialTheme.colorScheme.tertiary,
                    )
                    LazyColumn(
                        modifier = Modifier.weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(favorites, key = { it.rfiCode.orEmpty() }) { preferita ->
                            FavoriteStationRow(
                                station = preferita,
                                onOpen = {
                                    keyboard?.hide()
                                    focus.clearFocus(force = true)
                                    vm.select(preferita)
                                },
                                onRemove = { preferita.rfiCode?.let(vm::removeFavorite) },
                            )
                        }
                    }
                }
                Text(
                    if (favorites.isEmpty()) {
                        "Scegli una stazione o usa il mirino per quella più vicina." +
                            System.lineSeparator() + System.lineSeparator() +
                            "Aprendo un tabellone, la stellina in alto lo aggiunge alle " +
                            "preferite e lo ritrovi qui."
                    } else {
                        "Oppure cerca una stazione, o usa il mirino per quella più vicina."
                    },
                    Modifier.padding(vertical = 16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = state.mode == BoardMode.DEPARTURES,
                        onClick = { vm.setMode(BoardMode.DEPARTURES) },
                        shape = SegmentedButtonDefaults.itemShape(0, 2),
                    ) { Text("Partenze") }
                    SegmentedButton(
                        selected = state.mode == BoardMode.ARRIVALS,
                        onClick = { vm.setMode(BoardMode.ARRIVALS) },
                        shape = SegmentedButtonDefaults.itemShape(1, 2),
                    ) { Text("Arrivi") }
                }

                state.dalle?.let { dalle -> NonAdesso(dalle, state.soloAdesso, onAdesso = vm::tornaAdesso) }

                when {
                    state.loading -> Box(Modifier.fillMaxWidth().padding(32.dp), Alignment.Center) {
                        CircularProgressIndicator()
                    }

                    state.message != null -> Text(
                        state.message!!,
                        Modifier.padding(vertical = 24.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    else -> LazyColumn(state = listState) {
                        /*
                         * Il giorno si scrive quando cambia: scorrendo oltre la
                         * mezzanotte, o attraverso la notte, le righe di domani
                         * dicevano solo l'ora, e 05:07 dopo 00:32 sembrava stanotte.
                         * Il giorno di partenza non si scrive: e' oggi, o e' gia' in
                         * testa ([BoardUiState.dalle]). E si va solo avanti: un treno
                         * delle 23:58 in ritardo, messo fra le 00:05 e le 00:10,
                         * non fa ricomparire ieri.
                         */
                        var giornoMostrato = state.dalle?.toLocalDate() ?: oggiInItalia()
                        state.entries.forEach { e ->
                            val giorno = state.giorni[chiaveRiga(e)]
                            if (giorno != null && giorno.isAfter(giornoMostrato)) {
                                giornoMostrato = giorno
                                item(key = "giorno|$giorno", contentType = "giorno") { IntestazioneGiorno(giorno) }
                            }
                            item(key = chiaveRiga(e), contentType = "riga") {
                                // Solo per le righe che compaiono davvero: il controllo
                                // di destinazione e binario costa una chiamata. Fra le
                                // chiavi c'e' anche `generazione`, altrimenti dopo un
                                // «aggiorna» le righe gia' viste non si ricorreggevano.
                                LaunchedEffect(
                                    e.trainRef.number,
                                    e.trainRef.departureDateMillis,
                                    state.generazione,
                                ) {
                                    vm.verifica(e)
                                }
                                BoardRow(e, binarioInArrivo = chiaveRiga(e) in state.binariInArrivo) { entry ->
                                    onOpenTrain(
                                        TrainRoute(
                                            number = entry.trainRef.number,
                                            dateEpochDay = entry.dateInRome().toEpochDay(),
                                            boardingRfi = state.station?.rfiCode,
                                            boardingName = state.station?.name,
                                            // Dal tabellone la corsa e' quella e non
                                            // un'altra con lo stesso numero.
                                            originCode = entry.trainRef.originCode,
                                            departureMillis = entry.trainRef.departureDateMillis,
                                            /*
                                             * E l'ora a cui passa di qui: senza, una
                                             * corsa di **domani** — il tabellone
                                             * scorrendo arriva oltre la mezzanotte —
                                             * non si sapeva nemmeno cercare, perche'
                                             * l'orario di un giorno futuro si chiede
                                             * per tratta e serve l'ora di salita.
                                             */
                                            /*
                                             * In secondi UTC come le altre rotte, perche'
                                             * cosi' la rilegge `MainActivity`. Col fuso di
                                             * Roma la salita risultava un'ora prima, due
                                             * d'estate: abbastanza perche' il tabellone di
                                             * quel giorno, chiesto per il binario, non
                                             * avesse piu' la riga del treno.
                                             */
                                            boardingEpochSec = entry.oraDiPassaggio()
                                                ?.toEpochSecond(ZoneOffset.UTC),
                                        ),
                                    )
                                }
                                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                            }
                        }
                        item {
                            Box(
                                Modifier.fillMaxWidth().padding(vertical = 18.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                when {
                                    state.loadingMore ->
                                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                    state.noMore -> Text(
                                        "Fine dell'elenco",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    else -> TextButton(onClick = vm::loadMore) { Text("Mostra altri treni") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * La riga che dice che il tabellone non mostra adesso, con la via per tornarci.
 *
 * Giorno e ora stanno gia' nella barra in alto; qui c'e' il pulsante e, se
 * serve, chi manca: le reti il cui tabellone sa dire solo le prossime partenze
 * qui non compaiono, e senza dirlo sembrerebbe che in quelle ore non passino.
 */
@Composable
private fun NonAdesso(
    dalle: java.time.LocalDateTime,
    soloAdesso: List<String>,
    onAdesso: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            if (soloAdesso.isEmpty()) {
                "Treni dalle " + dalle.format(ORA_DEL_GIORNO) + " di " + dalle.format(GIORNO_BREVE) + "."
            } else {
                "Senza " + soloAdesso.joinToString(" e ") +
                    (if (soloAdesso.size == 1) ": il suo tabellone dice" else ": i loro tabelloni dicono") +
                    " solo le prossime partenze."
            },
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(onClick = onAdesso) { Text("Torna ad adesso") }
    }
}

/**
 * Dove l'elenco entra in un giorno nuovo: «DOMENICA 6 DICEMBRE» e un filo.
 *
 * Nello stile delle intestazioni di colonna del dettaglio (maiuscoletto piccolo,
 * spaziato) ma nel colore primario: non e' un'etichetta da leggere una volta,
 * e' il punto in cui l'ora a sinistra cambia significato. Allineata all'orario
 * delle righe, e annunciata come titolo a chi usa il lettore di schermo.
 */
@Composable
private fun IntestazioneGiorno(giorno: LocalDate) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, top = 20.dp, bottom = 8.dp)
            .semantics { heading() },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            giorno.format(GIORNO_INTERO).uppercase(Locale.ITALIAN),
            style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.8.sp),
            fontWeight = FontWeight.SemiBold,
            color = scheme.primary,
        )
        HorizontalDivider(Modifier.weight(1f).padding(start = 12.dp), color = scheme.outlineVariant)
    }
}

@Composable
private fun BoardRow(
    entry: BoardEntry,
    /** Si sta chiedendo alla corsa il binario vero: vedi `BoardViewModel.verifica`. */
    binarioInArrivo: Boolean,
    onOpenTrain: (BoardEntry) -> Unit,
) {
    // Barrato in entrambi i casi: la corsa e' soppressa, oppure circola ma qui
    // non ferma. Da questa banchina, la differenza non cambia cosa puoi prendere.
    val cancelled = entry.state.soppressione

    // Sfondo tenue per le corse senza tempo reale: l'orario e' previsto, non
    // misurato, e la riga lo distingue dal colore oltre che dalla scritta.
    val fondo = if (!entry.realtime) {
        Modifier.background(MaterialTheme.colorScheme.surfaceVariant)
    } else {
        Modifier
    }

    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onOpenTrain(entry) }
            .then(fondo)
            .padding(vertical = 12.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Cifre tabulari e semicondensate: incolonnano come un tabellone vero,
        // senza l'aria da terminale che dava il monospace.
        Text(
            entry.scheduledTime ?: "--:--",
            style = Cifre.riga.copy(fontSize = 19.sp, lineHeight = 22.sp),
            fontWeight = FontWeight.SemiBold,
            textDecoration = if (cancelled) TextDecoration.LineThrough else null,
        )

        Column(
            Modifier
                .weight(1f)
                .padding(horizontal = 12.dp),
        ) {
            Text(
                entry.direction.orEmpty(),
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textDecoration = if (cancelled) TextDecoration.LineThrough else null,
            )
            Row {
                Text(
                    entry.label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                /*
                 * Senza tempo reale non si scrive niente sul ritardo, e lo si
                 * dice.
                 *
                 * La riga porta `delayMinutes = 0` perche' il modello vuole un
                 * intero, ma quello zero non e' una misura: di quella corsa
                 * nessuno sa se e' in ritardo. Tacere e basta la renderebbe
                 * identica a un treno confermato puntuale, che e' la cosa
                 * precisa da non far credere.
                 */
                if (!entry.realtime) {
                    Text(
                        "  orario previsto",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // Il ritardo a destra non l'ha misurato nessuno: vedi `ritardoDedotto`.
                if (entry.realtime && !cancelled && entry.ritardoDedotto) {
                    Text(
                        "  nessun rilevamento",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (cancelled) {
                    Text(
                        if (entry.state == TrainState.CANCELLED) "  Soppresso"
                        else "  Non ferma qui",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }

        /*
         * Il ritardo in una colonna sua, allineato a destra, come nell'elenco.
         *
         * Stava attaccato alla sigla del treno, «REG 2619  +2 min», e si spostava
         * con la sua lunghezza: scorrendo il tabellone i ritardi non stavano in
         * colonna (segnalato il 19/09/2026). La colonna e' larga quanto «+888
         * min» col carattere del telefono, e tiene il posto anche vuota.
         * Soppressioni e orario previsto restano sotto la sigla: sono frasi, non
         * cifre da confrontare.
         */
        Box(Modifier.widthIn(min = larghezzaRitardo()), contentAlignment = Alignment.CenterEnd) {
            if (entry.realtime && !cancelled && (entry.delayMinutes != 0 || entry.state == TrainState.DELAYED)) {
                Text(
                    // In ritardo senza cifra: EAV a volte lo dice senza dire di quanto.
                    if (entry.delayMinutes != 0) delayLabel(entry.delayMinutes) else "in ritardo",
                    style = CIFRE_RITARDO,
                    color = if (entry.delayMinutes != 0) stateColor(entry.state, entry.delayMinutes) else lateColor(),
                    maxLines = 1,
                )
            }
        }

        Column(
            // Minima e non fissa: un binario dal nome lungo allarga la colonna
            // invece di andare a capo a meta' parola.
            Modifier
                .padding(start = 12.dp)
                .widthIn(min = 52.dp),
            horizontalAlignment = Alignment.End,
        ) {
            /*
             * Tre stati, tre colori: rosso il binario cambiato, verde quello
             * confermato — l'effettivo e' arrivato ed e' quello annunciato —
             * nero quello ancora soltanto previsto. Prima gli ultimi due si
             * leggevano uguali, e la conferma, che e' il momento in cui ci si
             * alza per andare in banchina, non si vedeva affatto.
             */
            // La stessa pillola dell'elenco e del dettaglio: il binario vecchio
            // barrato sotto quello nuovo lo disegna lei, perche' chi era andato
            // al 3 e legge 4 deve poter riconoscere il proprio treno.
            BinarioPillola(
                entry.scheduledPlatform,
                entry.actualPlatform,
                piccola = true,
                segnaposto = true,
                inCaricamento = binarioInArrivo,
            )
            if (entry.inStation) {
                Text(
                    "in arrivo",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

/** Il ritardo nel tabellone: le cifre tabulari dell'elenco dei risultati. */
private val CIFRE_RITARDO = Cifre.riga.copy(fontSize = 15.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold)

/** Quanto e' larga la colonna del ritardo: «+888 min», misurato col carattere vero. */
@Composable
private fun larghezzaRitardo(): Dp {
    val misura = rememberTextMeasurer()
    val densita = LocalDensity.current
    return remember(densita) {
        with(densita) { misura.measure("+888 min", CIFRE_RITARDO).size.width.toDp() }
    }
}

/**
 * Una stazione preferita: si tocca e si apre il suo tabellone.
 *
 * La stellina piena a destra la toglie, cosi' il gesto per aggiungerla e quello
 * per rimuoverla sono lo stesso simbolo, in due posti diversi.
 */
@Composable
private fun FavoriteStationRow(
    station: Station,
    onOpen: () -> Unit,
    onRemove: () -> Unit,
) {
    Card(
        Modifier.fillMaxWidth().clickable(onClick = onOpen),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Row(
            Modifier.padding(start = 16.dp, top = 4.dp, end = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NomeStazione(
                station.name,
                station.rfiCode,
                station.idNazionale,
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
            )
            IconButton(onClick = onRemove) {
                Icon(
                    Icons.Filled.Star,
                    contentDescription = "Togli dalle preferite",
                    tint = MaterialTheme.colorScheme.tertiary,
                )
            }
        }
    }
}
