package to.bitkit.flags

import to.bitkit.BuildConfig

object PaykitFeatureFlags {
    /** Allowances follow this unless dev mode is on and the Dev Settings switch set them on a device. */
    const val areAllowancesEnabledByDefault = true

    /** A dev flag: the Dev Settings [override] counts only while dev mode is on. */
    fun areAllowancesEnabled(
        isDevModeEnabled: Boolean,
        override: Boolean?,
        default: Boolean = areAllowancesEnabledByDefault,
    ): Boolean = if (isDevModeEnabled) override ?: default else default

    /** Pubky identity (Ring sign-in and approval, profile, watch-only accounts) stays live, as in 3.2.0. */
    const val isUiAvailable = !BuildConfig.FEATURE_PAYKIT_UI_DISABLED

    fun isUiEnabled(localFlagEnabled: Boolean): Boolean {
        return isUiAvailable && localFlagEnabled
    }

    /** Paykit payments (contacts, requests, allowances, receipts, public endpoints) stay off until v0.2 brings them. */
    const val arePaymentsAvailable = false

    /**
     * Paying a contact without a request (Send's contact picker, a contact's Pay action), which stays off until its
     * review was tried on devices.
     */
    const val canPayWithoutRequest = false

    /** Whether Send's contact picker and a contact's Pay action are shown, with the user's Paykit UI setting. */
    fun canPayContacts(localFlagEnabled: Boolean): Boolean =
        arePaymentsAvailable && canPayWithoutRequest && isUiEnabled(localFlagEnabled)
}
