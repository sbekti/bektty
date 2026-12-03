package com.bekti.bektty.terminal

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri

/**
 * Opens [link] in the app the user chose for it, usually the default browser, in its own window
 * rather than inside BekTTY. Returns false when no app opens it.
 */
fun Context.openLink(link: String): Boolean = try {
    startActivity(
        Intent(Intent.ACTION_VIEW, link.toUri())
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )
    true
} catch (_: ActivityNotFoundException) {
    false
}
