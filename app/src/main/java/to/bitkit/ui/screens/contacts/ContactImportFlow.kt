package to.bitkit.ui.screens.contacts

import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import to.bitkit.models.PubkyProfile
import to.bitkit.ui.Routes

internal fun hasPendingImport(profile: PubkyProfile?, contacts: List<PubkyProfile>): Boolean =
    profile != null && contacts.isNotEmpty()

/** Leaving the import screens for any other screen drops the pending import. */
internal fun shouldDiscardPendingImport(previous: NavDestination?, destination: NavDestination): Boolean =
    previous.isContactImportRoute() && !destination.isContactImportRoute()

private fun NavDestination?.isContactImportRoute(): Boolean =
    this?.hasRoute<Routes.ContactImportOverview>() == true ||
        this?.hasRoute<Routes.ContactImportSelect>() == true
