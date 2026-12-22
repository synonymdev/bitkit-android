package to.bitkit.flags

import to.bitkit.BuildConfig

object PaykitFeatureFlags {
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

    /**
     * Paying a contact that keeps no details for this wallet at its public ones, which stays off until the review says
     * that the address is public.
     */
    const val canPayPublicEndpoints = false

    /** Whether Paykit payments are on, with the Dev Settings switch. Off keeps the wallet closed, never the profile. */
    fun arePaymentsOn(isSwitchOn: Boolean): Boolean = arePaymentsAvailable && isUiEnabled(isSwitchOn)

    /** Whether Send's contact picker and a contact's Pay action are shown, with the Dev Settings switch. */
    fun canPayContacts(isSwitchOn: Boolean): Boolean = canPayWithoutRequest && arePaymentsOn(isSwitchOn)
}
