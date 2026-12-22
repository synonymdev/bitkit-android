# Contacts

On Paykit v0.2 a contact is a peer the open Paykit wallet keeps: adding one keeps it, and deleting one
removes the kept peer and its reply permission but blocks no one. The Shop import skips a seller
deleted on this device until they are added again. Contacts change only in the open wallet: while it is
closed the list shows the contacts last read, and adding or deleting fails. Until the wallet of a Pubky
Ring identity opened here for the first time, Bitkit keeps its contacts itself: the list, detail, edit,
removal and add work, and the contacts move to the wallet's allow list once it opens. From then on they
work as for an identity created in Bitkit, also Pay and Request. While its wallet is closed the empty list
shows Try Again (`ContactsRetry`), which starts the wallet again, or opens Ring to approve Bitkit when Ring
manages the pubky.

Every journey here needs a build with `PaykitFeatureFlags.arePaymentsAvailable` set to true; with it
off, Contacts and its screens show Coming Soon. Use identities created in Bitkit, not Ring, except for
the import journeys, which need a Ring identity.

`link-contact-after-resume.xml` checks saving a new contact, leaving and reopening Bitkit, and
finding the contact once, without adding it again, and reaching Request. It requires two disposable identities.

`contact-pay-private-link-pending.xml` checks that a saved contact is paid through its private list
first: while the contact has not saved this wallet back, Send opens on the contact's public payment
details, and the private list is paid once both sides have saved each other. A contact without any
payment details says so. It requires three disposable identities.

`contact-pay-font-scale-recreation.xml` checks that Pay on Contact Detail survives the activity
recreation a font-scale change causes while payment details resolve, opens the amount screen once,
and is still cancelled by leaving the screen. Android only: iOS does not recreate the screen on a
Dynamic Type change. The font-scale change must land while the contact is resolving; record a run
where the amount screen opened first as not proven.

Both contact pay journeys need a build with `PaykitFeatureFlags.canPayWithoutRequest` set to true on
a Paykit release that carries pay-without-request (pubky/paykit-rs#956). With the flag off, as in
every release build today, Contact Detail shows no Pay and they do not apply.

`save-during-endpoint-discovery.xml` checks that Add Contact saves while the peer's public endpoint lookup
is slow, and offers Pay only once a payable endpoint is found (with `canPayWithoutRequest` and
`canPayPublicEndpoints`).

A contact that shared no private details is paid at its public endpoints only with
`PaykitFeatureFlags.canPayPublicEndpoints` set to true too, which is off in every build today.

`delete-newly-saved-contact.xml` checks deletion directly from the saved contact and adding that
contact again. Deleted contact screens must not remain in Back history.

`delete-contact-from-edit.xml` checks deleting from Edit Contact: progress while the delete runs,
the Contact deleted toast, then Contacts.

The import journeys (`import-all-contacts.xml`, `import-selected-contacts.xml`,
`import-friend-count.xml`) start from the import overview, which opens after a Pubky Ring sign-in
whose identity has a profile and follows other pubkys, or from Import from Pubky
(`ContactsImportFromPubky`) on the empty contacts list of a signed-in Ring identity. A finished import
opens Let Your Contacts Pay You. The imported contacts stay in Bitkit until the identity's Paykit wallet
opens.

`import-friend-count.xml` checks that the import preview count uses plural forms: "1 friend" for one
follow, "N friends" otherwise, and the locale's own forms in Russian.
