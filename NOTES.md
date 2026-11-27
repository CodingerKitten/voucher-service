# NOTES

## What I changed and why

**Storage.** Added `max_redemptions_per_user INT NOT NULL DEFAULT 2` to `campaign` (schema.sql) and the field on `Campaign`, also defaulting to 2 in Java. JPA writes every column on insert, so without the Java default, campaigns saved through the repository would get 0 instead of 2. Existing campaigns get 2 from the column default. There's no campaign create/update API, so the limit is set in the database; I didn't add one.

**Counting.** `RedemptionRepository.countActiveByUserAndCampaign` counts a user's redemptions in a campaign, excluding those whose voucher is VOID. Redemptions pointing at a missing voucher row still count. There are no foreign keys, so orphans are possible, and a limit check should fail closed rather than undercount. Failed attempts are never stored, so they don't count.

**Assumption:** voided redemptions don't count toward the limit. The codebase is ambiguous here (voiding doesn't restore stock), and the seed data (user-99: one redeemed, one voided) seems set up to test this decision.

**Rejection.** Returns the existing failure shape: `result: FAILED`, with the message "Redemption limit reached: user may redeem at most N vouchers in this campaign". I kept the current 200-with-FAILED contract rather than changing the API.

**Concurrency and atomicity.** `redeem` was check-then-write with no transaction and three separate saves, so two concurrent requests could both pass the checks, and a failure partway left partial writes. Now the checks and writes run inside a `TransactionTemplate`. The voucher and then the campaign are loaded with `PESSIMISTIC_WRITE` (`SELECT … FOR UPDATE`), and all checks run with the locks held. I used `TransactionTemplate` rather than `@Transactional` on a same-class method, because Spring's proxy ignores the annotation when a class calls its own method. This also fixes the existing race where one voucher could be redeemed several times.

**Audit.** The `AuditClient` call now happens after commit and only on success. Locally it takes ~5s to fail against an unreachable host, and inside the transaction it would have held row locks for that long. Its failure handling is unchanged.

**Evidence.**
- 16 tests pass: 13 new in `RedemptionLimitTest` (with `AuditClient` mocked) and the 3 existing tests, unchanged.
- Concurrency tests: with the locks removed, 3 runs gave 8/3/6 OKs where the limit allows 2, and 10/10/9 OKs where one voucher allows 1. With the locks, they pass. SQL logging confirmed `for update` is issued.
- Audit tests were shown to fail when the behaviour is deliberately broken (audit inside the transaction; audit on failure).
- Manual check against seed data: user-99 redeems RAYA-0001 → OK; RAYA-0002 → rejected with the limit message; a new user redeems RAYA-0002 → OK and stock 99 → 98.

These tests are probabilistic, which is why the SQL check matters as well.

## Noticed but deliberately not changed

- **Hardcoded AuditClient URL and API key, and no timeout.** A real security issue. Fixing it properly means a secret store, rotating the key, and coordinating with the audit service's owner, which I can't test here.
- **`userId` is a client-supplied query parameter with no auth.** Anyone can bypass the limit by changing it. This is an API/auth gap that existed before my change; I didn't redesign authentication for this feature.
- **Void endpoint.** It's unauthenticated, allowed on ACTIVE vouchers, and doesn't restore stock. Because voided redemptions don't count, voiding can give a user a slot back. I kept existing void behaviour and documented how it interacts with the limit.
- **HTTP 200 on failures.** This is the existing contract, and changing it would break clients.
- **Stats endpoint N+1, no FK/unique constraints (including non-unique `voucher.code`), `schema.sql`/`data.sql` dropping and reseeding on every start, shared test DB with no rollback** (new tests use their own IDs instead), and Gradle deprecation warnings.

