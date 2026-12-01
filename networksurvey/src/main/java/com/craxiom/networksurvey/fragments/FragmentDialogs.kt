@file:JvmName("FragmentDialogs")

package com.craxiom.networksurvey.fragments

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.res.stringResource
import androidx.fragment.app.FragmentManager
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.ui.common.dialogs.ComposeDialogFragment
import com.craxiom.networksurvey.ui.common.dialogs.NsMessageDialog
import com.craxiom.networksurvey.ui.common.styledCharSequenceToAnnotatedString

/**
 * Java-callable entry points that show the app's shared Compose dialogs from the legacy
 * Fragment-based screens. Each function bridges into a [ComposeDialogFragment] so the Java code
 * stays a single call and all dialog styling lives in the shared Compose components.
 */

private const val TAG_CELLULAR_INFO = "CellularInfo"

/**
 * Shows the cellular terms information dialog. The title and styled body are resolved by the caller
 * (they vary by cellular protocol), so the body is passed through as a [CharSequence] and rendered
 * with its inline styling preserved.
 */
fun showCellularInfo(fragmentManager: FragmentManager, title: String, message: CharSequence) {
    ComposeDialogFragment.show(fragmentManager, TAG_CELLULAR_INFO) { dismiss ->
        NsMessageDialog(
            title = title,
            message = styledCharSequenceToAnnotatedString(message, MaterialTheme.colorScheme.primary),
            onDismiss = dismiss,
            icon = Icons.Outlined.Info,
        )
    }
}

