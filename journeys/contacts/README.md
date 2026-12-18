# Contacts

On Paykit v0.2 a contact is a peer the open Paykit wallet keeps: adding one unblocks it, keeps it and
allows it to connect, and deleting one removes the kept peer and its reply permission and blocks it,
so a re-add unblocks it again. Contacts need the open wallet: while it is closed the list is empty
and adding or deleting fails. A Pubky Ring identity can't enroll in Paykit on v0.2 yet, so Bitkit
keeps its contacts itself: the list, detail, edit, removal and add work, and the contacts move to the
wallet's allow list once it opens for that identity. When another device holds this identity's
wallet, Contacts shows "Use This Device?" first.

Every journey here needs a build with `PaykitFeatureFlags.arePaymentsAvailable` set to true; with it
off, Contacts and its screens show Coming Soon. Use identities created in Bitkit, not Ring.

`link-contact-after-resume.xml` checks saving a new contact, leaving and reopening Bitkit, and
finding the contact once, without adding it again. It requires two disposable identities.

`delete-newly-saved-contact.xml` checks deletion directly from the saved contact and adding that
contact again. Deleted contact screens must not remain in Back history.

`delete-contact-from-edit.xml` checks deleting from Edit Contact: progress while the delete runs,
the Contact deleted toast, then Contacts.
