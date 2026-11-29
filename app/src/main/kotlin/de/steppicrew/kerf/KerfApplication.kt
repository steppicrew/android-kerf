package de.steppicrew.kerf

import android.app.Application
import android.content.Context
import de.steppicrew.kerf.billing.Entitlement
import kotlinx.coroutines.MainScope

/** Holds what lives as long as the process: the Kerf Pro entitlement and its Play connection. */
class KerfApplication : Application() {
    val entitlement by lazy { Entitlement(this, MainScope()) }
}

val Context.entitlement: Entitlement get() = (applicationContext as KerfApplication).entitlement
