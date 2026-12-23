package to.bitkit.flags

import to.bitkit.BuildConfig

object PaykitFeatureFlags {
    /** The regtest dev builds, which have staging Dispatch; every other build keeps Paykit payments off. */
    private const val isDevBuild = BuildConfig.NETWORK == "REGTEST"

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

    /** Paykit payments (contacts, requests, allowances, receipts, public endpoints): on in dev builds only. */
    const val arePaymentsAvailable = isDevBuild

    /**
     * Paying a contact without a request (Send's contact picker, a contact's Pay action): on in dev builds only, until
     * its review was tried on devices.
     */
    const val canPayWithoutRequest = isDevBuild

    /** Whether Paykit payments are on, with the Dev Settings switch. Off keeps the wallet closed, never the profile. */
    fun arePaymentsOn(isSwitchOn: Boolean): Boolean = arePaymentsAvailable && isUiEnabled(isSwitchOn)

    /** Whether Send's contact picker and a contact's Pay action are shown, with the Dev Settings switch. */
    fun canPayContacts(isSwitchOn: Boolean): Boolean = canPayWithoutRequest && arePaymentsOn(isSwitchOn)
}
