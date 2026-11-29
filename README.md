# escrow-kt

Multi-party milestone escrow service in Kotlin, Ktor and Postgres. A buyer funds milestones, a seller is paid as they are released, an optional platform takes a fee, and every cent that moves is a balanced entry in a double-entry ledger. The rules that matter (balanced entries, legal state changes, never releasing more than was funded) are enforced by the database as well as by the code, so a bug in the service cannot quietly break them.

## How it works

An escrow has a buyer, a seller, an optional fee party (with a fee in basis points) and 1 to 50 milestones. Each milestone has an amount in integer minor units and moves through a small state machine:

```
PENDING --fund--> FUNDED --release/refund--> PART_SETTLED --release/refund--> SETTLED
                    |                             |
                    +-------- dispute ------------+--> DISPUTED --resolve--> SETTLED
```

- **fund** puts the full milestone amount into escrow.
- **release** pays the seller, fully or partly, less the platform fee (rounded down; the seller gets the remainder, so no unit disappears).
- **refund** returns money to the buyer, fully or partly.
- **dispute** freezes what is left. Release and refund are refused with `DISPUTE_HOLD` until it is **resolved** with a split between seller and buyer that adds up to exactly what is left.

Released and refunded money first lands in a per-party payable account and a `payout_items` row. A background **settlement sweep** pays those out in batches.

## Design decisions

**Ledger.** `journal_entries` and `ledger_lines` hold signed integer amounts. A deferred constraint trigger checks at COMMIT that each entry's lines sum to zero and that it has at least two lines, so a transaction that leaves an entry unbalanced cannot commit. The ledger is append-only (update and delete are refused by trigger). There are no stored balances: a balance is a sum of lines. Money from outside enters as a negative line on `external:bank`, so the whole ledger always sums to zero.

**State guards in two places.** `Transitions.kt` decides what an action may do and gives a named error (`NOT_FUNDED`, `ALREADY_SETTLED`, `DISPUTE_HOLD`, `EXCEEDS_REMAINING`, ...), returned as HTTP 409. The same edges live in the `milestone_transitions` table and a BEFORE UPDATE trigger refuses any other jump. A test checks that the Kotlin set and the table are identical. CHECK constraints stop `released + refunded` exceeding the amount whatever the application does.

**Concurrency on one milestone.** Release, refund, dispute and resolve take `SELECT ... FOR UPDATE` on the milestone row, so parallel calls queue and each one sees what the previous left. Funding is a conditional `UPDATE ... WHERE state = 'PENDING'`, so two racing fund calls cannot both win.

**Idempotency.** Every POST needs an `Idempotency-Key` header. The key row is inserted in the same transaction as the work. A replay returns the stored status and body with an `Idempotent-Replay: true` header. The same key with a different method, path or body gets 422. Failed requests roll back, key included, so a corrected retry is not blocked by an earlier failure. A request racing its own retry waits on the key row's unique index and then reads the stored answer.

**Settlement sweep.** Each batch claims up to 500 `PENDING` payout rows with `FOR UPDATE SKIP LOCKED`, posts one ledger entry that moves the money from each party's payable account to `external:bank`, and marks the rows `PAID` with a pointer to that entry, all in one transaction. A CHECK constraint ties `PAID` to having a settlement entry. Any number of sweepers, in one process or several, take disjoint rows. The server runs the sweep every `SWEEP_SECONDS` (default 10).

**Reconciliation.** `GET /reconcile` derives everything from ledger lines and compares it with the tables: every entry balanced, ledger total zero, per milestone the holding account equals `amount - released - refunded` for funded milestones, per party the payable account equals their pending payouts. Tests run it after each step of a mixed history and after the concurrency tests.

## API

| Method and path | Body | Result |
|---|---|---|
| `POST /parties` | `{"name"}` | 201 party |
| `POST /escrows` | `{"buyerId","sellerId","feePartyId?","feeBps?","currency","milestones":[{"title","amount"}]}` | 201 escrow |
| `GET /escrows/{id}` | | escrow with milestones |
| `POST /escrows/{id}/milestones/{mid}/fund` | | milestone |
| `POST .../release` | `{"amount?"}` (omit for all that is left) | milestone |
| `POST .../refund` | `{"amount?"}` | milestone |
| `POST .../dispute` | `{"openedBy","reason"}` | 201 dispute |
| `POST .../dispute/resolve` | `{"toSeller","toBuyer"}` | dispute |
| `POST /settlement/run` | | `{"paidItems","batches","amount"}` |
| `GET /reconcile` | | report, 500 if anything is off |

