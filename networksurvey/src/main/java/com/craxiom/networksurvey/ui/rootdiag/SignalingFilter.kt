package com.craxiom.networksurvey.ui.rootdiag

/*
 * Signalling list model without Android or JSON types, so the filter tree, the
 * hidden-type rules, multi-word search, per-type counts and the event grouping
 * can be unit tested on the plain JVM. [SignalingScreen] maps each DiagRecord
 * to a [SignalingEntry] once and runs everything here on the entries.
 */

/** Top level of the type tree. The order is the order of the filter sheet and the row tags. */
internal enum class SignalingLayer(val key: String, val tag: String, val shortTag: String) {
    RrcNr("rrc_nr", "RRC NR", "NR"),
    RrcLte("rrc_lte", "RRC LTE", "LTE"),
    Nas5gs("nas_5gs", "NAS 5GS", "5GS"),
    NasEps("nas_eps", "NAS EPS", "EPS"),
    Ims("ims", "IMS", "IMS"),
    Other("other", "OTHER", "—"),
    ;

    companion object {
        fun fromKey(key: String): SignalingLayer? = entries.firstOrNull { it.key == key }
    }
}

/** One leaf of the type tree: layer, sub-level (RRC channel, NAS sublayer, SIP) and message name. */
internal data class SignalingKind(val layer: SignalingLayer, val sub: String, val name: String) {
    val key: String get() = "${layer.key}|$sub|$name"
}

internal const val SUB_UNDECODED = "undecoded"
internal const val SUB_DIAGNOSTIC = "diag"

/**
 * What the list needs from one record. [searchText] is already lower case and holds every
 * searchable field, one per line.
 */
internal data class SignalingEntry(
    val id: Long,
    val time: Long,
    val kind: SignalingKind,
    val direction: String,
    val searchText: String,
)

/**
 * Hidden types, stored as patterns `layer|sub|name`. A `*` part matches anything and a
 * shorter pattern matches everything below it, so hiding `rrc_lte|BCCH-DL-SCH|*` also hides
 * SIB types first seen after the rule was saved.
 */
internal data class SignalingFilterState(val hidden: Set<String> = DEFAULT_HIDDEN) {

    fun isHidden(kind: SignalingKind): Boolean = hidden.any { matchesPattern(it, kind) }

    fun isLayerHidden(layer: SignalingLayer) = "${layer.key}|*" in hidden

    /** Tri-state of a node from the counts below it: all shown, none shown or mixed. */
    fun nodeState(kinds: Collection<SignalingKind>): NodeState {
        if (kinds.isEmpty()) return NodeState.On
        val hiddenCount = kinds.count(::isHidden)
        return when (hiddenCount) {
            0 -> NodeState.On
            kinds.size -> NodeState.Off
            else -> NodeState.Partial
        }
    }

    fun setLayer(layer: SignalingLayer, shown: Boolean): SignalingFilterState {
        val rest = hidden.filterNot { it.startsWith("${layer.key}|") }.toSet()
        return copy(hidden = if (shown) rest else rest + "${layer.key}|*")
    }

    /**
     * [known] is every leaf seen so far: showing one branch of a hidden wider rule replaces that
     * rule by rules for its other known branches.
     */
    fun setSub(layer: SignalingLayer, sub: String, shown: Boolean, known: Collection<SignalingKind>): SignalingFilterState {
        val prefix = "${layer.key}|$sub|"
        val next = hidden.filterNot { it.startsWith(prefix) }.toMutableSet()
        if (!shown) {
            next.add("$prefix*")
        } else if (next.remove("${layer.key}|*")) {
            known.filter { it.layer == layer && it.sub != sub }.mapTo(next) { "${layer.key}|${it.sub}|*" }
        }
        return SignalingFilterState(next)
    }

    fun setKind(kind: SignalingKind, shown: Boolean, known: Collection<SignalingKind>): SignalingFilterState {
        val next = hidden.toMutableSet()
        if (!shown) {
            next.add(kind.key)
            return SignalingFilterState(next)
        }
        next.remove(kind.key)
        val layerRule = "${kind.layer.key}|*"
        val subRule = "${kind.layer.key}|${kind.sub}|*"
        if (next.remove(layerRule)) {
            known.filter { it.layer == kind.layer && it.sub != kind.sub }.mapTo(next) { "${it.layer.key}|${it.sub}|*" }
            next.add(subRule)
        }
        if (next.remove(subRule)) {
            known.filter { it.layer == kind.layer && it.sub == kind.sub && it != kind }.mapTo(next) { it.key }
        }
        return SignalingFilterState(next)
    }

