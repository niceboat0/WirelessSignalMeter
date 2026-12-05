package com.craxiom.networksurvey.db

import android.content.Context

internal object TestTaskRecovery {
    private var recovered = false

    /** Call from the caller's IO dispatcher, including the collector's injected test dispatcher. */
    @Synchronized fun recover(context: Context) {
        if (!recovered) {
            val tasks = SurveyTaskStore.get(context)
            TestPlanStore.get(context).interruptUnfinished()
            tasks.recoverInterruptedExecution()
            recovered = true
        }
    }
}
