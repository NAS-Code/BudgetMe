# Roadmap

**Name: Whatfor** (chosen 2026-12-16, was BudgetMe). Before other people install it: trademark search; get the domain; rename
the Google sign-in screen and the Plaid dashboard app; decide the public app id (can't change after the Play listing).
The exact name is taken on the iOS App Store by a small Lifestyle app, so the listing needs a suffix ("Whatfor: Budget").
**Logo:** `brand/` (2026-12-16). Include it in the trademark search.

## Done
- [x] Market check: no existing app does intent-based, real-time, one-tap categorization with custom categories
- [x] Architecture: bank push alerts for real time, a bank sync (Plaid) for reconciliation
- [x] Extracted 5 years of labeled history from the Excel tracker (`scripts/extract_history.py`)
- [x] Category schema and Nick's category descriptions (`config/categories.json`)
- [x] Fun week rule defined, implemented, and verified against history
- [x] Reference prediction engine and back-test (78.5% first button, 99.3% in 3 buttons)
- [x] LLM tier prompt and back-test script (`engine/llm_tier.py`)
- [x] Android MVP (`app/`): Kotlin port of the engine, golden-tested against the Python back-test (all 540
      predictions identical, 4,383 Fun-week dates identical); Room DB with history import; notification
      listener + provisional parser that logs every bank alert raw; 3-button notifications with Fun week split;
      auto-file >= 0.95 with Undo (reverses learning); Inbox, Month (Fun by weekend), Categories (add, edit,
      rename, archive, merge), Settings (notification access, import, threshold, captured alerts)

## Next
1. **Other users (in progress):** setup screen (starter or weekend-budgeter categories, light/strict mode,
   bank apps), light mode, and the LLM tier in the app with the user's own API key are built. Still needed:
   real alert samples for the untested bank apps, a small backend so users don't bring API keys, and a
   Play Store listing (notification-listener review).
1a. **Guided budget setup for new users** (requested 2026-11-03, built 2026-11-04: Guide.kt + config/guided_setup.json). Building a budget and picking
   categories is the hard part for new users, so setup becomes a walkthrough that ends in a personalized budget:
   1. *Income*: work out expected average monthly income (pay schedule and amounts, irregular income averaged).
   2. *Spending*: questions about how they spend (eating out vs. cooking, commuting, weekends, hobbies, shopping,
      subscriptions) that pick the categories to use, with intent-based descriptions written from the answers.
   3. *Goals*: savings, debt payoff, a purchase or trip, an emergency fund: amounts and timeframes.
   4. *Allocate*: suggest a budget per category from income, fixed bills and goals; the user adjusts before saving.
   Output: `Category` rows (the same data `config/categories.json` holds), income and Monthly bill lines,
   and goals. Fits the existing setup screen (Ui.kt `SetupScreen`), which today only offers two category sets.
1b. **LLM back-test** (`python engine/llm_tier.py --backtest [--model M --effort E]`, key in the gitignored `.env`).
   Unknown merchants, first button / top 3: keywords 47.9% / 98.3%; Haiku 4.5 59.8% / 98.3%; **Claude Haiku 5.5 at low
   effort 64.1% / 100%** (2026-11-17, about a tenth of Haiku 4.5's price; better on groceries and miscellaneous, a bit
   worse on Fun at cafes and bars, where the category depends on the occasion). Confident guesses (>= 0.80) wrong: 20%
   on 4.5, 8% on 5.5. Claude's guesses still never auto-file.
2. **Collect alert samples.** Nick turns on push alerts (lowest threshold) in the Chase, Wells Fargo,
   and Venmo apps. With the app installed and notification access on, every alert is logged in
   Settings > Captured alerts ("Copy all"). Replace the guessed wordings in `AlertParseTest` with the real
   ones and tighten `parseAlert()` into one parser per bank.
3. **Android MVP follow-ups**: split transactions; income and fixed bills in the Month view (they come with
   steps 5-6); on-device check of the notification flow with real alerts.
4. **LLM integration**: through the backend since 2026-11-17 (`backend/categorize.js`): the server holds the Anthropic
   key, builds the prompt from structured data the phone sends (categories, example merchants, the purchase; a free-form
   prompt is refused), calls Claude Haiku 5.5 at low effort with a JSON output format, and caps each user at 200 calls a
   day (`LLM_DAILY_LIMIT`). Nothing is stored or logged. Users no longer bring an API key.
5. **Bank sync (Plaid)**: built and working against Plaid's test banks (see "Bank sync" below). Next: real Chase and
   Wells Fargo once Plaid approves the Trial; refunds and deposits from the feed.
   **Push (built 2026-12-15):** Plaid webhook -> `backend/push.js` (Plaid's signature checked) -> Firebase data message
   "sync now" -> the app syncs at once (`Push.kt`). No financial data in the push; the 15-minute sync stays as the safety net.
6. **Fixed bill matching** before prediction.
7. **Side-by-side month**: run the app alongside the spreadsheet for one month, compare totals, then
   retire the spreadsheet as the source of truth (the sheet sync stays; Nick likes the sheet).

## Spreadsheet sync (built)
Two-way sync with a Google Sheets copy of the tracker (`Sheets.kt`). Needs a Google Cloud OAuth client (Android,
package `com.budgetme` + signing SHA-1) with the Sheets API enabled. For other users: app-created sheets in a
simple layout with the `drive.file` scope, which avoids Google's verification review.

## Bank balance (built)
Income and Monthly lines (estimate vs actual), synced with the sheet's sections; card charges are "on card" until a
recorded card payment marks them paid (sheet: Credit Card column -> WellsFargo column, in the month they were charged);
the Month tab shows the Wells Fargo balance exactly as the tracker's M14 computes it (verified: the app's September
balance equals the sheet's carry-over into October), plus "Check against bank".
Next: fill income and bill actuals from Wells Fargo deposit / bill-pay alerts once real samples are captured.

## Bank sync (built, test banks)
Plaid, through our Cloudflare Worker (`backend/`): it holds Plaid's secret and each user's Plaid access tokens
(AES-GCM, key in a Worker secret), signs users in with a Google access token (tokeninfo: `sub`, and `azp` must be the
app's client id), and never stores transactions. The phone keeps the `/transactions/sync` cursors and applies the
changes (`BankSync.kt`): every 15 min (Android's minimum) and, after a bank alert, a `/transactions/refresh` then a sync
5 min later (at most every 10 min). Matching (`planFeed`): settle tips and amount-less Wells Fargo alerts, relink
pending -> posted by Plaid's `pending_transaction_id`, add charges with no alert dated from the day before connecting;
skip money in, transfers and card payments. Setup and deploy: `backend/wrangler.toml`; local secrets in the gitignored
`backend/.dev.vars`; Plaid dashboard needs `com.budgetme` under Allowed Android package names.

Why Plaid (Nov 2026 comparison): Teller withdrew its API (mid-2026); SimpleFIN needs every user to buy their own account
and refreshes daily; Quiltt starts at $100/mo with no documented refresh speed (it can wrap our Plaid keys later); MX,
Finicity, Akoya, Yodlee are sales-led. Truly instant bank-side data only comes from card networks (Mastercard Transaction
Notifications, Visa Offers Platform), by agreement: worth pursuing once Whatfor is a business.

## iPhone version (planned, not started)
iOS doesn't let apps read other apps' notifications or texts, so the Android capture path can't be ported. Three
sources instead, merged by the same matching as the bank sync (one purchase seen twice becomes one entry):

| Source | Speed | Covers |
|---|---|---|
| Bank text alerts -> Shortcuts "Message" automation -> app's "Log bank alert" App Intent | seconds | every card purchase |
| Wallet "Transaction" automation (merchant, amount, card) | instant | Apple Pay taps only |
| Plaid via the backend: refresh after each text/Wallet capture, webhooks pushed to the phone | ~1-8 min after a refresh (Test 1) | everything, the backstop |

- **Test 1 result (Nov 6-14, 2026; `Probe.kt` on Android, the bank alert as the clock):** after a Plaid
  `/transactions/refresh`, **20 of 20** alert purchases (12 Chase card, 8 Wells Fargo debit) were in Plaid within
  **1-8 minutes**; 18 were already there at the first check (~1 min after the alert), all as pending. Posting took
  about 1-2.5 days (median 36 h Chase, 50 h Wells Fargo). So a text or Wallet capture -> refresh -> full details in a
  few minutes works; Plaid's own schedule (1-4 checks a day) would not. Plaid's limits aren't the constraint
  (refresh: 2/min, 120/h per bank connection). Still open: how often banks tolerate checks with no capture behind them
  (Test 2, running since 2026-12-15, `backend/test2.js`: backend-scheduled refreshes, a day each at 30 -> 15 -> 10
  min, then a week at 5; a bank stops at its first error), and the production
  price per refresh, which will likely set the cadence for many users. (Deposits don't match by design; the probe
  should skip them.)
- **Test first, no code:** on an iPhone, make a Message automation (sender = Chase's alert number, Run Immediately)
  whose action is Show Notification with Shortcut Input. If the notification shows the alert text, the text path
  works. Not confirmed in Apple's docs; locked-phone behavior is also unconfirmed. If it fails, Wallet + Plaid.
- **Needs:** the same backend (webhooks and Firebase push are built; Firebase reaches iPhones through APNs once an Apple
  key is added; iOS throttles silent pushes, so send a visible "which category?" one; the
  phone can't poll, since iOS decides when background refresh runs), a Mac with Xcode, Apple Developer account ($99/yr).
- **Port:** engine, alert parsers (bank texts are usually worded like the push alerts), sheet sync and LLM tier.
  Consider Kotlin Multiplatform to share them instead of rewriting in Swift; SwiftUI screens either way.
- **Rejected:** Teller (API withdrawn mid-2026), storing bank logins to scrape (MFA breaks it, banks block it, can
  void fraud protection), FinanceKit (Apple Card/Cash/Savings only).
- Android: bank push alerts in real time + the Plaid bank sync.

## Later
- Alias learning improvements (processor prefix stripping, store numbers)
- Splitting multi-item purchases using order emails (Amazon, Target)
- Per-category weekly budgets for other users
- Export to Excel or Google Sheets
