package to.bitkit.flags

object PaykitFeatureFlags {
    /** Paykit stays off while the app moves to Paykit v0.2; its flows come back one at a time. */
    const val isUiAvailable = false

    fun isUiEnabled(localFlagEnabled: Boolean): Boolean {
        return isUiAvailable && localFlagEnabled
    }
}
