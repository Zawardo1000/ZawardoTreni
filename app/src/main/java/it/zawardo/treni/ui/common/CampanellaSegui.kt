package it.zawardo.treni.ui.common

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.NotificationsNone
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import it.zawardo.treni.ServiceLocator
import it.zawardo.treni.data.local.PreferenzeSegui
import it.zawardo.treni.service.AvvisoDiscesa
import it.zawardo.treni.service.FermataDiDiscesa
import it.zawardo.treni.service.OpzioniSegui
import it.zawardo.treni.service.TrainFollowService
import it.zawardo.treni.ui.theme.TreniBrand
import kotlinx.coroutines.launch

/**
 * La campanella di «Segui treno», con il pannello che apre.
 *
 * Toccarla non avvia niente: apre il pannello dove si sceglie fin quando
 * seguire e se farsi avvisare prima di scendere (deciso con l'utente il
 * 28/10/2026). Mentre si segue lo riapre con le scelte in corso, cosi' a bordo
 * si possono cambiare fermata e minuti, e da li' si smette.
 *
 * Il permesso delle notifiche si chiede qui, dopo la conferma: senza, il
 * servizio partirebbe muto — notifica invisibile e nessun avviso.
 */
@Composable
fun CampanellaSegui(
    seguendo: Boolean,
    /** "Segui questo treno", "Segui questo viaggio": per chi legge lo schermo. */
    descrizione: String,
    titolo: String,
    /** La salita dell'ultimo treno seguito: e' li' che «quando parte» chiude. */
    ultimaSalita: String,
    /** Dove si scende alla fine, se si sa. */
    discesa: String?,
    /** Piu' treni seguiti insieme: la tendina offre «a ogni discesa». */
    viaggio: Boolean,
    fermate: List<FermataDiDiscesa>,
    avvia: (OpzioniSegui) -> Unit,
    ferma: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var aperto by remember { mutableStateOf(false) }
    var inAttesa by remember { mutableStateOf<OpzioniSegui?>(null) }

    val permesso = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { concesso ->
        if (concesso) inAttesa?.let(avvia)
        inAttesa = null
    }
    val conferma: (OpzioniSegui) -> Unit = { opzioni ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            inAttesa = opzioni
            permesso.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            avvia(opzioni)
        }
    }

    IconButton(onClick = { aperto = true }) {
        Icon(
            if (seguendo) Icons.Filled.NotificationsActive else Icons.Filled.NotificationsNone,
            contentDescription = if (seguendo) "Opzioni di Segui treno" else descrizione,
            tint = if (seguendo) TreniBrand.star else LocalContentColor.current,
        )
    }

    if (!aperto) return
    // Il pannello aspetta le preferenze: aperto coi valori di fabbrica e poi
    // corretto sotto il dito, cambierebbe una scelta mentre la si guarda.
    val preferenze = ServiceLocator.settings.preferenzeSegui.collectAsState(initial = null).value ?: return
    val inCorso = TrainFollowService.opzioni.collectAsState().value.takeIf { seguendo }

    PannelloSegui(
        titolo = titolo,
        seguendo = seguendo,
        ultimaSalita = ultimaSalita,
        discesa = discesa,
        viaggio = viaggio,
        fermate = fermate,
        iniziali = inCorso ?: preferenze.comeOpzioni(viaggio, fermate),
        minutiIniziali = inCorso?.avvisoDiscesa?.minuti ?: preferenze.minuti,
        onSegui = { opzioni, minuti ->
            aperto = false
            scope.launch {
                ServiceLocator.settings.setPreferenzeSegui(
                    PreferenzeSegui(opzioni.finoAllaPartenza, opzioni.avvisoDiscesa != null, minuti),
                )
            }
            // Mentre si segue cambiano le scelte di cio' che si segue, che puo'
            // essere il viaggio intero di cui questa schermata mostra un treno.
            if (seguendo) TrainFollowService.aggiorna(context, opzioni) else conferma(opzioni)
        },
        onSmetti = {
            aperto = false
            ferma()
        },
        onChiudi = { aperto = false },
    )
}

