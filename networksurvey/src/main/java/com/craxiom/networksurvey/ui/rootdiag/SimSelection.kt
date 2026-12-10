package com.craxiom.networksurvey.ui.rootdiag

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import android.telephony.SubscriptionManager
import android.telephony.SubscriptionInfo
import kotlinx.coroutines.flow.asStateFlow

internal data class SimTarget(
    val slot: Int = 0,
    val subscriptionId: Int? = null,
    val count: Int = 0,
    val topology: String = "",
    val epoch: Long = 0,
    val defaultDataSubscriptionId: Int? = null,
    val defaultDataSlot: Int = 0,
) {
    fun isActive(context: Context): Boolean = subscriptionId != null && slot in 1..2 && runCatching {
        val active = context.getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoList.orEmpty()
        val currentTopology = active.map { "${it.simSlotIndex}:${it.subscriptionId}" }.sorted().joinToString(",")
        active.count { it.simSlotIndex == slot - 1 } == 1 &&
            (topology.isEmpty() || topology == currentTopology) &&
            active.any { it.subscriptionId == subscriptionId && it.simSlotIndex == slot - 1 }
    }.getOrDefault(false)
}

internal data class ModemSimBindings(val primarySlot: Int, val secondarySlot: Int) {
    fun subscription(slot: Int): Int? = when {
        slot !in 1..2 -> null
        slot == primarySlot -> 1
        slot == secondarySlot -> 2
        else -> null
    }

    companion object {
        private val line = Regex("^SIM_MAP primary_slot=([0-2]) secondary_slot=([0-2])$")

        fun parse(output: String): ModemSimBindings? {
            val rows = output.lineSequence().mapNotNull { line.matchEntire(it.trim()) }.toList()
            if (rows.size != 1) return null
            val primary = rows[0].groupValues[1].toInt()
            val secondary = rows[0].groupValues[2].toInt()
            if (primary == secondary) return null
            return ModemSimBindings(primary, secondary)
        }
    }
}

/** All live pages follow the signal page's Android subscription selection. */
internal object SimSelection {
    private const val PREFS = "diag_sim_selection"
    private const val KEY = "slot"
    private val state = MutableStateFlow(SimTarget())
    val target = state.asStateFlow()
    private val modem = MutableStateFlow<ModemSimBindings?>(null)
    val bindings = modem.asStateFlow()
    private var initialized = false

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        initialized = true
        val saved = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY, 0)
        state.value = SimTarget(slot = saved.takeIf { it in 1..2 } ?: 0)
    }

    @JvmStatic
    fun savedSlot(context: Context): Int {
        init(context)
        return state.value.slot
    }

    @Synchronized
    fun set(context: Context, slot: Int, subscriptionId: Int?, count: Int, topology: String) {
        val previous = state.value
        val changed = previous.count != count || previous.topology != topology
        val next = SimTarget(slot.takeIf { it in 1..2 } ?: 0, subscriptionId?.takeIf { it >= 0 },
            count, topology, previous.epoch + if (changed) 1 else 0,
            previous.defaultDataSubscriptionId, previous.defaultDataSlot)
        if (state.value == next) return
        if (changed) modem.value = null
        state.value = next
        if (next.slot in 1..2) context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY, next.slot).apply()
    }

    /** Service-owned topology updates also reach signaling/map while Home is not composed. */
    @JvmStatic
    @Synchronized
    fun refreshSubscriptions(context: Context, subscriptions: List<SubscriptionInfo>, defaultDataId: Int) {
        init(context)
        val active = subscriptions.sortedWith(compareBy({ it.simSlotIndex }, { it.subscriptionId }))
        val topology = active.map { "${it.simSlotIndex}:${it.subscriptionId}" }.sorted().joinToString(",")
        val previous = state.value
        val selected = active.firstOrNull { it.simSlotIndex + 1 == previous.slot }
            ?: active.firstOrNull { it.subscriptionId == previous.subscriptionId }
            ?: active.firstOrNull()
        set(context, selected?.simSlotIndex?.plus(1) ?: previous.slot,
            selected?.subscriptionId, active.size, topology)
        val dataId = defaultDataId.takeIf { it >= 0 }
        val dataSlot = active.firstOrNull { it.subscriptionId == dataId }?.simSlotIndex?.plus(1) ?: 0
        if (previous.defaultDataSubscriptionId != dataId || previous.defaultDataSlot != dataSlot) {
            modem.value = null
            state.value = state.value.copy(
                epoch = state.value.epoch + if (previous.epoch == state.value.epoch) 1 else 0,
                defaultDataSubscriptionId = dataId,
                defaultDataSlot = dataSlot,
            )
        }
    }

    @Synchronized
    fun updateBindings(value: ModemSimBindings?) { modem.value = value }

    @Synchronized
    fun updateBindings(value: ModemSimBindings?, epoch: Long): Boolean {
        if (state.value.epoch != epoch) return false
        modem.value = value
        return true
    }

    fun diagnosticSim(tagged: Boolean): Int {
        val selected = state.value
        if (!tagged) return if (selected.count > 1) -1 else 0
        return modem.value?.subscription(selected.slot) ?: if (selected.count > 1) -1 else 0
    }

    /**
     * Returns the modem subscription used by Android's default data card.
     * A null result means the device is single-SIM or the dual-SIM modem mapping
     * is not verified yet; callers must not silently assign another card.
     */
    fun primaryDataDiagnosticSim(tagged: Boolean): Int? {
        val selected = state.value
        if (selected.count <= 1) return null
        if (!tagged || selected.defaultDataSlot !in 1..2) return null
        return modem.value?.subscription(selected.defaultDataSlot)
    }

    /** A pinned or unresolved subscription must never fall back to the other card. */
    fun resolve(simTagged: Boolean, selected: Int, autoSim: Int): Int = when {
        selected == -1 -> -1
        simTagged && selected in 1..2 -> selected
        else -> autoSim
    }

    /** Snapshot order cannot identify a card when Android subscription access is unavailable. */
    fun automaticSim(servingSims: Collection<Int>): Int {
        val known = servingSims.filter { it in 1..2 }.distinct()
        return when (known.size) {
            0 -> 0
            1 -> known.single()
            else -> -1
        }
    }
}
