# Shop Contact Import

These manual cases require a buyer marker writer and an initially unlinked seller
storefront. The existing marketplace fixture starts with linked contacts and does
not provide this first-checkout setup or controlled storage/network interruptions.
Run the same cases on iOS and Android. Record the app commit, SDK version, buyer and
seller public keys, marker publication time, request id and lifecycle transitions.
Never record credentials or Paykit secrets.

## Contract

Shop writes a permanent marker at
`pubky://<buyer>/pub/pubky.app/migrations/seller-auto-follow/v1/<seller>.json` with
matching `seller` and positive `completedAt` fields. The seller must publish
`pubky://<seller>/pub/pubky.app/marketplace/v1/shop.json` with `schemaVersion: 1`,
`recordType: "shop"` and matching `ownerPubky`. Any app with the buyer's pubky.app
write capability can create a marker; a storefront is not proof that Shop wrote it.

On Paykit v0.2 Bitkit imports when the Paykit wallet opens, and again every ten seconds
while the app is in the foreground and online. Each pass reads the markers ten at a
time until they run out or a page can't finish; one import runs at a time. A short or
empty page ends the pass, and the next pass starts again at the first page, so markers
sorting before the cursor are read then. Failed reads can take several passes. This is
not a fixed checkout-latency guarantee. Only missing, unblocked contacts are imported.
Existing labels and records remain unchanged. A deleted contact isn't blocked: this
device remembers it for the signed-in identity and skips it until it is added by hand.
For a Pubky Ring identity whose Paykit wallet hasn't opened here yet, the sellers go to
the contacts Bitkit keeps itself. Importing never authorizes payment.

The cases below were written for Paykit v0.1, where imports ran on each request poll
and started linking; on v0.2 read "poll" as "import pass" and drop the linking checks.

## Cases

1. Start with no saved contact or link to the seller. Publish a valid historical
   marker and storefront, then cold-open Bitkit with contact payments enabled.
   Verify the seller appears without opening Contacts and linking begins. Repeat
   with Bitkit already open, then with a background/resume transition.
2. With Bitkit open and the Paykit wallet already open, publish a new marker and
   storefront. Verify a later pass adds the seller to Contacts while the app stays
   open, without opening Contacts first. Then go offline or to the background, publish
   another one, and verify it appears after the app is back.
3. Seed more than 100 distinct markers and storefronts. Allow successive polls
   until the final seller is imported. Add a marker sorting before the current
   cursor; verify it appears on the next pass, which starts at the first page
   after a short page ends the last one. Previously handled sellers must not cause
   repeated contact writes.
4. Edit one saved seller's label, delete another using Bitkit's normal contact
   removal, and block a third. Retain their Shop markers. Repeat polls and relaunch;
   verify the label stays edited and removed/blocked contacts stay absent or blocked.
   Add the removed seller by hand, and verify it stays through later passes.
   Repeat an edit/removal while marker discovery is in flight, before the save.
5. Supply a malformed marker, mismatched seller, self key, wrong-owner storefront,
   wrong record type/schema and missing storefront. Verify no invalid contact is
   added. Correct one failed storefront and verify it is retried on a later scan.
6. Interrupt discovery, then interrupt the contact refresh after an import commits.
   Restore connectivity and resume/poll. Verify the committed contact becomes
   visible and starts normal linking, without duplicate rows or lost edits.
7. Hold a contact read started before import. Let import save, then release that
   old read. Verify a second fresh read displays the imported contact. Background
   or change identity while discovery/save is waiting; verify no cross-identity
   writes or stale UI results. An admitted SDK write retains normal recovery rules.
8. Hold marker discovery while an import runs, then close and reopen the Paykit
   wallet (background and resume) so a second import starts. Verify the second one
   does not run beside the first and no seller is written twice. Sign out or change
   identity while discovery waits; verify no old-identity import writes, and that
   the next identity's import starts from its first page. A write that was already
   admitted before cancellation must still finish safely.
9. Hold a foreground contact refresh, then open a contact deep link that joins the
   same read. Cancel only the foreground refresh with a connectivity change and
   release the read. Verify the contact link opens using the fresh contacts without
   another lifecycle trigger. Repeat cancelling the link instead; the foreground
   refresh must finish. Cancel both or sign out before release; no stale contacts
   may be published. Controlled read suspension/cancellation is not a journey capability.

Record observed timing and failures separately from unit-test results. Passing
these cases without a payment does not prove Shop order-paid or delivery acceptance.
