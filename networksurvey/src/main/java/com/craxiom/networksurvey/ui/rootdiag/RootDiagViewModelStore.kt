package com.craxiom.networksurvey.ui.rootdiag

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.ViewModelProvider
import android.app.Application

/** Process-scoped store so DIAG collection can outlive the visible activity. */
internal object RootDiagViewModelStore : ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()

    fun get(application: Application): RootDiagViewModel = ViewModelProvider(
        this, ViewModelProvider.AndroidViewModelFactory.getInstance(application),
    )[RootDiagViewModel::class.java]
}
