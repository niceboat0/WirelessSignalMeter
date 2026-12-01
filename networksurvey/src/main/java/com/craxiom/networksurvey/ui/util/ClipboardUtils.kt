package com.craxiom.networksurvey.ui.util

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import android.widget.Toast
import com.craxiom.networksurvey.R

/**
 * Copies [text] to the system clipboard with [clipLabel] and shows a short toast with
 * [toastMessage]. This is the shared copy-to-clipboard entry point for the Compose screens, so
 * prefer it over calling [ClipboardManager] directly.
 */
fun copyTextToClipboard(
    context: Context,
    clipLabel: String,
    text: String,
    toastMessage: String,
    sensitive: Boolean = false,
) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = ClipData.newPlainText(clipLabel, text)
    if (sensitive) {
        val extras = clip.description.extras ?: PersistableBundle()
        extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        clip.description.extras = extras
    }
    clipboard.setPrimaryClip(clip)
    Toast.makeText(context, toastMessage, Toast.LENGTH_SHORT).show()
}

