# PRD: SMS to Wallet app

Dec 29, 2026 · @Adham Usama

## Summary and settled decisions

The app turns every CIB bank message into a review card and creates nothing in Wallet until you accept it. The record is dated by the SMS, and any fee becomes a separate record. A card is deleted as soon as it is recorded or its rejection is confirmed.

| Decision | Settled as |
| --- | --- |
| Bank coverage | CIB only, with 7 templates tested on real messages |
| Fees | Available on any transaction, added to the amount in the message |
| InstaPay fee | On by default for outgoing transactions, off for incoming ones |
| Fee category | `Charges, Fees`, changeable in settings |
| Card history | None: only cards that are not recorded yet are kept |
| Rejection | Always asks for confirmation |
| Installation | APK on your own phone, not Google Play |

## Goal and scope

The goal is to record a bank transaction in Wallet with one tap, without typing the amount, date or account. There is one user: the owner of the phone and the API token.

**In scope**

- Read CIB messages and extract the amount, merchant, card and time.
- Review every transaction: accept, edit then accept, or reject.
- Link several cards and bank account numbers to one Wallet account, and change the links at any time.
- Rules that add a category, labels and a description based on the merchant name.
- Fees on any transaction with an editable value, and automatic InstaPay fee calculation.

**Out of scope**

- Automatic acceptance without review.
- Banks other than CIB, an iOS version, multiple users and any intermediate server.
- Budgets and reports, which Wallet already has.
- Sending message text to any external parsing service.

## User journey and screens

The card arrives as complete as possible, so accepting it normally takes one tap.

![Diagram: Nothing is recorded until you accept it (From message to Wallet record)](images/chart-f8adc0b0c5e90e89.png)

*The text below describes the image above and may be incomplete or inexact.*

+ Bank message · From chosen senders
+ Parsing · Account, rules, fee
+ Review card (highlighted) · Edit if needed
+ Wallet record · Dated by the SMS
+ Fee record · If the fee is on
+ Card deleted
+ accept
+ Bank message → Parsing
+ Parsing → Review card
+ Review card → Card deleted: reject, then confirm
+ Card deleted ← Wallet record, Fee record: after a successful send
+ Review card → Wallet record, Fee record

A card that fails to record stays in the app until a retry succeeds or you delete it.

| Screen | Shows | Actions |
| --- | --- | --- |
| Review | Pending cards, newest first by default, with a button to reverse the order and filters by status, account, transaction type and date | Accept, edit, reject with confirmation, view the message text |
| Edit card | Amount, type, merchant, account, category, labels, description, time and fee | Save and accept, or cancel |
| Not recorded | Cards that failed, with the reason, and cards waiting for a connection, with the same filters | Retry, resend all, edit, delete with confirmation |
| Account links | Each Wallet account with the card and bank account numbers linked to it | Add, edit, move to another account, delete |
| Rules | The merchant condition and what it adds | Add, reorder, test on earlier messages |
| Settings | API token, permissions, senders, account links, rules, fee types and their categories, InstaPay markers, import start date and app lock, with a warning on each that needs action | Edit, test the connection, turn the lock on or off |

### First-time setup

1. Enter the API token and verify it, then load accounts, categories and labels.
2. Grant the message and notification permissions.
3. Pick the CIB sender from the senders found in the inbox.
4. Link the card and account numbers found in earlier messages to Wallet accounts.
5. Confirm the fee category. The default is `Charges, Fees`.
6. Choose the import start date. The default is now, so transactions you already recorded by hand are not repeated.

## Requirements

P0 is the first release. P1 and P2 are optional additions that can be dropped without affecting it.

### P0: first release

| ID | Requirement | Acceptance criterion |
| --- | --- | --- |
| R1 | Create a card from every bank transaction message | The card and a notification appear within 5 seconds of the message arriving |
| R2 | Accept, edit then accept, or reject | Nothing reaches Wallet before acceptance, and rejection only happens after a confirmation |
| R3 | Link several cards and bank account numbers to one Wallet account, and edit the links | The account is selected automatically. An unlinked number blocks acceptance until you pick an account, with an option to link the number to it |
| R4 | Rules based on the merchant name | Category, labels and description are filled in before you see the card |
| R5 | A general fee option on every card | On automatically for outgoing InstaPay transactions and available for any other. The value is editable and creates a separate record |
| R6 | The record time is the SMS time | Accepting two days later changes neither the date nor the time |
| R7 | Enter the API token inside the app | It is verified immediately and stored encrypted |
| R8 | Prevent duplicates | One message never creates the same record twice, even if the connection drops while sending |
| R9 | Work offline | Acceptance is saved locally and sent when the connection returns |
| R10 | Catch missed messages | Messages that arrived while the app was stopped appear on the next open |
| R11 | Delete the card once it is answered | It is deleted right after a successful send or a confirmed rejection. Only cards that are not recorded yet remain |

### P1: once the basics are stable

| ID | Requirement | Benefit |
| --- | --- | --- |
| R12 | Create a rule directly from a card | Saves your category edit as a rule for the same merchant |
| R13 | Accept several cards together | Faster review after a busy day |
| R14 | Accept and reject from the notification | For complete cards only. Reject opens the confirmation |
| R15 | Add a template for a message that was not understood | Supports a new message format without an app update |
| R16 | Export and import rules and links | Moves settings to a new phone, without the API token |

### P2: later

| ID | Requirement | Benefit |
| --- | --- | --- |
| R17 | Record moves between your own accounts as a transfer | Not counted as both an expense and an income |
| R18 | Record cash withdrawals as a transfer to a Cash account | A correct cash balance |

## Success measures, risks and phases

The first release succeeds if it meets these targets after two weeks of daily use:

- 95% of transaction messages are read with the correct amount, card and, where the message names one, merchant.
- Zero duplicate records and zero wrong dates.
- 80% of cards are accepted without an edit.

### Risks

| Risk | Impact | Mitigation |
| --- | --- | --- |
| CIB changes its message wording | Missing or wrong amount | A “not understood” card with the original text, and templates kept outside the code |
| Connection drops while sending | A duplicate record, because the API documents no duplicate-prevention key | Look the record up in Wallet before any resend |
| The transaction succeeds and its fee fails | Missing fee | Keep the card and resend only the missing part |
| Android stops the app in the background | Missed messages | Scan the inbox periodically and on every open |
| The periodic scan finds a message whose card was already answered | A deleted card appears again | Keep only a hash of the message for 30 days, without its text or data |
| CIB’s outgoing transfer message does not name the recipient | Merchant rules do not apply to it | Rules by transaction type, and an optional recipient field on the card |
| The Wallet Premium subscription ends | Sending stops, because the API requires Premium | A clear alert, with cards kept |

### Delivery phases

1. **Verification (done on 29 December 2026):** a test record was created through the API, kept its exact time and was found within 1 second. The results are in the SRS.
2. **Core:** receive and parse messages and show cards. Done when all sample messages are read correctly.
3. **Settings:** account links, rules and fees. Done when their SRS tests pass.
4. **Sending:** queue, duplicate prevention and error handling. Done when the dropped-connection tests pass.
5. **Trial:** two weeks of daily use, comparing Wallet with the bank statement.
