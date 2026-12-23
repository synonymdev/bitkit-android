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
}
