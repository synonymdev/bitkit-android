package to.bitkit.flags

import to.bitkit.BuildConfig
import to.bitkit.env.Env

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

    /** Whether this build has Paykit payments: contacts, requests, allowances, receipts and public endpoints. */
    val arePaymentsAvailable: Boolean = arePaymentsAvailable(isUiAvailable, Env.paykitDispatchOrigin)

    /** The Paykit wallet they all need opens only with a Dispatch, which mainnet has none of. */
    internal fun arePaymentsAvailable(isUiAvailable: Boolean, dispatchOrigin: String?): Boolean =
        isUiAvailable && dispatchOrigin != null

    /** Paying a contact without a request (Send's contact picker, a contact's Pay action), where payments are on. */
    const val canPayWithoutRequest = true

    /** Whether Paykit payments are on, with the Dev Settings switch. Off keeps the wallet closed, never the profile. */
    fun arePaymentsOn(isSwitchOn: Boolean): Boolean = arePaymentsAvailable && isUiEnabled(isSwitchOn)

    /** Whether Send's contact picker and a contact's Pay action are shown, with the Dev Settings switch. */
    fun canPayContacts(isSwitchOn: Boolean, arePaymentsAvailable: Boolean = this.arePaymentsAvailable): Boolean =
        canPayWithoutRequest && arePaymentsAvailable && isUiEnabled(isSwitchOn)
}