Errors are `{"error": CODE, "message": ...}`: 400 bad input, 404 unknown id, 409 illegal transition, 422 key reuse.

## Run it

```
docker compose up -d                      # Postgres on 5432
./gradlew run                             # Flyway migrates on start; PORT, DATABASE_URL, DB_USER, DB_PASSWORD, SWEEP_SECONDS
curl -s -XPOST localhost:8080/parties -H 'Idempotency-Key: a1' -d '{"name":"Acme"}'
```

Tests need Docker (Testcontainers starts `postgres:16-alpine` itself):

```
./gradlew test --no-daemon
```

On Colima set `DOCKER_HOST=unix://$HOME/.colima/default/docker.sock` and `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock`; Ryuk was disabled locally with `TESTCONTAINERS_RYUK_DISABLED=true`.

Migrations: V1 parties, escrows, milestones; V2 ledger and balance trigger; V3 transition table and guard; V4 payout items; V5 disputes; V6 idempotency keys.

## Tests

64 tests (count from the Gradle test report), all against a real Postgres. They include:

- the balance trigger refusing unbalanced and empty entries, and the ledger refusing edits
- the Kotlin transition edges equal to the database table, every action from every state, and direct SQL attempts at illegal jumps
- 16 racing fund calls funding once; 48 parallel partial releases and refunds on one 10,000 milestone, with money out equal to the sum of the winners and never above the amount; full release against full refund with exactly one winner; a dispute racing a release
- 24 parallel requests on one idempotency key running the work once
- two and six sweepers on one backlog paying every item once, and a sweeper running while releases keep arriving
- HTTP flows: dispute freeze, resolution, sweep, reconcile, retried release

## Measured throughput

Run on an Apple Silicon Mac (10 cores), JDK 21, `postgres:16-alpine` in Docker on Colima, Hikari pool of 30, Testcontainers, default Postgres settings (fsync on). This measures the service layer in-process, not HTTP, and a Docker VM is not a tuned database server.

```
./gradlew benchmark --no-daemon -i     # BenchmarkTest, excluded from `test`; also writes build/benchmark.txt
```

Three consecutive runs of the final code:

| Measurement | Run 1 | Run 2 | Run 3 |
|---|---|---|---|
| 2,000 milestones funded and fully released, 16 threads (fund and release are separate transactions) | 1,288 /s | 1,728 /s | 1,334 /s |
| Ledger entries in that run (2 per milestone, 5 lines per milestone with a fee) | 2,575 /s | 3,456 /s | 2,669 /s |
| Sweep of 4,000 payout items, 1 sweeper, batch 500 | 34,164 /s | 38,405 /s | 34,501 /s |
| Same, 2 sweepers | 52,177 /s | 59,632 /s | 61,765 /s |
| Same, 4 sweepers | 83,938 /s | 74,018 /s | 77,289 /s |
| 2,400 one-unit releases on ONE milestone, 16 threads | 290 /s | 312 /s | 388 /s |

The sweep figures come from runs of 0.05 to 0.12 seconds, so they are noisy. The last row is the worst case: every release locks the same row, so they run one after another and the rate is the inverse of one transaction's latency.

Before the round-trip work, the first measured run was 881 milestones/s and 198 contended releases/s (one journal entry took two statements, release read the escrow terms and the milestone separately, and payout rows were inserted one at a time). Posting an entry and its lines in one statement, joining the escrow terms into the lock query, batching the payout insert and using `UPDATE ... RETURNING` cut a release (with a fee) from eight SQL statements to four.

## Limits

- No authentication or authorisation. Anyone who can call the API can fund, release or open a dispute; `openedBy` is checked against buyer and seller but not against a caller identity.
- Funding and payouts are ledger entries only. Nothing talks to a payment provider, and `external:bank` stands in for it.
- One currency per escrow; the ledger does not convert and does not stop two escrows in different currencies sharing the `external:bank` account.
- The fee is rounded down per release, so many small releases can pay a slightly lower total fee than one large release of the same money.
- A release that fails (illegal state, too much) is not stored under its idempotency key, so a retry of a failed call runs again rather than replaying the error.
- Throughput was measured on one machine against a containerised database. No multi-node cluster or network-separated database was tested; the two-sweeper safety is tested with threads sharing one Postgres, which is the same mechanism (row locks) that separate instances would rely on.