    /** "Only this layer": hide every other layer. */
    fun onlyLayer(layer: SignalingLayer): SignalingFilterState = Companion.onlyLayers(listOf(layer))

    fun serialize(): String = hidden.sorted().joinToString("\n")

    companion object {
        /** Undecoded RRC and the collector's diagnostic records stay out of the list until asked for. */
        val DEFAULT_HIDDEN: Set<String> = SignalingLayer.entries.flatMapTo(linkedSetOf()) {
            listOf("${it.key}|$SUB_UNDECODED|*", "${it.key}|$SUB_DIAGNOSTIC|*")
        }

        /** "Only these layers": hide every other layer, keep the default hidden rules inside the kept ones. */
        fun onlyLayers(layers: Collection<SignalingLayer>): SignalingFilterState {
            val keep = layers.toSet()
            return SignalingFilterState(
                SignalingLayer.entries.filter { it !in keep }.mapTo(linkedSetOf()) { "${it.key}|*" } +
                    DEFAULT_HIDDEN.filter { rule -> keep.any { rule.startsWith("${it.key}|") } }
            )
        }

        fun parse(text: String?): SignalingFilterState =
            if (text == null) SignalingFilterState()
            else SignalingFilterState(text.lineSequence().map(String::trim).filter(String::isNotEmpty).toSet())

        fun matchesPattern(pattern: String, kind: SignalingKind): Boolean {
            val parts = pattern.split('|')
            val values = listOf(kind.layer.key, kind.sub, kind.name)
            for ((index, value) in values.withIndex()) {
                val part = parts.getOrNull(index) ?: return true
                if (part == "*") {
                    if (index == parts.lastIndex) return true
                    continue
                }
                if (part != value) return false
            }
            return parts.size <= values.size
        }
    }
}

internal enum class NodeState { On, Off, Partial }

/** Counts per layer, per sub-level and per leaf for the filter sheet. */
internal data class SignalingKindTree(val layers: List<LayerNode>) {
    data class LayerNode(val layer: SignalingLayer, val count: Int, val subs: List<SubNode>) {
        val kinds: List<SignalingKind> get() = subs.flatMap { sub -> sub.leaves.map { it.kind } }
    }
    data class SubNode(val name: String, val count: Int, val leaves: List<Leaf>)
    data class Leaf(val kind: SignalingKind, val count: Int)

    val kinds: List<SignalingKind> get() = layers.flatMap { it.kinds }

    fun countOf(layer: SignalingLayer): Int = layers.firstOrNull { it.layer == layer }?.count ?: 0

    companion object {
        fun build(entries: List<SignalingEntry>): SignalingKindTree {
            val counts = entries.groupingBy { it.kind }.eachCount()
            val layers = counts.keys.groupBy { it.layer }.toSortedMap(compareBy { it.ordinal }).map { (layer, kinds) ->
                val subs = kinds.groupBy { it.sub }.toSortedMap(String.CASE_INSENSITIVE_ORDER).map { (sub, leaves) ->
                    val sorted = leaves.sortedWith(compareByDescending<SignalingKind> { counts.getValue(it) }.thenBy { it.name })
                        .map { Leaf(it, counts.getValue(it)) }
                    SubNode(sub, sorted.sumOf { it.count }, sorted)
                }
                LayerNode(layer, subs.sumOf { it.count }, subs)
            }
            return SignalingKindTree(layers)
        }
    }
}

/**
 * Multi-word search: every term must appear in the entry's text (AND). `key:value` is matched
 * as the phrase `key value`, so `pci:245` finds "PCI 245" without also matching a stray 245.
 */
internal object SignalingSearch {
    fun terms(query: String): List<String> =
        query.trim().lowercase().split(Regex("\\s+")).filter(String::isNotEmpty).map { term ->
            val colon = term.indexOf(':')
            if (colon in 1 until term.lastIndex) term.substring(0, colon) + " " + term.substring(colon + 1) else term
        }

