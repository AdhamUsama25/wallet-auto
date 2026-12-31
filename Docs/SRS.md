# SRS: SMS to Wallet app

Dec 29, 2026 · @Adham Usama

## System architecture

The app is native Android written in Kotlin and runs entirely on the phone, with no intermediate server. Native was chosen because the app depends on receiving messages and working in the background.

![Diagram: Everything passes through the local database before it is sent (App components and the external connection)](images/chart-15558b86bfb9e508.png)

+ On the phone
+ SmsReceiver · Messages as they arrive
+ SmsParser · Amount, merchant, card, time
+ CardEnricher · Account, rules, fee
+ CatchUpWorker · Missed messages
+ Room (highlighted) · Cards, queue and settings
+ Compose UI · Review, edit and settings
+ SyncWorker · Sends, prevents duplicates
+ Android Keystore · Protects the API token
+ Wallet REST API · The only external connection
+ SmsReceiver → SmsParser
+ CatchUpWorker → SmsParser
+ SmsParser → CardEnricher
+ CardEnricher → Room
+ Room ↔ Compose UI
+ Room ↔ SyncWorker
+ Android Keystore → SyncWorker
+ SyncWorker ↔ Wallet REST API

Proposed stack: Jetpack Compose for the interface, Room for storage, WorkManager for background work, Retrofit for networking and Hilt for dependency injection.

## Receiving and parsing messages

| ID | Requirement |
| --- | --- |
| SMS-1 | The app receives `SMS_RECEIVED` through a receiver declared in the manifest, and joins the parts of long messages before parsing. |
| SMS-2 | Only messages from the chosen senders are processed. All others are ignored and never stored. |
| SMS-3 | The app scans the inbox on open, after a phone restart and every 6 hours. Each scan starts 24 hours before the previous one to cover delays, and never earlier than the import start date. That date is when the setup started, or the start of a day the user chose, at most 30 days back, which is how long fingerprints are kept (SMS-5). After a change of date, the next scan starts at the new date. Until the setup is finished, nothing is received or scanned: the first scan finds what arrived meanwhile. |
| SMS-4 | The transaction time `occurredAt` is the time the message was sent: `getTimestampMillis()` on arrival, and `date_sent` when scanning. If it is missing or in the future, the time of receipt is used. |
| SMS-5 | Each message has a unique fingerprint: SHA-256 of the sender, sent time and normalized text. A repeated fingerprint never creates a second card. After the card is deleted, only the fingerprint is kept for 30 days, so the periodic scan does not recreate it. |
| SMS-6 | Text is normalized before parsing: remove direction marks (such as U+061C), diacritics and tatweel, convert Arabic digits to 0–9, unify the forms of alef and collapse repeated spaces. |
| SMS-7 | OTP codes, promotions, declined transactions, refund requests and negated wording such as "لم يتم خصم" are excluded. |
| SMS-8 | Templates live in a JSON file outside the code, grouped by sender, and use named groups. Adding a bank does not require changing the parser. |
| SMS-9 | A message that contains an amount but matches no template becomes a “not understood” card with its original text, to be completed by hand. |
| SMS-10 | The time written inside the text is also read. If it differs from the message time by more than 10 minutes, the card shows both, and the message time stays the default. This comparison does not apply to refunds. |
| SMS-11 | The reference number is kept when present. The same number from the same sender, for the same account and direction, never creates a second card. After the card is deleted, only a hash of the number is kept for the same period. |

### Transaction types

