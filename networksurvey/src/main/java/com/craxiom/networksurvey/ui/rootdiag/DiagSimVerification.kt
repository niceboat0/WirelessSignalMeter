package com.craxiom.networksurvey.ui.rootdiag

internal enum class DiagSimVerificationStatus {
    Verified, PacketsOnly, NoData, MappingUnavailable, TagsUnavailable,
    SubscriptionUnavailable, CollectorUnavailable, SelectionChanged,
}

internal data class DiagSimVerification(
    val slot: Int,
    val subscriptionId: Int?,
    val epoch: Long,
    val diagnosticSim: Int?,
    val status: DiagSimVerificationStatus,
    val packetAgeMs: Long? = null,
    val measurementAgeMs: Long? = null,
)

/** Mapping and live measurements are separate evidence; packet counts alone cannot confirm signal. */
internal fun verifyDiagSimEvidence(
    expected: SimTarget,
    current: SimTarget,
    bindings: ModemSimBindings?,
    tagged: Boolean,
    signal: RootSignalState,
    startedAt: Long,
    now: Long,
): DiagSimVerification {
    val sim = bindings?.subscription(expected.slot)
    val source = sim?.let { signal.simReception[it] }
    val packetAge = source?.lastPacketAt?.let { (now - it).coerceAtLeast(0) }
    val measurementAge = source?.lastMeasurementAt?.let { (now - it).coerceAtLeast(0) }
    val currentContext = signal.subscriptionEpoch == expected.epoch
    val measuredAfterCheck = currentContext && signal.records.any { record ->
        val age = record.data.optLong("meas_age_ms", record.data.optLong("seen_age_ms", -1))
        record.type == "serving" && record.data.diagSim() == sim &&
            (!record.data.has("subscription_epoch") || record.data.optLong("subscription_epoch") == expected.epoch) &&
            record.id !in signal.cachedMeasureIds && record.hasLiveSignalMeasurement(now) &&
            age >= 0 && record.receivedAt - age >= startedAt &&
            record.data.optString("rat") in setOf("LTE", "NR") &&
            record.data.optInt("pci", -1) >= 0 && record.data.optInt("arfcn", -1) >= 0
    }
    val recentPackets = currentContext && listOfNotNull(source?.lastPacketAt, source?.lastRecordAt)
        .any { now - it in 0..DIAG_SERVING_TIMEOUT_MS }
    val status = when {
        expected != current -> DiagSimVerificationStatus.SelectionChanged
        expected.slot !in 1..2 || expected.subscriptionId == null || expected.count == 0 ->
            DiagSimVerificationStatus.SubscriptionUnavailable
        signal.status != RootDiagStatus.Running -> DiagSimVerificationStatus.CollectorUnavailable
        !tagged -> DiagSimVerificationStatus.TagsUnavailable
        sim == null -> DiagSimVerificationStatus.MappingUnavailable
        measuredAfterCheck -> DiagSimVerificationStatus.Verified
        recentPackets -> DiagSimVerificationStatus.PacketsOnly
        else -> DiagSimVerificationStatus.NoData
    }
    return DiagSimVerification(expected.slot, expected.subscriptionId, expected.epoch, sim, status,
        packetAge.takeIf { currentContext }, measurementAge.takeIf { currentContext })
}