**Known issues from my final review, not fixed for time:**
- A lock-wait timeout escapes as an exception (HTTP 500) instead of a FAILED response. The locking introduced this.
- `voidVoucher` has no transaction or lock. A void racing a redeem can overwrite the redeemed voucher, leaving a redemption row on a VOID voucher, which gives the user a slot back.
- The campaign lock is taken before the voucher checks, so requests that are certain to fail still queue behind it. More generally, the campaign lock makes all redemptions in one campaign run one at a time.
- Correctness depends on every writer of `redemption` holding the campaign lock. The database doesn't enforce it.
- No CHECK on the limit (0 or negative is accepted). Lowering a limit doesn't affect existing redemptions.

## What I'd do with another day

1. Fix the three known issues, each with a test: lock timeout → FAILED; void under the same voucher lock; voucher checks before taking the campaign lock.
2. Enforce the limit in the database: a counter row per (user, campaign) with a conditional update (`… where count < limit`). It removes the campaign-wide lock and its throughput cost.
3. Auth: take `userId` from the authenticated user, and restrict void to admins.
4. Flyway migrations instead of reseeding `schema.sql`; add FKs, a unique `voucher.code`, and `CHECK (max_redemptions_per_user >= 1)`.
5. Move AuditClient config to environment/secrets, rotate the key, and add a timeout. Consider an outbox, because an audit sent after commit is lost if the process dies in between.
6. An admin API to set a campaign's limit; proper HTTP statuses (409/422) in a new API version, with MockMvc tests.

## Reflection

**What did you get wrong first, and how did you notice?**

The cost of my locking design. While planning, I adopted the rule that every check should run only after both row locks were held, voucher then campaign. That's safe, but it means the campaign row gets locked before the cheap voucher status checks. A request for an already-redeemed voucher (the common retry case) queues behind every other redemption in that campaign, and the whole campaign is serialised to one redemption at a time. Claude Code flagged the trade-off right after I implemented it, and I chose to keep it for simplicity. The final adversarial review of the full diff showed me I'd underestimated the cost: I'd been focused on whether the limit could be exceeded, not on what the lock costs every other request. It's in the known issues above. The fix is to check the voucher before taking the campaign lock, and longer term to replace the campaign-wide lock with a conditional update on a per-user counter.

**Which AI suggestion did you reject, and why?**

The first version of the count query. The plan had it as an inner join from `redemption` to `voucher`, filtering `v.status <> 'VOID'`. While reviewing it in my planning chat, it was pointed out that this schema has no foreign keys, so a redemption row can point at a voucher that doesn't exist, and an inner join silently drops those rows. That undercounts, and on a limit check, undercounting fails open and lets a user redeem more than they should. I agreed and had it rewritten as `not exists (… and v.status = 'VOID')`, so anything that isn't provably a voided voucher still counts, and added a test for a redemption pointing at a missing voucher id. When the data is bad, the behaviour I want is to fail closed.

**What took you longest?**

Proving the concurrency control actually did something. Every one of these tests passes single-threaded whether the locks are there or not, so passing tests told me nothing. I had Claude Code build a latch-and-executor harness that fires ten redemptions at once, then asked it to remove the two `@Lock` annotations and run it three times: 8, 3 and 6 successes where the limit allows 2, and 10, 10 and 9 where only one should win. Restoring the locks made it pass, and I had it check the SQL log for `for update` as well, since a thread-timing test can pass by luck. I asked for the same treatment on the audit tests (move the call back inside the transaction, make it fire on failures) to confirm each test fails when the behaviour breaks. Before any of that, I lost time to setup: there was no JDK on this machine at all, and once OpenJDK 17 was installed via Homebrew it wasn't on the path, so every Gradle run needed an explicit `JAVA_HOME`.

## AI usage

I used two tools. Claude (chat) helped me plan the approach, decide the design, and review plans and diffs. Claude Code explored the codebase, implemented each step test-first, and ran the tests. I made the design decisions and reviewed each diff before committing. Both conversation logs are attached unedited. JDK 17 was installed via Homebrew during setup so I could run the build.