package it.zawardo.treni.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * La sveglia che [TrainFollowService] sposta in avanti a ogni giro. Se suona, i
 * giri si sono fermati: col servizio vivo vuol dire una lettura lenta, e si tace;
 * senza, il sistema lo ha chiuso e nessuno avvisera' dell'arrivo, quindi lo si dice.
 *
 * Sta fuori dal servizio perche' deve funzionare proprio quando il suo processo
 * non c'e' piu'.
 */
class GuardiaSegui : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (TrainFollowService.followed.value.isNotEmpty()) return
        TrainFollowService.avvisaInterruzione(context, intent.getStringExtra(EXTRA_NOME) ?: "Treno seguito")
    }

    companion object {
        const val EXTRA_NOME = "nome"
    }
}
