package de.steppicrew.kerf

import android.app.Application
import android.content.Context
import de.steppicrew.kerf.billing.Entitlement
import de.steppicrew.kerf.export.Exports
import de.steppicrew.kerf.project.ProjectStore
import de.steppicrew.kerf.settings.Settings
import kotlinx.coroutines.MainScope

/** Holds what lives as long as the process: the Kerf Pro entitlement, settings, the recent projects, the export. */
class KerfApplication : Application() {
    val entitlement by lazy { Entitlement(this, MainScope()) }
    val settings by lazy { Settings(this, MainScope()) }
    val projects by lazy { ProjectStore(this, MainScope()) }
    val exports by lazy { Exports(this) }
}

val Context.entitlement: Entitlement get() = (applicationContext as KerfApplication).entitlement

val Context.settings: Settings get() = (applicationContext as KerfApplication).settings

val Context.projects: ProjectStore get() = (applicationContext as KerfApplication).projects

val Context.exports: Exports get() = (applicationContext as KerfApplication).exports
