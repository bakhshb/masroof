<p align="center">
  <img src="ui-kit/src/main/res/drawable-nodpi/masroof_logo.webp" width="88" alt="Masroof wallet logo">
</p>

<h1 align="center">Masroof · مصروف</h1>
<p align="center">Your bank messages. Your financial picture. On your phone.</p>
<p align="center"><a href="README_AR.md">العربية</a> · <a href="https://github.com/bakhshb/masroof/releases">Download APK</a> · <a href="docs/ARCHITECTURE.md">Developer docs</a></p>
<p align="center"><a href="https://github.com/bakhshb/masroof/actions/workflows/ci.yml"><img src="https://github.com/bakhshb/masroof/actions/workflows/ci.yml/badge.svg?branch=main" alt="Main CI status"></a></p>

Masroof is a local-first Android personal finance app. It turns supported bank SMS into account and card summaries, a searchable transaction history, commitments, and spending insights. Messages that need a decision stay in a review inbox.

## A look inside

| Your salary period | Accounts and cards |
| --- | --- |
| <img src="docs/screenshots/home-en.png" width="280" alt="English home screen showing salary-period inflow, outflow and commitments"> | <img src="docs/screenshots/cards-en.png" width="280" alt="English cards screen showing credit facilities and debit cards"> |
| **Search your transactions** | **Review uncertain messages** |
| <img src="docs/screenshots/transactions-en.png" width="280" alt="English transaction history with search and filters"> | <img src="docs/screenshots/review-en.png" width="280" alt="English review inbox for messages requiring a decision"> |

These are production screens captured with synthetic financial data. Arabic/RTL, English, and light/dark/system appearance are supported.

## Get started

1. Download an APK from [Releases](https://github.com/bakhshb/masroof/releases) and install it on Android 8.0 or later.
2. Select your banks and the receipt-date range you want to import. Grant SMS access when prompted.
3. Confirm ownership of your accounts and cards, configure card types, and review uncertain messages.
4. Explore your salary-period dashboard. New supported bank messages enter the same durable processing and review flow.

The app includes an update checker. Choose stable or nightly releases in Settings; nightly builds are prereleases. Export a password-protected backup before moving to another device.

## What you can do

- **Understand your cash flow:** salary-period inflow, outflow, spending, and account balances.
- **Track cards and commitments:** debit spending, shared credit-facility dues, loans, and recurring payments.
- **Find the evidence:** transaction search, filters, SMS details, and a review inbox with explicit corrections.
- **Choose what to import:** bank-scoped historical SMS import with inclusive receipt dates, duplicate protection, and retry recovery.
- **Approve message patterns:** link your account and explicitly approve a built-in pattern before it posts.
- **Explore spending:** historical spending, purchase forecasts, recurring-payment suggestions, and optional phone alerts.
- **Keep a backup:** encrypted export and recovery, including settings, analysis, and message patterns.

Forecasts and suggestions are advisory. Local learning reuses your explicit corrections for messages with the same template, but never supplies money, ownership, or posting approval.

## Bank support

| Bank or catalog entry | Current status |
| --- | --- |
| Bank AlJazira | Bundled role definitions and fixture-tested interpretation |
| Alinma Bank | Bundled role definitions |
| Barq | Bundled role definitions |
| Emirates NBD | Bundled role definitions |
| SAB | Bundled role definitions |
| Saudi National Bank (SNB) | Bundled role definitions |
| STC Bank | Eight bundled templates; preview only until you approve them financially |
| Other configured banks | Catalog visibility is not automatic parsing support; approve available patterns in Settings; other messages stay in review |

A bank name in the catalog does not guarantee every message format is supported. Unknown, suspected, and ambiguous messages remain reviewable. Account/card ownership is always a separate decision.

## Privacy and data

Financial records and SMS evidence are stored locally. Automatic Android cloud backup is disabled. Existing exchange-rate and app-update features use the network; the app is not entirely offline. Exported backups are protected by a passphrase.

The financial database is at **schema version 1** (the numbering restarted on 2026-11-13 while the app is still in development; earlier development schemas and their backups are not read). It holds the SMS evidence, the ledger, the append-only `user_decision` table (every explicit user decision and the recurring-payment answers) and the `pattern_configuration` table holding the message patterns. The app rejects every other schema without touching the file and without destructive fallback; later changes go through additive, tested Room migrations, and a backup of an earlier known version is migrated on a staged copy before it replaces the live database. Model and engine refreshes preserve posted history and manual decisions. See [architecture and recovery](docs/ARCHITECTURE.md) for the storage contracts.

## Build and contribute

Install JDK 21 and Android SDK 37 with Build Tools 37.0.0. Set `sdk.dir` in your local, untracked `local.properties` file.

```bash
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest --tests '*MessagePatternsWorkflowTest'
./gradlew lintDebug detekt
```

Pure JVM modules use JUnit Jupiter; Android/Robolectric tests retain their Android-compatible runner. Every test, the device tests included, passes locally before a pull request is opened. Pull requests get the quick checks, and main CI runs the full suite after the merge (see [CI](docs/CI.md)). Release publication checks successful CI for the exact commit before building the APK.

| Module | Responsibility |
| --- | --- |
| `app` | Android UI, workflows, SMS intake, the pattern store, and recovery |
| `bank-engine` | Pure bank-pattern interpretation and extraction evidence |
| `finance-core` | Money, periods, identities, financial classification, matching, and assembly |
| `ledger` | Pure derived-ledger projector; reconciliation writes the ledger through it |
| `dashboard-core` | Pure dashboard builders, calculators and projections |
| `data` | Room database, DAOs, repositories, preference stores and the exported schemas |
| `ml-assist` | Local family assistance, forecasting, and recurrence detection |
| `ui-kit` | Shared theme, fonts, components, and charts |

Read the [architecture](docs/ARCHITECTURE.md), [testing and CI](docs/CI.md), [release workflow](docs/RELEASE.md), [design system](docs/DESIGN_SYSTEM.md), [analytics](docs/ANALYTICS.md), and [agent conventions](AGENTS.md) before changing financial behavior.
