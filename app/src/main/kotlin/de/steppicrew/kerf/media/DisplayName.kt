package de.steppicrew.kerf.media

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns

/** The file name the provider shows for [uri], or null if it has none. */
fun Context.displayName(uri: Uri): String? =
    contentResolver
        .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null }
