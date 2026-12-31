package com.craxiom.networksurvey.ui.theme

/**
 * Stored values of the interface style preference and migration from older choices.
 * Kept free of Android types so it is unit tested.
 */
object InterfaceStylePreference {
    const val STANDARD = "standard"
    const val ENGINEERING = "engineering"
    const val DASHBOARD = "dashboard"
    const val OUTDOOR = "outdoor"
    private const val LEGACY_MINIMAL = "minimal"

    /** Values written by 1.2.x and earlier. */
    const val LEGACY_CLASSIC = "classic"
    const val LEGACY_COMPACT = "compact"

    val values = listOf(STANDARD, ENGINEERING, DASHBOARD, OUTDOOR)

    /**
     * Maps any stored value to a current one. Removed minimal migrates to standard.
     */
    fun migrate(raw: String?): String = when (raw) {
        LEGACY_CLASSIC -> STANDARD
        LEGACY_COMPACT -> ENGINEERING
        LEGACY_MINIMAL -> STANDARD
        in values -> raw!!
        else -> STANDARD
    }

    /** True when the stored value must be rewritten so the migration runs only once. */
    fun needsRewrite(raw: String?): Boolean = raw != null && migrate(raw) != raw
}
