# Acceptance test results

T1 to T30 from [SRS.md](SRS.md), run on 31 December 2026 on the release build 1.0 (`versionCode` 2, code shrinking off).

**Result: all 30 pass on emulators. Nothing here was run on a real phone, with a real Wallet account or with real bank messages.** Those checks are at the end.

## What was run

| Run | Build | Android | Result |
| --- | --- | --- | --- |
| A. All device tests | Release, see the note | 8.0 (API 26) and 16 (API 36) emulators | 285 of 285 on each |
| B. By hand, from the setup to a restart of the phone | Release, exactly as built | 8.0 (API 26) emulator | Passed |
| C. Update from builds 027 and 029 | Release, exactly as built | 8.0 (API 26) emulator | Passed |
| D. Desktop tests | Debug | none | 92 of 92 |

- **Signature:** the APKs were signed with this PC's debug key, not with the real key, which does not exist yet.
- **Note on A:** the screen tests need an empty test screen (`androidx.activity.ComponentActivity`) inside the app. It was added to this copy with a Gradle init script that adds `androidx.compose.ui:ui-test-manifest` to `releaseImplementation`. The app's own code was the same.
- **Wallet** was always a stand-in on this PC or inside the test. The live server was never contacted.

## T1 to T30

"A" names the test class and test. "B" was also seen by hand in run B, with messages sent to the emulator and records read at the stand-in.

| ID | Checked by | Result |
| --- | --- | --- |
| T1 | A: `CardEnricherTest.aPurchaseAndItsRefundArriveWithTheAccountAndEverythingFromTheRules` | Pass |
| T2 | A: `SyncWorkerTest.aTransferTwoDaysOldBecomesTwoRecordsAndLeavesNothingBehind` | Pass |
| T3 | A: the same test, and `ReviewScreenTest.aTransferShowsItsFeeAndAValueTypedOnTheCardStays`. B | Pass |
| T4 | A: `EditCardScreenTest.aTypedFeeStaysWhenTheAmountChanges` | Pass |
| T5 | A: `SyncWorkerTest.withoutTheFeeThereIsOneRecord` | Pass |
| T6 | A: `SyncWorkerTest.everyKindOfMessageIsRecordedWithItsOwnAmountAtTheTimeOfTheMessage` (new) | Pass |
| T7 | A: `ReviewScreenTest.acceptIsOffWithoutAnAccountAndTakesTheCardOnce`, `EditCardScreenTest.saveAndAcceptNeedsAnAccountAndAnAmount` and `anUnlinkedNumberCanBeLinkedToThePickedAccount`. B | Pass |
| T8 | A: `SyncWorkerTest.aDropAfterWalletRecordedItLeavesOneRecord`. B: one record, one search, nothing sent again | Pass |
| T9 | A: `SyncWorkerTest.afterAFailedFeeOnlyTheFeeIsSentAgain` | Pass |
| T10 | B: message sent after a force-stop, then the app opened twice: one card. A: `CatchUpWorkerTest.findsAMissedMessageOnceWithBothTimes` | Pass |
| T11 | A: `SmsParserTest.excludesMessagesThatMovedNoMoney`, `MessageIngestTest.otherSendersLeaveNoTrace`. B: both kinds of message | Pass |
| T12 | A: `CardEnricherTest.rejectingDeletesACardThatIsStillWaiting`, the new test of T6, `ReviewScreenTest.rejectAsksFirstAndCancelChangesNothing`. B | Pass |
| T13 | A: `TokenScreenTest.savesOnlyATokenThatWalletAccepts`. B: the setup still asks after a restart of the app | Pass |
| T14 | A: `CardEnricherTest.anotherCurrencyIsAcceptedOnlyWithAnAmountInTheAccounts`, `EditCardScreenTest.anotherCurrencyAsksForTheAmountInTheAccounts` | Pass |
| T15 | A: the new test of T6. B: the card only, which was then rejected | Pass |
| T16 | A: the new test of T6 for the amount, the test of T1 for the rule | Pass |
| T17 | A: the new test of T6, `CardEnricherTest.onlyAnOutgoingTransferArrivesWithAFee`. B | Pass |
| T18 | A: the same two tests. B | Pass |
| T19 | A: the new test of T6 | Pass |
| T20 | A: the new test of T6, with its rule | Pass |
| T21 | A: `CardEnricherTest.movingALinkUpdatesPendingAndNewCardsOnly` | Pass |
| T22 | A: the new test of T6 | Pass |
| T23 | A: `FeeTypesScreenTest.aNewFixedFeeForWithdrawalsIsOnForTheNextOneWithItsValue` | Pass |
| T24 | A: `ReviewScreenTest.rejectAsksFirstAndCancelChangesNothing`. B | Pass |
| T25 | A: `CatchUpWorkerTest.anEarlierDateImportsOnceAndBringsNoAnsweredCardBack`, `MessageIngestTest.deletedCardDoesNotComeBackAndLeavesOnlyHashes`. B: accepted and rejected cards stayed away after new scans | Pass |
| T26 | A: `SyncWorkerTest.aRefusedCardIsEditedThenRecordedAndDeleted`. B | Pass |
| T27 | A: `ReviewScreenTest.theReversedOrderIsKept` | Pass |
| T28 | A: `SyncWorkerTest.resendAllSendsOnlyTheFilteredAccountAndSkipsWhatNeedsTheUser` | Pass |
| T29 | A: `CardEnricherTest.acceptanceNeedsAnAccountAndThenTheLinkAppliesToTheNextCard`. B | Pass |
| T30 | A: `ReviewScreenTest.accountAndIncompleteTogetherShowOnlyWhatMatchesBothUntilCleared` | Pass |

