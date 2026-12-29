package com.craxiom.networksurvey.ui.theme

/**
 * Stored values of the interface style preference and the migration from the old
 * three-way choice (classic / minimal / compact). Kept free of Android types so it is unit tested.
 */
object InterfaceStylePreference {
    const val STANDARD = "standard"
    const val ENGINEERING = "engineering"
    const val DASHBOARD = "dashboard"
    const val OUTDOOR = "outdoor"
    const val MINIMAL = "minimal"

    /** Values written by 1.2.x and earlier. */
    const val LEGACY_CLASSIC = "classic"
    const val LEGACY_COMPACT = "compact"

    val values = listOf(STANDARD, ENGINEERING, DASHBOARD, OUTDOOR, MINIMAL)

    /**
     * Maps any stored value to a current one: classic becomes standard, compact becomes the
     * engineering table, minimal keeps its name (it is now the summary-only style), and a missing
     * or unknown value falls back to the default.
     */
    fun migrate(raw: String?): String = when (raw) {
        LEGACY_CLASSIC -> STANDARD
        LEGACY_COMPACT -> ENGINEERING
        in values -> raw!!
        else -> STANDARD
    }

    /** True when the stored value must be rewritten so the migration runs only once. */
    fun needsRewrite(raw: String?): Boolean = raw != null && migrate(raw) != raw
}
