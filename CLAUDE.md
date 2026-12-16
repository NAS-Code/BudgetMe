# Whatfor (budget-categorizer): context for Claude Code

The app is called **Whatfor** (one word, "$14 at CVS. What for?"; BudgetMe until 2026-12-16). Internal names keep the old
one on purpose: app id `com.budgetme` (changing it would cut the installed app off from its data, backup, Google sign-in
and push), the backend's address, the Firebase project, log tags and the GitHub repo.

Personal Android app for Nick (NYC) that catches every purchase as it happens and asks him to
categorize it with one tap from the notification. It replaces a manual Excel tracker he has kept
since May 2021 (`data/source/Monthly_Budget_Tracker.xlsx`).

Read `docs/SPEC.md` before building anything. `docs/FINDINGS.md` has the data analysis and
back-test numbers the design is based on (public, aggregate-only version; `private/FINDINGS.md`, if
present, has the full detail with merchant names). `docs/ROADMAP.md` has what's done and what's next.
**Starting a new session? Read `private/HANDOFF.md` (gitignored, on Nick's machine): current state, open items,
and how we work.**

## Core ideas (don't lose these)
- **Categories are intent-based, not merchant-based.** The same merchant (CVS, Venmo, a burger place)
  goes in different categories depending on the occasion. That is why the app asks, and why
  rules-only apps failed him.
- **Categories are data, not code.** `config/categories.json` defines them (name, description,
  budget, period, prediction mode). Users can add/edit/archive categories. The LLM prompt is
  generated from this file. Never hardcode Nick's five categories in app logic.
- **Real time comes from bank push alerts, not an aggregator.** Android NotificationListenerService
  reads Chase / Wells Fargo / Venmo notifications. The bank sync (Plaid, every 15 min and after alerts) is only the
  reconciliation backstop: settled amounts, amount-less alerts, charges with no alert.
- **Fun is budgeted by weekend, not calendar week.** A weekend belongs to the month its Saturday is
  in. See SPEC section "Fun week rule". Fun purchases can count toward a different month than their
  date; every transaction stores `budget_month` separately from `date`.
- **High-confidence predictions are auto-filed**, each with an "Auto-filed as <category>" notification
  and Undo. Strict mode (>= 0.95): everything else gets up to 3 category buttons. Light mode (>= 0.80, for people
  who don't track closely): the rest wait in the Inbox behind one quiet "N to review" notification.

## Repo layout
```
config/categories.json          category definitions (the original weekend-budgeter set + optional extras)
config/starter_categories.json  simpler set (kept for reference; setup now uses guided_setup.json)
config/guided_setup.json        first-run walkthrough: household, spending questions -> categories, descriptions, base amounts + elasticity; bill names
data/source/                    original Excel tracker (private, do not commit to a public repo)
data/labeled_transactions.csv   4,700 labeled rows extracted from the tracker (training history)
data/merchant_lookup.csv        per-merchant category stats
data/budget_history_labeled.xlsx same data, human-readable, with a Notes tab
scripts/extract_history.py      rebuilds data/* from the source workbook (deterministic)
engine/predictor.py             reference prediction engine (Python) + Fun week rule
engine/backtest.py              replays Apr-Sep 2026 against the engine; prints accuracy
engine/llm_tier.py              LLM step for unknown merchants: prompt builder + back-test
engine/backtest_results.csv     latest back-test output
engine/export_golden.py         writes golden cases for the Kotlin port (data/golden/, app/src/test/resources/)
app/src/main/java/com/budgetme/ Android app (Kotlin, Compose, Room)
  Engine.kt   port of predictor.py (merchant keys, difflib ratio, Fun week rule, Predictor)
  Seed.kt     CSV reader, categories.json -> Category rows, history import (same order/dates as backtest.py)
  Db.kt       Room: Txn, Category, MerchantAlias, RawAlert
  Brain.kt    in-memory model, ingest -> auto-file or ask, file/undo/merge, notifications + action receiver
  Alerts.kt   NotificationListenerService, supported bank apps, Chase/WF parsers + generic fallback
  Budget.kt   bank balance (= the tracker's M14), card payment picking, Income/Monthly line sync plan
  BudgetUi.kt balance card, Income/Monthly lines, card payment and bank check dialogs
  Sheets.kt   two-way Google Sheets sync: tracker-layout parser, reconcile plan (pure, tested), Sheets API + sign-in, WorkManager
  Llm.kt      new merchants: prompt data (promptInputs, purchaseInput) for the backend's /categorize, reply parser
  Push.kt     Firebase push: registers the phone, "sync now" starts a bank sync (needs app/google-services.json, gitignored)
  BankSync.kt Plaid bank sync: backend calls, feed parsing + matching (planFeed, pure, tested), Plaid Link, WorkManager
  Guide.kt    guided setup: bank step + pay detection (detectIncome), allocate() (bills -> goals -> income-scaled budgets), screens; goals in prefs
  Ui.kt       Setup (walkthrough steps, light/strict, bank apps), Inbox, Month, Categories, Settings
  Lock.kt     app lock (the phone's own fingerprint/face/PIN, off by default) and hidden notification details; Settings > Privacy
  Theme.kt    fixed Whatfor green (light/dark), tabular figures, budgetColor (green/amber/red)
  Widget.kt   home-screen widget: one budgeted category (current Fun week, or the month), config activity
  Reminders.kt daily WorkManager job: Monday recap, bill due-day reminders (due days in prefs by bill name)
  Search.kt   search + filters over every filed purchase (searchTxns, pure)
  Trends.kt   monthly spending bar chart per category (monthlyTotals, pure)
brand/                          the Whatfor logo (SVG + PNG, light/dark): a question mark whose dot is a coin. Lettering: Libre Franklin 700
                                (open license) as shapes. Generated by private/logo/export.py, which also writes the app's two icons
app/src/test/                   EngineGoldenTest (replays the back-test), AlertParseTest, GuideTest, LlmTest, SheetsTest, BudgetTest, FeedTest
backend/                        Cloudflare Worker: holds Plaid's secret + users' encrypted Plaid tokens, never transactions;
                                categorize.js = the Claude proxy (server's key, fixed prompt, per-user cap);
                                push.js = Plaid webhooks (signature checked) -> Firebase "sync now";
                                test2.js = scheduled bank checks on a cron (temporary experiment, see ROADMAP). Tests: npm test
```

## Commands
```
pip install -r requirements.txt
python scripts/extract_history.py            # regenerate data/ from the workbook
python engine/backtest.py                    # engine accuracy (expect top1 ~78.5%, top3 ~99.3%)
python engine/llm_tier.py --show-prompt      # print the LLM system prompt (no API call)
ANTHROPIC_API_KEY=... python engine/llm_tier.py --backtest   # LLM step on unknown merchants
python engine/export_golden.py               # after any predictor.py change, then re-run the Kotlin tests

# Android (JDK = Android Studio's bundled jbr)
export JAVA_HOME="/c/Program Files/Android/Android Studio/jbr"
./gradlew testDebugUnitTest                  # golden tests: must match Python exactly, top1 78.5%
./gradlew installDebug                       # phone connected with USB debugging
```

## Working rules
- The Python engine is the **reference implementation**. When porting to Kotlin, keep behavior
  identical and use `engine/backtest.py` outputs as golden test cases (same inputs -> same buttons).
- Any change to prediction logic must be re-run through `engine/backtest.py`; report top-1 / top-3
  before and after.
- Don't delete or rewrite `data/source/`. Regenerate derived data with the script instead.
- Sheet sync: column A of the spreadsheet holds app row ids (#123). Txn.sheetHash is the state both sides agreed on;
  never write history rows back, never delete more than Sheets.MAX_DELETES in one sync.
- Money: store amounts as integer cents in the app DB. Refunds are negative amounts.
- Keep Nick's financial data local to the device (or his own backend). No third-party analytics.
- **The GitHub repo is public.** Never commit real transactions, merchant names from the history, trip
  details, or account numbers. Real data lives only in the gitignored `data/`, `private/`, and back-test
  output files. Test fixtures use made-up merchants; real alert samples must be anonymized (swap in
  fake names, amounts, and card digits) before they go into `AlertParseTest`.
