# Profile

Contact payments have no setting: Settings shows no private or public payment toggles, which
`create-profile.xml` checks. Bitkit can share public payment addresses once a profile is set up. The Paykit v0.1
endpoint files are removed once per identity after the update from v0.1, and again by each sign-out
the user asks for, profile deletion included; a failed removal is logged and doesn't stop the
sign-out. Checking the remote files needs remote storage access beyond the UI journey.

Profile deletion deletes every contact, deletes the pubky.app profile (not for a
Ring identity) and the Bitkit profile copy, then signs out. Bitkit's Paykit data stays on the phone,
so the same identity signs in again without a new enrollment. While another phone goes on with the
wallet, nothing is deleted until the user taps Use This Phone, which
`backup-restore/restored-on-another-phone.xml` checks.

Before that, the deletion ends every subscription still running, those the identity pays and those it
created, and waits until each end is recorded and the other side has it. The question before the deletion
says so. Where one can't end, as with a Ring identity, or didn't within 30 seconds, nothing of the profile
is deleted.

`delete-profile.xml` verifies visible progress and completion when deleting a disposable profile. Use a test identity that may be deleted.

`delete-profile-uncertain-response.xml` checks that interrupted deletion leaves public payment addresses withdrawn and lets the user retry after restart when Bitkit's copy survives. It needs a disposable profile and a controlled homeserver proxy.

`delete-profile-with-subscriptions.xml` verifies that the question names the subscriptions, that Cancel leaves them, and that both sides' subscriptions end with the profile. It needs a second Bitkit wallet.

`unlink-ring-pubky.xml` verifies that a pubky adopted from Pubky Ring shows "Unlink pubky" instead of "Delete Profile" in Edit Profile, returns to profile onboarding after unlinking, and stays available in Pubky Ring. It needs Pubky Ring (`to.pubky.ring`) on the same emulator or device, signed with the same key as the Bitkit build (`app/debug.keystore` for a dev build), which is not a listed capability. Use a disposable Ring identity; a profile created in Bitkit keeps "Delete Profile", covered by `delete-profile.xml`.

For a saved identity, inject a temporary import failure (`concurrent_update`, `shared_state_busy`, or a transport failure) during cold start. Verify that no "Session expired" toast appears, the saved credentials remain, and recovery succeeds after the temporary failure ends. A genuinely invalid session must still produce the existing expiry feedback.

For the reported background-resume case, verify returning directly to Profile with the process still alive, then repeat after the OS recreates the process. A delay in session recovery must keep the saved identity on the profile loading/retry screen rather than show profile onboarding.

Also check the Contacts entry points during delayed or failed session restoration. They must keep a saved identity on the recovery screen, including when identity lookup is still pending. A wallet without a saved identity must still reach onboarding.

With an imported grant that cannot be restored and Ring unavailable, Disconnect must forget the local identity and return to onboarding without requiring server access. The remote profile is not deleted by Disconnect. Repeat with a live session and a homeserver that refuses or never answers: Disconnect must still end on this device within about five seconds, while the session grant can stay on the homeserver. A failed Paykit v0.1 endpoint cleanup does not stop Disconnect; the cleanup runs again at the next sign-in with that identity. These checks require session/network fault injection beyond the journey runner capabilities.

`create-profile.xml` records the name-only saving interval and checks the saved name after reopening and relaunching. Use a fresh unfunded identity per run and record the exact app/SDK revisions and network. With controlled network fault injection, block direct UDP while keeping the configured HTTP relays and homeserver reachable; saving should still complete. Reject the required profile write separately and verify saving reports failure instead of opening Profile. Fault injection is a manual check beyond journey-runner capabilities.

`edit-pubky-app-profile.xml` checks that Edit Profile presents the profile as the public pubky.app profile and that a name edit is saved and survives a relaunch. Use an identity whose pubky.app profile you can open on pubky.app; checking the edit there, and an edit made in pubky.app while Bitkit is open, are manual checks beyond journey-runner capabilities.

On Android, the restart check waits for the full profile (`ProfileViewName`). A matching `ProfileCachedName` during loading does not complete that check. Record an unfinished load separately from a loaded profile with a missing or incorrect name.

`profile-link-validation.xml` checks that Add Link in Edit Profile shows an inline error and keeps Save disabled for a link pubky.app would refuse, and accepts a bare domain. The 100-code-point label and 300-code-point URL limits, and an already-stored invalid link blocking the profile save, are manual checks: long values cannot be typed reliably on a device, and an invalid stored link needs a profile written outside the current app.