/** Le scelte dell'ultima volta, sulla corsa di adesso. */
private fun PreferenzeSegui.comeOpzioni(viaggio: Boolean, fermate: List<FermataDiDiscesa>) =
    OpzioniSegui(
        finoAllaPartenza = finoAllaPartenza,
        avvisoDiscesa = when {
            !avvisoDiscesa -> null
            viaggio -> AvvisoDiscesa(minuti, ogniDiscesa = true)
            // La discesa, o il capolinea se non si sa: e' l'ultima voce.
            else -> fermate.lastOrNull()?.comeAvviso(minuti)
        },
    )

@Composable
private fun PannelloSegui(
    titolo: String,
    seguendo: Boolean,
    ultimaSalita: String,
    discesa: String?,
    viaggio: Boolean,
    fermate: List<FermataDiDiscesa>,
    iniziali: OpzioniSegui,
    minutiIniziali: Int,
    onSegui: (OpzioniSegui, Int) -> Unit,
    onSmetti: () -> Unit,
    onChiudi: () -> Unit,
) {
    var finoAllaPartenza by remember { mutableStateOf(iniziali.finoAllaPartenza) }
    var avvisa by remember { mutableStateOf(iniziali.avvisoDiscesa != null) }
    var minuti by remember { mutableStateOf(minutiIniziali) }
    /*
     * Null vuol dire «a ogni discesa», che c'e' solo in un viaggio. Sulla corsa
     * singola la voce di partenza e' l'ultima: la discesa, o il capolinea.
     */
    var scelta by remember {
        val avviso = iniziali.avvisoDiscesa
        mutableStateOf(
            fermate.firstOrNull {
                avviso != null && !avviso.ogniDiscesa && it.numero == avviso.numero &&
                    it.stazioneRfi == avviso.stazioneRfi && it.arrivo == avviso.arrivoNoto
            } ?: if (viaggio) null else fermate.lastOrNull(),
        )
    }
    val sceltaPossibile = viaggio || fermate.isNotEmpty()

    AlertDialog(
        onDismissRequest = onChiudi,
        title = { Text(titolo) },
        confirmButton = {
            TextButton(
                onClick = {
                    val avviso = when {
                        finoAllaPartenza || !avvisa || !sceltaPossibile -> null
                        scelta == null -> AvvisoDiscesa(minuti, ogniDiscesa = true)
                        else -> scelta!!.comeAvviso(minuti)
                    }
                    onSegui(OpzioniSegui(finoAllaPartenza, avviso), minuti)
                },
            ) { Text(if (seguendo) "Aggiorna" else "Segui") }
        },
        dismissButton = {
            if (seguendo) {
                TextButton(onClick = onSmetti) {
                    Text("Smetti di seguire", color = MaterialTheme.colorScheme.error)
                }
            } else {
                TextButton(onClick = onChiudi) { Text("Annulla") }
            }
        },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                RigaSpunta(
                    attiva = finoAllaPartenza,
                    titolo = if (viaggio) "Smetti quando parte l'ultimo treno" else "Smetti quando il treno parte",
                    sotto = if (viaggio) {
                        "Da $ultimaSalita. I treni prima restano seguiti fino al cambio."
                    } else {
                        "Da $ultimaSalita."
                    },
                    onCambia = { finoAllaPartenza = it },
                )
                if (!finoAllaPartenza) {
                    val finoA = discesa ?: scelta?.nome?.takeIf { avvisa } ?: fermate.lastOrNull()?.nome
                    Text(
                        (if (finoA != null) "Segui fino a $finoA. " else "Segui fino a dove scendi. ") +
                            "A bordo i ritardi aggiornano la notifica senza suonare.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 48.dp, bottom = 8.dp),
                    )
                    RigaSpunta(
                        attiva = avvisa && sceltaPossibile,
                        titolo = "Avvisami prima di scendere",
                        sotto = if (sceltaPossibile) {
                            "Suona una volta, quando all'arrivo previsto mancano i minuti scelti."
                        } else {
                            "Le fermate non sono ancora caricate."
                        },
                        abilitata = sceltaPossibile,
                        onCambia = { avvisa = it },
                    )
                    if (avvisa && sceltaPossibile) {
                        Column(
                            Modifier.padding(start = 48.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TendinaFermate(viaggio, fermate, scelta) { scelta = it }
                            /*
                             * Caselle a larghezza divisa e non `FilterChip`: cinque
                             * chip affiancati non ci stanno su un telefono stretto,
                             * e stretti a forza il loro margine interno taglia il
                             * testo — «10′» diventava «1».
                             */
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                AvvisoDiscesa.MINUTI_POSSIBILI.forEach { m ->
                                    val scelto = minuti == m
                                    Surface(
                                        selected = scelto,
                                        onClick = { minuti = m },
                                        shape = MaterialTheme.shapes.small,
                                        color = if (scelto) MaterialTheme.colorScheme.secondaryContainer
                                        else Color.Transparent,
                                        border = if (scelto) null
                                        else BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                        modifier = Modifier.weight(1f).height(36.dp),
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Text("$m′", style = MaterialTheme.typography.labelLarge, maxLines = 1)
                                        }
                                    }
                                }
                            }
                            Text(
                                "minuti prima dell'arrivo previsto",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
    )
}

@Composable
private fun RigaSpunta(
    attiva: Boolean,
    titolo: String,
    sotto: String,
    abilitata: Boolean = true,
    onCambia: (Boolean) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = abilitata) { onCambia(!attiva) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = attiva, onCheckedChange = onCambia, enabled = abilitata)
        Column(Modifier.weight(1f)) {
            Text(
                titolo,
                style = MaterialTheme.typography.bodyLarge,
                color = if (abilitata) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                sotto,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * La fermata dell'avviso. In un viaggio le fermate stanno sotto il nome del
 * loro treno, e in testa c'e' «a ogni discesa»: scendere per un cambio e'
 * scendere comunque.
 */
@Composable
private fun TendinaFermate(
    viaggio: Boolean,
    fermate: List<FermataDiDiscesa>,
    scelta: FermataDiDiscesa?,
    onScegli: (FermataDiDiscesa?) -> Unit,
) {
    var aperta by remember { mutableStateOf(false) }
    Box {
        OutlinedCard(onClick = { aperta = true }, modifier = Modifier.fillMaxWidth()) {
            Row(
                Modifier.padding(start = 12.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    scelta?.let { voce(it, conTreno = viaggio) } ?: "A ogni discesa, cambi compresi",
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f),
                )
                Icon(Icons.Filled.ArrowDropDown, contentDescription = null)
            }
        }
        DropdownMenu(expanded = aperta, onDismissRequest = { aperta = false }) {
            if (viaggio) {
                DropdownMenuItem(
                    text = { Text("A ogni discesa, cambi compresi") },
                    onClick = { onScegli(null); aperta = false },
                )
            }
            fermate.groupBy { it.numero }.values.forEach { delTreno ->
                if (viaggio) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                delTreno.first().treno,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        },
                        onClick = {},
                        enabled = false,
                    )
                }
                delTreno.forEach { fermata ->
                    DropdownMenuItem(
                        text = { Text(voce(fermata, conTreno = false)) },
                        onClick = { onScegli(fermata); aperta = false },
                    )
                }
            }
        }
    }
}

private fun voce(fermata: FermataDiDiscesa, conTreno: Boolean): String = buildString {
    append(fermata.nome)
    fermata.arrivo?.let { append(" · ").append(it.format(ORA_DEL_GIORNO)) }
    if (conTreno) append(" · ").append(fermata.treno)
}