    fun matches(text: String, terms: List<String>): Boolean = terms.all { text.contains(it) }

    /** Lower-cases and joins the searchable fields of one record. */
    fun text(fields: Iterable<String?>): String =
        fields.filterNotNull().map(String::trim).filter(String::isNotEmpty).joinToString("\n").lowercase()
}

/** The signalling list after the type filter and the search, plus the hit count for the search box. */
internal data class SignalingView(val ids: List<Long>, val hits: Int?)

internal fun applySignalingView(
    entries: List<SignalingEntry>,
    filter: SignalingFilterState,
    query: String,
): SignalingView {
    val terms = SignalingSearch.terms(query)
    val ids = entries.filter { entry ->
        !filter.isHidden(entry.kind) && (terms.isEmpty() || SignalingSearch.matches(entry.searchText, terms))
    }.map(SignalingEntry::id)
    return SignalingView(ids, if (terms.isEmpty()) null else ids.size)
}

/* ---------------------------------------------------------------- events */

/** Filter buttons of the event workbench. */
internal enum class EventCategory { All, Handover, Access, Registration, Call, Other }

internal fun eventCategoryMatches(category: EventCategory, type: String, family: String): Boolean {
    val grouped = family in setOf(
        "handover", "redirection", "reselection", "prach", "rrc_access", "attach", "tau", "registration", "call",
        "ims_register",
    )
    return when (category) {
        EventCategory.All -> true
        EventCategory.Handover -> family == "handover" || family == "redirection" || family == "reselection"
        EventCategory.Access -> family == "prach" || family == "rrc_access"
        EventCategory.Registration -> family in setOf("attach", "tau", "registration", "ims_register")
        EventCategory.Call -> family == "call"
        EventCategory.Other -> type != "process_event" || !grouped
    }
}

internal fun eventCategoryCounts(events: List<Pair<String, String>>): Map<EventCategory, Int> =
    EventCategory.entries.associateWith { category ->
        events.count { (type, family) -> eventCategoryMatches(category, type, family) }
    }

/** How loudly an event row speaks. Bad covers failures, rejects, aborts and abnormal releases. */
internal enum class EventSeverity { Bad, Good, Neutral }

private val badWords = listOf("fail", "reject", "abort", "rlf", "drop", "abnormal", "lost", "loss", "barred", "cancel")

internal fun eventSeverity(phase: String, vararg names: String): EventSeverity {
    val p = phase.lowercase()
    if (p == "failure" || p == "release_abnormal" || p == "loss" || p == "reject") return EventSeverity.Bad
    if (names.any { name -> val n = name.lowercase(); badWords.any(n::contains) }) return EventSeverity.Bad
    if (p == "success" || p == "release" || p == "end") return EventSeverity.Good
    return EventSeverity.Neutral
}

/** Events that happened within the same wall-clock second. [second] is epoch seconds, -1 for no time. */
internal data class SecondGroup<T>(val second: Long, val items: List<T>)

/**
 * Groups consecutive items of a time-ordered list by their second. Order is kept, so it works for
 * newest-first live lists and oldest-first replay lists alike; a second that comes back after
 * another one starts a new group.
 */
internal fun <T> groupBySecond(items: List<T>, time: (T) -> Long): List<SecondGroup<T>> {
    val groups = mutableListOf<SecondGroup<T>>()
    var current = mutableListOf<T>()
    var second = Long.MIN_VALUE
    for (item in items) {
        val t = time(item)
        val s = if (t > 0) t / 1000L else -1L
        if (s != second && current.isNotEmpty()) {
            groups.add(SecondGroup(second, current))
            current = mutableListOf()
        }
        second = s
        current.add(item)
    }
    if (current.isNotEmpty()) groups.add(SecondGroup(second, current))
    return groups
}

/* ------------------------------------------------------------ navigation */

/**
 * The detail screen's previous / next walk the list in time order whatever way the list is drawn:
 * previous is the older message, next the newer one. The live list is newest-first and the replay
 * list oldest-first, so stepping the index directly went the wrong way in replay.
 */
internal fun <T> chronological(items: List<T>, time: (T) -> Long, id: (T) -> Long): List<T> =
    items.sortedWith(compareBy<T>(time).thenBy(id))
