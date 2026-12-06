package com.craxiom.networksurvey.ui.rootdiag

/**
 * Semantics for modem DIAG hardware events: records with `src="EVENT"` and a
 * positive `event_id`, named by `diag_event_name()` in the collector.
 *
 * These are baseband reports, not over-the-air messages. The ledger therefore
 * labels them with a family and a phase but never turns them into a procedure
 * outcome: an out-of-service report is a modem state, an IRAT "end" report is
 * not proof the target network was accessed, and an SCG failure is not an RRC
 * drop. Every meaning carries a non-claim key so the UI can state the limit.
 *
 * The collector keeps the English name in `msg`/`event`; only the display
 * fields are localized, so the raw evidence stays intact.
 *
 * RRC-derived events (`meas_config`, `mr_trigger`, `reselection`) also use
 * `type="event"` but carry no `event_id`; they are deliberately not touched.
 */
internal object DiagEventSemantics {
    internal data class Meaning(
        val titleKey: String,
        val titleZh: String,
        val family: String,
        val phase: String,
        val nonClaim: String,
    )

    /** A modem report on its own is never a success-rate numerator or denominator. */
    const val NC_MODEM_REPORT = "diag_event_is_modem_report"

    /** An "end" report closes the source-side procedure, not the target access. */
    const val NC_END_IS_NOT_SUCCESS = "diag_event_end_is_not_success"

    /** Out of service may be brief and self-recovering; it is not a drop count. */
    const val NC_OOS_IS_MODEM_STATE = "oos_is_modem_state"

    /** SCG failure releases the secondary cell group; the RRC connection may live on. */
    const val NC_SCG_IS_NOT_RRC_DROP = "scg_failure_is_not_rrc_drop"

    /** A nearby RRC message is a temporal neighbour, not a proven cause. */
    const val NC_LINK_IS_TEMPORAL = "diag_event_rrc_link_is_temporal"

    private val meanings: Map<Int, Meaning> = mapOf(
        /* Call-manager state reports: mode / system / PLMN / service confirmed. */
        417 to Meaning("cm_operational_mode", "无线运行模式", "service", "state", NC_MODEM_REPORT),
        418 to Meaning("cm_system_mode", "无线系统模式", "service", "state", NC_MODEM_REPORT),
        557 to Meaning("cm_plmn_found", "发现 PLMN", "service", "state", NC_MODEM_REPORT),
        558 to Meaning("cm_service_confirmed", "服务已确认", "service", "state", NC_MODEM_REPORT),
        1721 to Meaning("cm_ds_operational_mode", "数据业务运行模式", "service", "state", NC_MODEM_REPORT),
        1741 to Meaning("cm_ds_plmn_found", "数据业务发现 PLMN", "service", "state", NC_MODEM_REPORT),
        1742 to Meaning("cm_ds_service_confirmed", "数据业务服务已确认", "service", "state", NC_MODEM_REPORT),
        1820 to Meaning("cm_ds_system_mode", "数据业务系统模式", "service", "state", NC_MODEM_REPORT),

        /* LTE radio-link and idle mobility. */
        1607 to Meaning("lte_rrc_out_of_service", "LTE 无服务", "service", "loss", NC_OOS_IS_MODEM_STATE),
        1608 to Meaning("lte_rrc_radio_link_failure", "LTE 无线链路失败", "link", "failure", NC_MODEM_REPORT),
        1612 to Meaning("lte_rrc_cell_resel_failure", "LTE 小区重选失败", "reselection", "failure", NC_MODEM_REPORT),
        1613 to Meaning("lte_rrc_ho_failure", "LTE 切换失败", "handover", "failure", NC_MODEM_REPORT),
        2201 to Meaning("lte_rrc_cell_resel_started", "LTE 小区重选开始", "reselection", "request", NC_MODEM_REPORT),
        1807 to Meaning(
            "lte_rrc_irat_redir_from_eutran_start", "LTE 异系统重定向开始",
            "redirection", "request", NC_MODEM_REPORT,
        ),
        1808 to Meaning(
            "lte_rrc_irat_redir_from_eutran_end", "LTE 异系统重定向结束",
            "redirection", "release", NC_END_IS_NOT_SUCCESS,
        ),

        /* NR radio-link, secondary-cell-group and inter-RAT mobility. */
        3189 to Meaning("nr_rrc_ho_failure_v2", "NR 切换失败（V2）", "handover", "failure", NC_MODEM_REPORT),
        3281 to Meaning("nr_rrc_ho_failure_v3", "NR 切换失败（V3）", "handover", "failure", NC_MODEM_REPORT),
        3243 to Meaning("nr_rrc_scg_failure", "NR SCG 失败", "scg", "failure", NC_SCG_IS_NOT_RRC_DROP),
        3279 to Meaning("nr_rrc_mcg_failure", "NR MCG 失败", "link", "failure", NC_MODEM_REPORT),
        3270 to Meaning(
            "nr_rrc_irat_ho_from_nr_start", "NR 异系统切换开始",
            "handover", "request", NC_MODEM_REPORT,
        ),
        3274 to Meaning(
            "nr_rrc_irat_ho_from_nr_failure", "NR 异系统切换失败",
            "handover", "failure", NC_MODEM_REPORT,
        ),
        3275 to Meaning(
            "nr_rrc_irat_ho_from_nr_end", "NR 异系统切换结束",
            "handover", "release", NC_END_IS_NOT_SUCCESS,
        ),
        3271 to Meaning(
            "nr_rrc_irat_redir_from_nr_start", "NR 异系统重定向开始",
            "redirection", "request", NC_MODEM_REPORT,
        ),
        3272 to Meaning(
            "nr_rrc_irat_redir_from_nr_end", "NR 异系统重定向结束",
            "redirection", "release", NC_END_IS_NOT_SUCCESS,
        ),
    )

    /** True only for modem DIAG events, never for RRC-derived `type="event"` records. */
    internal fun isHardwareEvent(src: String, eventId: Int): Boolean = src == "EVENT" && eventId > 0

    internal fun of(eventId: Int): Meaning? = meanings[eventId]

    /*
     * Stored records may predate this table: they carry only the collector's
     * English `display_msg` plus `event_id`. When the id is known the table is
     * authoritative, so a later wording fix also applies to old recordings;
     * when the id is unknown we keep whatever display fields the record stored
     * instead of degrading it to a generic title.
     */
    internal fun effectiveTitleKey(stored: String, eventId: Int): String =
        of(eventId)?.titleKey ?: stored

    internal fun effectivePhase(stored: String, eventId: Int): String =
        of(eventId)?.phase ?: stored

    internal fun effectiveNonClaim(stored: String, eventId: Int): String =
        of(eventId)?.nonClaim ?: stored

    /** Ids the collector subscribes to; used by tests to keep both tables in step. */
    internal val knownIds: Set<Int> get() = meanings.keys
}