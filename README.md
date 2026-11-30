<p align="center">
  <img src="docs/assets/banner.png" alt="Stonks: a stock market for your Minecraft server" width="100%">
</p>

<p align="center">
  <a href="https://github.com/GeraldR12/Stonks/releases/latest"><img src="https://img.shields.io/github/v/release/GeraldR12/Stonks?style=flat-square&color=22c55e&label=release" alt="Latest release"></a>
  <a href="https://github.com/GeraldR12/Stonks/actions/workflows/build.yml"><img src="https://img.shields.io/github/actions/workflow/status/GeraldR12/Stonks/build.yml?branch=main&style=flat-square&label=build" alt="Build"></a>
  <img src="https://img.shields.io/badge/Paper-26.2%20%7C%2026.3-0b1220?style=flat-square" alt="Paper 26.2 and 26.3">
  <img src="https://img.shields.io/badge/Java-21-0b1220?style=flat-square" alt="Java 21">
  <img src="https://img.shields.io/badge/economy-Vault-0b1220?style=flat-square" alt="Vault">
</p>

<p align="center">
  <a href="docs/PLAYER_GUIDE.md"><b>Player guide</b></a> ·
  <a href="docs/ADMIN_GUIDE.md"><b>Admin guide</b></a> ·
  <a href="CHANGELOG.md"><b>Changelog</b></a> ·
  <a href="https://github.com/GeraldR12/Stonks/releases/latest"><b>Download</b></a>
</p>

Stonks adds a stock market to Paper servers. Players start companies, buy and sell shares with the server's normal money, and watch prices move every few minutes. Everything goes through Vault, so it works with any Vault economy, including item gold like TheNewEconomy.

## Features

| Feature | What you get |
|---|---|
| **Player companies** | Anyone can found a company with a name, a risk level from 1 to 5, a share count and a starting price. The founder pays its value plus a creation tax and owns every share. |
| **A market that moves** | Prices update on a timer (39 minutes by default). Riskier companies swing harder and are more likely to crash, and a company that hits zero goes bankrupt. |
| **No free money** | Every trade pays a small fee and moves the price against the trader, so buying and selling in a loop always loses gold. |
| **Menus or commands** | Everything works from `/invest` chest menus (click to buy 1, 10 or 100) or from commands with tab completion. |
| **Server account** | Fees and creation tax can go into a server account instead of disappearing. The same account can pay for ExcellentShop's `/shop` and receive Towny's closed economy money. |
| **Crash safe** | Every trade goes through a journal. If the server stops halfway, the trade is held for staff review and never half applied. |
| **Price history** | Every price change is saved to a CSV file per company, ready for a spreadsheet. |
| **Chest shop links** | Company owners can link their QuickShop chest shops to a company. |

## Quick start

