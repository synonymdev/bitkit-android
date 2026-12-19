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
     * Paying a contact without a request (Send's contact picker, a contact's Pay action) waits for a Paykit release
     * whose bindings carry it; rc1 has none.
     */
    const val canPayWithoutRequest = false

    /** Whether Send's contact picker and a contact's Pay action are shown, with the user's Paykit UI setting. */
    fun canPayContacts(localFlagEnabled: Boolean): Boolean =
        arePaymentsAvailable && canPayWithoutRequest && isUiEnabled(localFlagEnabled)
}
