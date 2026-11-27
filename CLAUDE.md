# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.
## How to read my requests
My messages are often short. Before acting on any request that changes code:
1. Restate it in one line: goal, files likely involved, and what "done" means (`./gradlew build` passes; it compiles and runs `./gradlew test`).
2. If it touches a danger zone, a DB schema or a public API, or "done" is unclear, ask me first. Otherwise go ahead.
3. Keep the change as small as possible. No unrelated refactors, renames or dependency bumps.
4. A question ("why does X…", "where is…") gets an answer, not an edit.
5. Finish with: what changed, how you verified it, and anything you're unsure of.
## Context

Spring Boot 3.2 / Java 17 service for redeeming promotional-campaign vouchers. This is a take-home exercise: the task and deliverables are in `../BRIEF.md` (add a per-user redemption limit per campaign, default `2` for existing campaigns; keep the change proportionate to 3–4 hours; deliver `NOTES.md` covering what changed, what was deliberately left alone, and next steps). Treat the code as an inherited production codebase: note problems you find, but don't fix everything.

## Commands

```
./gradlew bootRun                                   # starts on :8080, H2 in-memory, seeded on boot
./gradlew test                                      # all tests
./gradlew test --tests 'com.prizm.campaign.VoucherServiceTest'
./gradlew test --tests 'com.prizm.campaign.VoucherServiceTest.redeemActiveVoucherSucceeds'
```

Example: `curl -X POST 'localhost:8080/vouchers/RAYA-0001/redeem?userId=user-1'`. There is no lint setup. `gradlew.bat.txt` is just `gradlew.bat` renamed for email transport.

## Architecture

Layers: `controller` → `service` → `repository` (Spring Data JPA) → `model` entities, with `dto` for responses. Package root `com.prizm.campaign`.

- **Schema lives in SQL, not Hibernate.** `ddl-auto: none`; `schema.sql` drops and recreates tables and `data.sql` seeds them on every startup (`sql.init.mode: always`). A new column has to be added in `schema.sql`, `data.sql` (if seeded rows need values), and the JPA entity. There is no migration tool.
- **Three tables, no foreign keys or unique constraints.** `campaign` holds `total_stock`/`remaining_stock` counters; `voucher` has a string `status` (`ACTIVE`/`REDEEMED`/`VOID`) plus `redeemed_by`; `redemption` is an append-only log (voucher_id, campaign_id, user_id). Relationships are plain `Long` IDs, not JPA associations.
- **Redemption flow** is entirely in `VoucherService.redeem`: look up voucher → check status → load campaign → check active/stock → update voucher, decrement campaign stock, insert redemption → call `AuditClient`. The method is not `@Transactional` and does check-then-act with no locking, so concurrent redeems can race (relevant to any per-user limit check and to multi-instance deployment).
- **Failures are HTTP 200.** `RedeemResponse` carries `result` = `"OK"` / `"FAILED"` plus a `message`; nothing throws or sets error status codes. Tests assert on `getResult()`.
- **Voiding** (`voidVoucher`) only sets status to `VOID`; it doesn't restore stock or delete the redemption row. Seed data shows `user-99` with one REDEEMED and one VOID voucher in campaign 1, both with redemption rows, so decide explicitly whether voided redemptions count toward a user's limit.
- **`AuditClient`** makes a synchronous `RestTemplate` POST to an internal host that doesn't resolve locally, with a hardcoded URL and API key. Failures are caught and logged without detail in `redeem`, so a successful redeem still works locally but emits an error log.
- `CampaignStatsService` counts redemptions with one query per voucher (N+1) and calls `.get()` on `Optional`s without handling a missing ID.

## Tests

`VoucherServiceTest` is a `@SpringBootTest` against the shared seeded H2 database with no `@Transactional` rollback or `@DirtiesContext`, so tests that redeem vouchers change state seen by later tests in the same JVM. Use distinct voucher codes/user IDs per test, or add isolation, when writing new tests.