1. Install [Vault](https://www.spigotmc.org/resources/vault.34315/) and an economy plugin.
2. Drop `stonks-<version>.jar` from the [latest release](https://github.com/GeraldR12/Stonks/releases/latest) into `plugins/` and restart.
3. Type `/invest` in game.

The console should say `Fresh installation; no data migration needed.` on the first start. An example company, Blocks Corp, is created so the market isn't empty.

## Commands

| Command | What it does |
|---|---|
| `/invest` | Opens the menu: market, portfolio, your companies, notifications. |
| `/invest companies` | Lists every company with its price and free shares. |
| `/invest company info <id>` | Price, risk, history and shareholders of one company. |
| `/invest buy <id> <amount>` | Buys shares. |
| `/invest sell <id> <amount>` | Sells shares. |
| `/invest portfolio` | What you own and the average price you paid. |
| `/invest company create <name> <risk> <shares> <price> [icon]` | Starts a company. |
| `/invest company delete <id>` | Closes your company and pays you its value. |
| `/invest company shop link <id>` | Links the chest shop you're looking at. |

Staff commands (`/invest reload`, `/invest diagnostics`, `/invest reconcile`) and every permission are in the [admin guide](docs/ADMIN_GUIDE.md).

### Read-only economic monitoring

`/stonks econ [page]` (also `/invest econ [page]`) displays a cached economic report in game or in the console. It requires `stonks.admin.econ` (operator by default). The report includes the configured treasury account balance, cumulative treasury inflows/outflows and owed fees, sampled daily net flow and exhaustion projection, completed share-trade counts/volume for the trailing 24 hours, and paginated company cash/liquidity.

The existing treasury ledger stores cumulative totals, **not dated transactions**. Monitoring keeps observations only in memory for up to eight days; restarting clears them. Flow becomes available after `Stonks.EconomyMonitor.MinimumObservationMinutes` (60 by default). Exhaustion is current balance divided by the observed net daily outflow; non-declining flow has no projected depletion. It is a Stonks-ledger estimate, not a forecast of external Towny/shop/Vault movements that bypass this ledger. UTC daily figures cover only the observed portion of the day, not necessarily midnight to midnight. No second accounting ledger is created.

Company exposure is outstanding shares multiplied by the current price, before fees. Cash below that exposure or a pending payout is marked insufficient; unlimited-share/invalid data is unknown. This is a conservative redemption stress check, not a promised payout or dividend forecast. Trade volume is shown separately and is never treated as treasury revenue.

Under `Stonks.EconomyMonitor`, `RefreshMinutes` defaults to 10. The server thread captures the Vault balance and immutable service snapshots; persisted company and journal reads run asynchronously. Commands never scan disk or refresh the cache. These are observations across a scan, not a transactional snapshot of the whole economy. Failed/incomplete scans retain the last successful report with an explicit stale warning and cache age. `JournalMaxRecords` bounds journal file reads and examined company-directory entries (10,000 by default, including company allocator/temporary files); exceeding it makes the refresh unavailable rather than publishing partial totals. Missing or unreadable company inventory is unavailable, not an empty market. Datasource readers share the existing read/write lock with company and pending-journal saves/deletes; each loaded record is detached. Journal archive publication has a shared in-process revision fence: an overlapping scan is discarded, including overlap with completion, abort or recovery. Temporary/disappearing/conflicting entries can make a refresh unavailable rather than publish partial data. Coordination assumes the same normalized data path; external writers and distinct filesystem aliases are not covered.

`DailyReportEnabled: true` logs a report on the first successful refresh of each UTC day (including startup). Reload cancels/re-registers monitoring without discarding valid in-memory history; late results from old registrations are ignored. `Alerts.Enabled` is **false by default**. If enabled, logger-only alerts use `TreasuryMinimum`, `RunwayDays`, and `CompanyCoverageMinimum`. Monitoring never deposits, withdraws, retries settlement, changes financial configuration, or repairs a ledger.

## Compatibility

| | Required | Notes |
|---|---|---|
| Paper | yes | Tested on 26.2 and 26.3. |
| Java | yes | 21 or newer. |
| Vault + an economy | yes | Tested with TheNewEconomy (item gold, whole coins only). |
| QuickShop-Hikari | no | Chest shop links. |
| ExcellentShop | no | `/shop` paid from the server account. Tested with 5.1.7. |
| Towny | no | Closed economy into the same server account. |

## Configuration

`plugins/Stonks/config.yml` holds the price update interval, crash settings, fees, share price limits, the per-player share limit and the server account. Every key is explained in the [admin guide](docs/ADMIN_GUIDE.md#config).

## Building

```bash
mvn package
```

The jar lands in `target/`. `mvn test` runs the test suite.

## Contributing

Bug reports and ideas are welcome in [Issues](https://github.com/GeraldR12/Stonks/issues). For code, read [CONTRIBUTING.md](CONTRIBUTING.md) first. Security problems go through [SECURITY.md](SECURITY.md), not public issues.

## Credits

Stonks started as [BlockStreet](https://github.com/Hugo1307/BlockStreet) by Hugo Gonçalves ([@Hugo1307](https://github.com/Hugo1307)). Maintained by Nathan R ([@GeraldR12](https://github.com/GeraldR12)) for the CartMC server.
