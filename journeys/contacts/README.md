# Contacts

On Paykit v0.2 a contact is a peer the open Paykit wallet keeps: adding one unblocks it, keeps it and
allows it to connect, and deleting one removes the kept peer and its reply permission and blocks it,
so a re-add unblocks it again. Contacts need the open wallet: while it is closed the list is empty
and adding or deleting fails. A Pubky Ring identity cannot use contacts on v0.2; Contacts shows the
unavailable notice (`ContactsUnavailable`). When another device holds this identity's wallet,
Contacts shows "Use This Device?" first.

Every journey here needs a build with `PaykitFeatureFlags.arePaymentsAvailable` set to true; with it
off, Contacts and its screens show Coming Soon. Use identities created in Bitkit, not Ring.

`link-contact-after-resume.xml` checks saving a new contact, leaving and reopening Bitkit, and
finding the contact once, without adding it again, and reaching Request. It requires two disposable identities.

`contact-pay-private-link-pending.xml` checks that a saved contact is paid through its private list
first: while the contact has not saved this wallet back, the contact payment sheet offers the
contact's public endpoints and pays one only on the user's pick, and the private list is paid once
both sides have saved each other. It requires two disposable identities.

`contact-pay-font-scale-recreation.xml` checks that the contact payment sheet survives the activity
recreation a font-scale change causes, keeping its step and amount, and pays at most once. Android
only: iOS does not recreate the screen on a Dynamic Type change.

Both contact pay journeys need a build with `PaykitFeatureFlags.canPayWithoutRequest` set to true on
a Paykit release that carries pay-without-request (pubky/paykit-rs#956). With the flag off, as in
every release build today, Contact Detail shows no Pay and they do not apply.

`save-during-endpoint-discovery.xml` checks that Add Contact saves while the peer's public endpoint lookup
is slow, and offers Pay only once a payable endpoint is found (with `canPayWithoutRequest`).

`delete-newly-saved-contact.xml` checks deletion directly from the saved contact and adding that
contact again. Deleted contact screens must not remain in Back history.

`delete-contact-from-edit.xml` checks deleting from Edit Contact: progress while the delete runs,
the Contact deleted toast, then Contacts.

The import journeys (`import-all-contacts.xml`, `import-selected-contacts.xml`,
`import-friend-count.xml`) cannot run on Paykit v0.2: no screen leads to the follows import any more
(the Pubky choice screen goes to Profile, and Ring identities cannot use contacts). They are kept for
when the import comes back.

`import-friend-count.xml` checks that the import preview count uses plural forms: "1 friend" for one
follow, "N friends" otherwise, and the locale's own forms in Russian.
