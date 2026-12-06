package com.craxiom.networksurvey.db

import android.content.Context
import android.os.SystemClock
import android.telephony.SubscriptionManager
import com.craxiom.networksurvey.model.CellularRecordWrapper
import com.google.protobuf.util.JsonFormat
import org.json.JSONArray
import org.json.JSONObject

/** Runs on the existing cellular processing thread, never on the signal page's composition. */
internal object TaskAndroidArchive {
    private val printer = JsonFormat.printer().preservingProtoFieldNames().omittingInsignificantWhitespace()

    @JvmStatic fun record(context: Context, records: List<CellularRecordWrapper>, subscriptionId: Int) {
        val taskId = SurveyTaskStore.peekActiveTaskId() ?: return
        runCatching {
            val rows = JSONArray()
            for (record in records) {
                val json = JSONObject(printer.print(record.cellularRecord)).optJSONObject("data") ?: continue
                rows.put(JSONObject().put("rat", record.cellularProtocol.name).put("data", json))
            }
            val slot = runCatching { SubscriptionManager.getSlotIndex(subscriptionId) }.getOrDefault(-1)
            TaskDiagnosticArchive.append(taskId, JSONObject().put("type", "android_cellular_batch")
                .put("source", "android").put("task_id", taskId).put("clock_id", SurveyTaskStore.CLOCK_ID)
                .put("received_time_ms", System.currentTimeMillis()).put("received_elapsed_ms", SystemClock.elapsedRealtime())
                .put("subscription_id", subscriptionId).put("sim_slot", slot).put("cells", rows))
        }.onFailure { timber.log.Timber.w(it, "Could not archive Android cellular batch") }
    }
}