| Wording in the message | Type | Sign | Fee option | Template |
| --- | --- | --- | --- | --- |
| تم تنفيذ تحويل لحظي … من حسابك | Outgoing InstaPay transfer | Negative | On | `CIB_IPN_OUT` |
| تم تنفيذ تحويل لحظي … إلى حسابك | Incoming InstaPay transfer | Positive | Off | `CIB_IPN_IN` |
| Your credit card … was charged for | Credit card purchase | Negative | Off | `CIB_CC_PURCHASE` |
| The transaction on your credit card … has been refunded | Credit card refund | Positive | Off | `CIB_CC_REFUND` |
| تم خصم مبلغ … من بطاقة الخصم المباشر … عند | Debit card purchase | Negative | Off | `CIB_DEBIT_PURCHASE` |
| تم إضافة المعاملة من … إلى بطاقتك | Debit card refund | Positive | Off | `CIB_DEBIT_REFUND` |
| تم سحب مبلغ … من بطاقة الخصم المباشر | Cash withdrawal | Negative | Off | `CIB_ATM` |

[Another open-source parser](https://github.com/sarim2000/pennywiseai-tracker/pull/1524) lists two more CIB formats: instant purchases, and account debits that name the recipient. They have no template here because no real sample was available, so they fall under SMS-9.

CIB messages do not contain the word InstaPay. The phrase "تحويل لحظي" is the marker, together with `InstaPay`, `IPN` and "إنستاباي". The list is editable in settings. A template already says which CIB messages are InstaPay transfers, so the markers are for the “not understood” cards (SMS-9): one whose message has a marker says that it may be an InstaPay transfer. The user chooses whether the money went out or came in, because the marker does not tell.

### CIB templates

The templates run on the normalized text (SMS-6). They read seven real CIB messages correctly, and each message matched exactly one template.

```json
{
  "CIB_IPN_OUT": "(?<!\\p{L})تم تنفيذ تحويل لحظي بمبلغ (?<amount>[\\d,]+(?:\\.\\d{1,2})?) (?<currency>جم|[A-Z]{3}) من حسابك المنتهي ب ?\\*+(?<last4>\\d{4}) برقم مرجعي (?<ref>\\w+) بتاريخ (?<date>\\d{2}-\\d{2}-\\d{4}) (?<time>\\d{2}:\\d{2})",
  "CIB_IPN_IN": "(?<!\\p{L})تم تنفيذ تحويل لحظي بمبلغ (?<amount>[\\d,]+(?:\\.\\d{1,2})?) (?<currency>جم|[A-Z]{3}) الى حسابك المنتهي ب ?\\*+(?<last4>\\d{4}) من (?<merchant>.+?) برقم مرجعي (?<ref>\\w+) بتاريخ (?<date>\\d{2}-\\d{2}-\\d{4}) (?<time>\\d{2}:\\d{2})",
  "CIB_CC_PURCHASE": "credit card ending with ?#(?<last4>\\d{4}) was charged for (?<currency>[A-Z]{3}) (?<amount>[\\d,]+(?:\\.\\d{1,2})?) at (?<merchant>.+?) on (?<date>\\d{2}/\\d{2}/\\d{2}) at (?<time>\\d{2}:\\d{2})",
  "CIB_CC_REFUND": "transaction on your credit card ?#(?<last4>\\d{4}) from (?<merchant>.+?) with (?<currency>[A-Z]{3}) (?<amount>[\\d,]+(?:\\.\\d{1,2})?) on (?<date>\\d{2}/\\d{2}/\\d{2}) at (?<time>\\d{2}:\\d{2}) has been refunded",
  "CIB_DEBIT_PURCHASE": "(?<!\\p{L})تم خصم مبلغ (?<currency>[A-Z]{3}) (?<amount>[\\d,]+(?:\\.\\d{1,2})?) من بطاقة الخصم المباشر المنتهية ب ?\\*+(?<last4>\\d{4}) عند (?<merchant>.+?) في (?<date>\\d{2}/\\d{2}/\\d{2}) (?<time>\\d{2}:\\d{2})",
  "CIB_DEBIT_REFUND": "(?<!\\p{L})تم اضافة المعاملة من (?<merchant>.+?) بقيمة (?<amount>[\\d,]+(?:\\.\\d{1,2})?) (?<currency>[A-Z]{3}) الى بطاقتك المنتهية ب ?\\*+(?<last4>\\d{4})",
  "CIB_ATM": "(?<!\\p{L})تم سحب مبلغ (?<currency>[A-Z]{3}) (?<amount>[\\d,]+(?:\\.\\d{1,2})?) من بطاقة الخصم المباشر المنتهية ب ?\\*+(?<last4>\\d{4}) من (?<merchant>.+?) في (?<date>\\d{2}/\\d{2}/\\d{2}) (?<time>\\d{2}:\\d{2})"
}
```

- **Currency:** "جم" is converted to `EGP`.
- **Recipient:** the outgoing transfer message names nobody, so `merchant` stays empty and the card offers an optional field.
- **Names:** a name may arrive cut short, so “starts with” or “contains” suits rules better than “equals”.
- **Payment gateways:** a gateway name such as `PAYMOBS` may come before the merchant name. Write the rule on the merchant name itself.
- **Balance and available limit:** never read as the transaction amount.
- **Refunds:** the credit card message gives the original purchase time and the debit card message gives no time. A refund is recorded at the message time as a positive amount, and the same merchant rules apply.

### Test messages

These messages follow the real format with fictional data. Use them as the starting parser test file.

```text
CIB_IPN_OUT
يرجى العلم انه تم تنفيذ تحويل لحظي بمبلغ 1250.00 جم من حسابك المنتهي بـ ********1111 برقم مرجعي a1b2c3d4 بتاريخ 28-12-2026 14:05 للمزيد، برجاء الاتصال بـ 19666

CIB_IPN_IN
يرجى العلم انه تم تنفيذ تحويل لحظي بمبلغ 3000.00 جم إلى حسابك المنتهي بـ ********1111 من TEST SENDER NAME برقم مرجعي e5f6a7b8 بتاريخ 27-12-2026 10:15 للمزيد، برجاء الاتصال بـ 19666

CIB_CC_PURCHASE
Your credit card ending with#2222 was charged for EGP 199.00 at PAYMOBS Sample Store on 26/12/26  at 21:30. Card available limit is EGP  10000.00. For more details, please visit https://cib.eg/mb

CIB_CC_REFUND
The transaction on your credit card#2222  from SAMPLE CAFE  with EGP 80.00 on 20/11/26  at 20:49 has been refunded. Please try again. Thank you

CIB_DEBIT_PURCHASE
تم خصم مبلغ  EGP 60.00 من بطاقة الخصم المباشر المنتهية بـ **3333 عند SAMPLE GROCERY في 18/12/26 18:34 ، الرصيد المتاح 500.00 EGP

CIB_DEBIT_REFUND
تم اضافة المعاملة من Sample Rides بقيمة 15.00 EGP إلى بطاقتك المنتهية بـ **3333 . الرصيد المتاح EGP 515.00

CIB_ATM
تم سحب مبلغ  EGP 1000.00  من بطاقة الخصم المباشر المنتهية بـ **3333 من SAMPLE ATM CAIRO في 27/12/26 23:53 ، الرصيد المتاح EGP 400.00
```

## Account links and rules

### Linking numbers to accounts

| ID | Requirement |
| --- | --- |
| MAP-1 | One Wallet account accepts any number of cards and bank account numbers. Each link has a type (debit card, credit card or account number), its last digits, an optional name and an optional sender. |
| MAP-2 | Matching order: sender with digits, then digits alone, then the sender’s default account. |
| MAP-3 | If the digits match more than one account, none is selected and the user is asked to choose. |
| MAP-4 | Without an account, the accept button stays disabled. If the number is not linked and the user picks an account, a “Link this number to this account” option appears below it, off by default. When it is on, the link is saved on acceptance and applies as in MAP-8. |
| MAP-5 | The account list comes from `GET /v1/api/accounts`, without archived accounts. |
| MAP-6 | If the message currency differs from the account currency, the user is asked for the amount in the account currency, and the original amount is kept in the description. The API rejects a currency that differs from the account’s. |
| MAP-7 | The user can add, edit, move or delete any link at any time. The same number from the same sender cannot be linked to two accounts. |
| MAP-8 | A changed link applies to new cards, and to pending cards whose account was not edited by hand. It never changes what was already sent to Wallet. |

### Rules engine

| ID | Requirement |
| --- | --- |
| RULE-1 | A rule’s condition is on the merchant name: equals, contains, starts with or regex. Text is normalized first, and letter case is ignored. The transaction type can also be a condition, alone or with the name. A regex runs on RE2/J, because nothing can stop Android’s own engine once a bad pattern runs away. Lookaround and backreferences are therefore not supported. |
| RULE-2 | A rule adds one or more of: category, labels and description. |
| RULE-3 | The description accepts `{merchant}`, `{amount}`, `{last4}` and `{ref}`. An empty variable is removed from the text. |
| RULE-4 | Rules run in the user’s order. The first rule that sets the category or description wins, while labels are collected from all matching rules. |
| RULE-5 | A manual edit is never replaced by a rule. Changing a rule recalculates pending cards only, and only the fields the user did not edit. |
| RULE-6 | The rule screen shows its effect on the last 50 messages before saving. They are read directly from the phone’s inbox and not stored. |
| RULE-7 | If a category or label is deleted from Wallet, the rule is marked with a warning and the missing part is skipped. |

**Example:** the condition “contains carrefour” adds the category Groceries, the label Home and the description “Shopping at {merchant}”.

## Fees

A fee can be added to any transaction and is always a separate record. The app starts with two fee types, and the user can add others, such as cash withdrawal or foreign currency fees.

### Built-in fee types

| Type | Calculation | Turned on automatically for | Category |
| --- | --- | --- | --- |
| InstaPay | 0.1%, from EGP 0.50 to EGP 20 | Outgoing InstaPay transactions | Charges, Fees |
| Other fee | A value the user types | Nothing | Charges, Fees |

### InstaPay fee calculation

The fee is 0.1% of the transfer amount, with a minimum of EGP 0.50 and a maximum of EGP 20, and [the sender pays it](https://www.banker.news/170410) (as of 24 December 2026). The amount in the CIB message does not include it. All three values are editable in settings.

```latex
fee = \min\left(20,\ \max\left(0.50,\ \mathrm{round}(0.001 \times amount,\ 2)\right)\right)
```

| Transfer amount (EGP) | Fee (EGP) |
| --- | --- |
| 100 | 0.50 |
| 1,250 | 1.25 |
| 20,000 | 20.00 |
| 70,000 | 20.00 |

### Fee requirements

| ID | Requirement |
| --- | --- |
| FEE-1 | An “Add fee” option appears on every card, whatever the transaction type. Once it is on, the user picks a fee type or types the value directly. |
| FEE-2 | The value is editable from the card and the edit screen, and must be greater than zero. |
| FEE-3 | Changing the transaction amount recalculates percentage fees, unless the user edited the fee by hand. |
| FEE-4 | Acceptance creates a second record with a negative amount, on the same account and at the same message time. |
| FEE-5 | The fee record uses the category and labels of its fee type, not those of the transaction. The default category is `Charges, Fees`: the app finds it by name during setup and stores its ID. If it is not found, the user is asked to choose one. |
| FEE-6 | `counterParty` is the fee type name, such as `InstaPay`. The description is the fee type name followed by “fee” and the reference number, or the merchant name if there is no reference. |
| FEE-7 | When the bank sends a separate fee message, the app looks in Wallet for a fee of the same value in the last 10 minutes. If it finds one, the card shows an “Already recorded” warning. Accepted fees that are not in Wallet yet count too. The search runs in the background and sends only the account and the times: the app compares the value itself. An edit of the account, amount or time starts a new search. |
| FEE-8 | The user can add, edit and disable fee types in settings. Each has a name, a calculation (percentage with minimum and maximum, fixed amount, or manual), a category, labels and the transaction types that turn it on automatically. |
| FEE-9 | Each card has one fee in the first release. If several fee types match, the first in the user’s order is used. |

## Review card and its states

Each card has one state stored in the database, so an acceptance is never lost if the app closes.

![Diagram: A card is deleted once it is sent or its rejection is confirmed (Card states until deletion)](images/chart-c339583ca38b8c05.png)

+ PENDING (highlighted) · Awaiting review
+ QUEUED · Awaiting network
+ SENDING · In progress
+ DELETED · After success
+ DELETED · After confirming
+ FAILED · Kept until handled
+ VERIFYING · Lookup after drop
+ PARTIAL · Sends missing part
+ PENDING → QUEUED: accept
+ QUEUED → SENDING
+ SENDING → DELETED · After success: sent
+ PENDING → DELETED · After confirming: reject
+ FAILED → QUEUED: retry
+ SENDING ↔ VERIFYING
+ SENDING → FAILED
+ SENDING ↔ PARTIAL
+ FAILED → PENDING

| ID | Requirement |
| --- | --- |
| CARD-1 | The card shows the amount, type, merchant, account, category, labels, description, message time and fee option. |
| CARD-2 | Acceptance requires an amount, an account and a time. A missing category shows a warning but does not block, and Wallet files the expense under “Unknown expense”. |
| CARD-3 | Accepting saves a fixed copy of the data in the queue. Repeated taps do not create a second copy. |
| CARD-4 | The default time is the message time. It is clearly visible and changes only if the user edits it. |
| CARD-5 | Reject opens a confirmation showing the amount and merchant. After confirming, the card is deleted immediately and cannot be restored. |
| CARD-6 | The original message text can be opened from the card and from the edit screen. |
| CARD-7 | The notification shows the amount and merchant, and hides the details on the lock screen. |
| CARD-8 | Once Wallet confirms the transaction and its fee, the card, message text, fee and queue items are deleted immediately in one database transaction. |
| CARD-9 | A card that failed to record stays with its reason. Available actions: retry, edit then retry, or delete with confirmation. |
| CARD-10 | An accepted card stays until sending is complete, whether it is waiting for a connection or its transaction succeeded and its fee failed. A retry sends only the missing part. |
| CARD-11 | Review cards are sorted by message time, newest first. The order can be reversed, and the app remembers the last choice. |
| CARD-12 | The Review and Not recorded screens have filters that can be combined: status, account, transaction type and date range. Review statuses are ready to accept and incomplete. Not recorded statuses are failed, waiting and partial. |
| CARD-13 | “Resend all” shows the number of cards and sends those matching the current filters one after another, following API-2. It skips cards that need an edit, then shows how many succeeded and how many remain. |

## Wallet API integration

The integration targets version 2.3.0 at the base URL `https://rest.budgetbakers.com/wallet`. Every request carries `Authorization: Bearer <token>`, and the API requires a Premium subscription.

| Request | Use |
| --- | --- |
| `GET /v1/api/accounts` | Verify the token and list accounts |
| `GET /v1/api/categories` | List categories |
| `GET /v1/api/labels` | List labels |
| `POST /v1/api/records` | Create the transaction and its fee, up to 50 records per request |
| `GET /v1/api/records` | Look a record up before resending, and look for a fee that is recorded already (FEE-7) |

### Record data

| API field | Source on the card | Constraint |
| --- | --- | --- |
| `accountId` | Linked account | Required |
| `amount.value` | Signed amount | Required. Negative for expenses, positive for income, never zero |
| `recordDate` | `occurredAt` in ISO 8601, UTC | Required. At most 24 hours in the future |
| `counterParty` | Merchant or recipient | 255 characters |
| `note` | Description | 255 characters |
| `categoryId` | Category | Optional |
| `labelIds` | Labels | Optional |

Example: an InstaPay transfer of EGP 1,250 whose message was sent at 14:05 Cairo time.

```json
[
  {
    "accountId": "<account-id>",
    "amount": { "value": -1250.00 },
    "note": "InstaPay transfer · ref a1b2c3d4",
    "categoryId": "<category-id>",
    "recordDate": "2026-12-28T12:05:00Z"
  },
  {
    "accountId": "<account-id>",
    "amount": { "value": -1.25 },
    "counterParty": "InstaPay",
    "note": "InstaPay fee · ref a1b2c3d4",
    "categoryId": "<fee-category-id>",
    "recordDate": "2026-12-28T12:05:00Z"
  }
]
```

### Sending rules

| ID | Requirement |
| --- | --- |
| API-1 | The transaction and its fee are sent in one request. The request is not atomic, so each item’s result is stored by `inputIndex` with its `id`. |
| API-2 | The API documents no duplicate-prevention key. After any drop or unclear error, the app waits 5 seconds, then searches by the reference number in the description, if there is one, and by account, time, amount and `source=rest`. If something is not found, it searches once more after 10 seconds, then sends only what is missing. |
| API-3 | If `X-Sync-In-Progress` is `true` during the search, the decision is postponed and nothing is resent. |
| API-4 | Requests run one at a time. The limit is 300 requests per hour. |
| API-5 | Accounts, categories and labels refresh once a day or on pull-to-refresh, reading every page through `nextOffset`. |

### Errors

| Response | App behavior |
| --- | --- |
| 200 | Delete the card immediately (CARD-8) |
| 207 | Store what succeeded, then handle each failed item by its `errorType`: `client_error` like a 400, anything else like a 500 |
| 400 | Show the error on the card for editing, with no automatic retry |
| 400 with `limit_exceeded` | Pause the queue: the account has reached 60,000 records. No card is marked as failed |
| 401 | Pause the queue and ask for a new token |
| 403 | Pause the queue: the subscription is inactive or the token is not a Wallet token |
| 409 | Wait for `retry_after_minutes`, because the first sync is not finished |
| 429 | Wait for `Retry-After` |
| 500 or a dropped connection | Search first (API-2), then retry with increasing delays |

- **Pause:** ends only when a new token is saved or the connection test succeeds. While it lasts nothing is sent or searched, and the app shows one banner and one notification.
- **Wait:** applies to new records and searches, and survives a restart. Without a usable value it is 5 minutes, and it is never more than 6 hours.
- **Part of a card failed:** the card is PARTIAL if a part of it is in Wallet, otherwise FAILED. It is not sent again without the user.

### Behavior confirmed by a live test

One test expense was created on 29 December 2026, dated the day before.

- **Missing category:** Wallet assigned “Unknown expense”, from the `unknown_records` group.
- **Search delay:** the new record was found within 1 second, using `accountId`, `source=rest`, `note=contains.` and `recordDate=gte.` together.
- **Record time:** the API returned the exact `recordDate` that was sent.

## Local data model

The Room database is the source of truth inside the app. Amounts are stored as whole piasters, and `Double` is never used in a money calculation.

| Table | Main fields | Constraints |
| --- | --- | --- |
| `sms_message` | id, sender, body, sentAt, receivedAt, fingerprint, refHash | `fingerprint` and `refHash` are unique. Deleted with its card |
| `processed_fingerprint` | hash, processedAt | Holds no message data. Deleted after 30 days, once the next scan cannot reach the message |
| `review_card` | id, smsId, type, amountMinor, currency, merchant, last4, refNumber, bodyTime, accountId, categoryId, labelIds, note, occurredAt, status, editedFields, linkNumber | One card per message |
| `card_fee` | cardId, feeTypeId, enabled, amountMinor, isManual | At most one row per card. No row means no fee |
| `fee_message` | cardId, amountMinor, currency, searchedFor, found | FEE-7. Only for a message about a fee. `found` counts only while `searchedFor` still fits the card |
| `fee_type` | id, name, method, rate, fixedMinor, minMinor, maxMinor, autoForTypes, categoryId, labelIds, order, enabled | `method` is percentage, fixed or manual. An empty `categoryId` means the user still has to choose one |
| `outbox_item` | id, cardId, kind, payload, status, walletRecordId, attempts, lastError | Unique on cardId and kind (`MAIN` or `FEE`) |
| `account_mapping` | id, sender, kind, digits, label, accountId | Unique on sender and digits |
| `rule` | id, order, operator, pattern, transactionType, categoryId, labelIds, noteTemplate, enabled | `order` is unique |
| `sender` | address, bankName, defaultAccountId, enabled | `address` is unique |
| `wallet_cache` | Local copy of accounts, categories and labels | Refreshed from the API |

`editedFields` records which fields the user edited by hand. RULE-5 and MAP-8 rely on it. FEE-3 relies on `isManual` in `card_fee`. `FEE` in `editedFields` keeps a fee type picked by hand, whose value still follows the amount until the user types one. `linkNumber` keeps the choice of MAP-4 until acceptance.

## Permissions, security and quality

| Permission | Reason |
| --- | --- |
| `RECEIVE_SMS` | Catch a message as it arrives |
| `READ_SMS` | Scan for missed messages |
| `POST_NOTIFICATIONS` | Notify about a new card |
| `RECEIVE_BOOT_COMPLETED` | Scan after a restart |
| `INTERNET` | Reach the Wallet API |
| `USE_BIOMETRIC` | Unlock the app (NFR-5) |

Installing from an APK may block the message permission. The setup screen shows the steps: app info, then the three-dot menu, then [Allow restricted settings](https://support.google.com/android/answer/12623953?hl=en).

The app targets API 36. Targeting API 37 [delays OTP messages by three hours](https://developer.android.com/about/versions/17/behavior-changes-17?hl=en), and the system could mistake a bank message for an OTP. If that happens, the periodic scan (SMS-3) picks the message up after the delay.

Publishing on Google Play remains possible later: budget apps are [among the exceptions](https://support.google.com/googleplay/android-developer/answer/10208820?hl=en), but need a declaration form and approval.

### Non-functional requirements

| ID | Requirement |
| --- | --- |
| NFR-1 | The API token is encrypted with AES-GCM, using a key held in the Android Keystore. It is never shown in full after saving. |
| NFR-2 | The token and message text never appear in logs, backups or the export file. |
| NFR-3 | The only external connection is `rest.budgetbakers.com` over HTTPS. The original message text never leaves the phone. |
| NFR-4 | The app keeps no history of recorded or rejected cards, nor their message text. Only fingerprints remain, for 30 days. After each deleted card the database file is rewritten, so that no copy of the text stays in its unused space. |
| NFR-5 | An optional biometric lock when the app opens, off by default, with the phone’s screen lock as a fallback. The app locks each time it leaves the screen, and turning the lock on or off needs an unlock too. While it is on, the content is hidden in the recent apps view and screenshots are blocked. Without a screen lock on the phone there is nothing to ask for: the option cannot be turned on, and if the screen lock was removed later, the app opens and the settings say so. Receiving, scanning, sending and notifications (CARD-7) do not change. |
| NFR-6 | A message is parsed within 500 milliseconds, and the review screen opens within 2 seconds with 1,000 cards. |
| NFR-7 | No card or acceptance is lost when the app closes or the phone restarts. |
| NFR-8 | The interface is available in Arabic (RTL) and English. It follows the phone’s language, and from Android 13 the phone’s settings can give the app its own. Times use the phone’s time zone, also when it changes while the app is open. Amounts, digits and names keep their order in mixed text. The marks for that exist on the screen only, never in saved, sent or copied data. |
| NFR-9 | Supports Android 8 (API 26) and later. |

## Acceptance tests

| ID | Scenario | Expected result | Covers |
| --- | --- | --- | --- |
| T1 | Purchase with a linked card, at a merchant that has a rule | Card with account, category, labels and description | R1, R3, R4 |
| T2 | Accept a two-day-old message | The Wallet record has the message time | R6 |
| T3 | Outgoing InstaPay transfer of 1,250 | The fee is on at 1.25, and acceptance creates two records | R5 |
| T4 | Change the fee to 2.00, then change the amount | The fee stays 2.00 | R5 |
| T5 | Turn the fee off, then accept | One record only | R5 |
| T6 | Incoming InstaPay transfer | Positive amount, fee off | R5 |
| T7 | Unlinked card number | Acceptance is disabled until an account is chosen, then the link option appears | R3 |
| T8 | Connection drops after the request reaches the server | One record once the connection returns | R8, R9 |
| T9 | 207 response where the fee failed | Only the fee is resent | R5, R8 |
| T10 | A message arrives while the app is force-stopped | The card appears on open, once | R8, R10 |
| T11 | An OTP message, or one saying "لم يتم خصم" | No card is created | R1 |
| T12 | Reject a card and confirm | The card and its text are deleted, and nothing reaches Wallet | R2, R11 |
| T13 | Wrong API token | A clear error, and the token is not saved | R7 |
| T14 | A USD purchase on an EGP account | The EGP amount is requested, and the original goes in the description | R3 |
| T15 | Outgoing CIB transfer of 20 with no recipient name | Amount -20.00, fee 0.50 and the reference in the description. Acceptance works without a name | R1, R5 |
| T16 | CIB credit card purchase through a payment gateway | The purchase amount is read, not the available limit, and a “contains” rule matches the merchant | R1, R4 |
| T17 | CIB cash withdrawal with extra spaces in the text | The withdrawal amount is read, not the balance, and the fee is off | R1, R5 |
| T18 | CIB debit card purchase | Negative amount, merchant name, fee off | R1, R5 |
| T19 | Credit card refund for a month-old purchase | Positive amount at the refund message time, not the purchase time | R1, R6 |
| T20 | Debit card refund with no time in the text | Positive amount at the message time, and the merchant rule applies | R1, R4, R6 |
| T21 | Link a card and an account number to one Wallet account, then move the card to another | Pending and new cards change, and sent records do not | R3 |
| T22 | Cash withdrawal with “Other fee” set to 5.00 | Two records: the withdrawal, and a 5.00 fee under Charges, Fees | R5 |
| T23 | Add a fixed fee type that turns on for cash withdrawals | The next withdrawal card has the fee on with its value | R5 |
| T24 | Tap reject, then cancel the confirmation | The card stays as it was | R2 |
| T25 | A successful acceptance or confirmed rejection, then an inbox scan | The card does not come back | R8, R11 |
| T26 | Recording fails with a 400, then an edit and a successful retry | The card stays with its reason, then is deleted after success | R11 |
| T27 | Reverse the card order, then reopen the app | Oldest first is kept | R2 |
| T28 | Filter by one account, then “Resend all” | Only that account’s cards are sent, without duplicates, and the successful ones are deleted | R8, R11 |
| T29 | Unlinked number, account chosen with the link option on | The next card with the same number has its account set | R3 |
| T30 | Filter Review by one account and the incomplete status | Only cards matching both appear, and all return when the filters are cleared | R2 |

The parser also runs against the test messages above, and against your real messages after masking personal data, with every template change.

## Sources

Checked on 28–29 December 2026.

- [Wallet API reference](https://rest.budgetbakers.com/wallet/reference) and [Swagger](https://rest.budgetbakers.com/wallet/openapi/ui): requests, fields, limits and errors.
- [Banker News on InstaPay fees](https://www.banker.news/170410): rate, limits and who pays.
- [PennyWise PR 1524](https://github.com/sarim2000/pennywiseai-tracker/pull/1524): additional CIB message formats.
- [Android 17 OTP message protection](https://developer.android.com/about/versions/17/behavior-changes-17?hl=en).
- [Android restricted settings](https://support.google.com/android/answer/12623953?hl=en).
- [Google Play SMS permission policy](https://support.google.com/googleplay/android-developer/answer/10208820?hl=en).
