package com.craxiom.networksurvey.ui.common

/**
 * Splits label/value cells into grid rows. Pure so the column rules are unit tested:
 * one column below the first breakpoint, one more per breakpoint reached, and a value that is
 * long or spans several lines takes a row of its own.
 */
internal object ParameterGridLayout {
    fun columnsFor(widthDp: Float, breakpoints: List<Int>, maxColumns: Int = 4): Int =
        (1 + breakpoints.count { widthDp >= it }).coerceIn(1, maxColumns)

    fun isWide(value: String, wideValueChars: Int): Boolean =
        '\n' in value || value.length > wideValueChars

    /** Returns rows of indices into [values]; every row holds at most [columns] cells. */
    fun rows(values: List<String>, columns: Int, wideValueChars: Int): List<List<Int>> {
        if (columns <= 1) return values.indices.map { listOf(it) }
        val rows = ArrayList<List<Int>>()
        var current = ArrayList<Int>(columns)
        for ((index, value) in values.withIndex()) {
            if (isWide(value, wideValueChars)) {
                if (current.isNotEmpty()) {
                    rows += current
                    current = ArrayList(columns)
                }
                rows += listOf(index)
                continue
            }
            current += index
            if (current.size == columns) {
                rows += current
                current = ArrayList(columns)
            }
        }
        if (current.isNotEmpty()) rows += current
        return rows
    }
}