Run B also showed: the notification 0.8 s after a message, all seven SRS messages read correctly, and a card accepted without a connection that was sent by itself after a restart of the phone.

## Update test

Builds 027 and 029 were each filled with cards (waiting, accepted or refused), a rejected card, two links, two rules, an extra fee type and a made-up token. The links, rules and fee type were written straight into the database. The release build was then installed over each one.

- Every table compared, including cards, links, rules and fee types, and the saved token were identical before and after. In the settings, only the time of the last scan and, for 027, the mark that the setup is done changed.
- After the update from 027, a card accepted before it was sent once, with the saved token.
- An APK with another key was refused by Android. That is why the first real release needs an uninstall, see [RELEASE.md](RELEASE.md).

## Still to check on your phone

Use the APK signed with your own key, after the steps in [RELEASE.md](RELEASE.md).

1. Finish the setup with your real token. If Android blocks the message permission, follow the steps on the screen.
2. Wait for the next real bank message. The card and the notification must appear within 5 seconds, with the right amount, card number and name.
3. Accept it, and find it in Wallet with the time of the message. A transfer through InstaPay must also have its fee.
4. Turn on airplane mode, accept the next card, and turn it off. The record must appear in Wallet once.
5. Force-stop the app before a message arrives, then open it. The card must appear once.

## Your real messages: not checked yet

The project has only the seven invented messages of the SRS, and no real ones. The parser reads all seven correctly.

The easiest check needs no masking: on the phone, compare each card with its "Message text". Mask a message only if it was read wrongly, or to have several checked at once:

1. Copy the messages into a text file **outside the project**.
2. Replace every digit of card, account and reference numbers with another digit, and names of people with an invented name in the same language. Change amounts too if you like, but keep their form, such as `1,250.00`.
3. Change nothing else: spaces (also double ones), line breaks, `*`, `#`, currency and dates are what the parser looks at.
4. Read the file once more for names, numbers and balances. Then give it to Claude Code with: "Run the parser on these masked messages and show me type, amount, card and name for each. Do not commit them."
5. Compare the amounts with your messages.
