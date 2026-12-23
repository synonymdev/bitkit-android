# Contacts

On Paykit v0.2 a contact is a peer the open Paykit wallet keeps: adding one keeps it, and deleting one
removes the kept peer and its reply permission but blocks no one. The Shop import skips a seller
deleted on this device until they are added again. Contacts change only in the open wallet: while it is
closed the list shows the contacts last read, and adding or deleting fails. A Pubky Ring identity can't
enroll in Paykit on v0.2 yet, so Bitkit keeps its contacts itself: the list, detail, edit, removal and add
work, and the contacts move to the wallet's allow list once it opens for that identity.

Every journey here needs a build with `PaykitFeatureFlags.arePaymentsAvailable` set to true; with it
off, Contacts and its screens show Coming Soon. Use identities created in Bitkit, not Ring, except for
the import journeys, which need a Ring identity.

`link-contact-after-resume.xml` checks saving a new contact, leaving and reopening Bitkit, and
finding the contact once, without adding it again. It requires two disposable identities.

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
