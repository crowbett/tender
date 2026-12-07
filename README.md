# tender

A payment gateway in front of [settle](https://github.com/crowbett/settle), the double-entry ledger it uses as its book
of record. Merchants authorise, capture, cancel and refund payments through tender; settle holds and moves the money.

**Status:** T1 (wallets), T2 (cards), T3 (webhooks) and T4 (both services together) are done. Plan: [docs/roadmap.md](docs/roadmap.md).

## What it shows

- **Payments on settle's holds.** Authorising places a pending transfer from the customer's wallet to the merchant;
  capturing posts it, in full or in part; cancelling voids it; refunds are transfers back. Expiry comes from settle's
  `settle.pending-transfers` events, from a capture that finds the hold expired, or from a sweep for lost events.
- **Cards through a provider** (a simulator, run as a container). Calls retry with their key behind a circuit breaker,
  and one that timed out is looked up before tender decides, so a card is never charged twice. The provider's
  callbacks are HMAC-signed with a timestamp; each is applied once and only ever moves a payment forward.
- **Money moves once.** Each settle call is recorded before it is made, keyed from the merchant's key, so recovery or a
  retry repeats it and settle replays its answer. A trigger enforces the state machine (checked against the code for
  all 30 pairs of states); a racing capture and cancel cannot both win, and racing refunds never exceed the capture.
- **Webhooks from an outbox,** queued in the payment's transaction, HMAC-signed, retried with backoff for about two
  days, every attempt recorded, replayable on request. [`verifier/`](verifier) is the sample a merchant copies.
- **Callers and contract.** Merchants and operators use API keys stored only as SHA-256 hashes; tender calls settle as
  an OAuth2 client. It never reads settle's database: tests run the released `ghcr.io/crowbett/settle:0.2.1` image.
- **One trace end to end,** from the merchant's request through tender, settle and settle's Kafka event back to
  tender; a test and CI's compose run (in Jaeger) both check every hop is in the trace.

## API

| Call | Caller | Notes |
|---|---|---|
| `POST /api/v1/merchants`, `POST /api/v1/customers`, `GET /api/v1/customers/{id}` | operator | a merchant comes with its API key |
| `POST /api/v1/payments` | merchant | `customerId` (wallet) or `card` (provider token), `amount`, `currency` |
| `POST /api/v1/payments/{id}/capture`, `/cancel`, `/refunds`; `GET` the payment and its refunds | merchant | capture takes an optional smaller `amount` |
| `PUT`/`GET /api/v1/webhook-endpoint`; `GET /api/v1/webhook-events`, `/{id}`; `POST /{id}/replay` | merchant | registering returns the signing secret, once |
| `POST /api/v1/provider/callbacks` | card provider | no key: a `Cardsim-Signature` HMAC, within five minutes |

Every `POST` that changes a payment needs an `Idempotency-Key`; repeating it returns the first result with
`Idempotent-Replayed: true`, or `409 request-in-progress` while the first is still waiting for settle. Errors are
RFC 9457 problem details. Amounts are integers in minor units.

## Performance

Measured with `src/gatling` against the compose stack on an Apple M3 Pro (12 cores, 18 GB; Docker VM 12 CPUs, 8 GB),
Gatling on the same machine: closed model, 60 s per run after a warm-up. Each client authorises a wallet payment (one
of 1,000 customers to one of 10 merchants) and captures it: two calls to tender, each one to settle; 1 in 10 traced.

| Concurrent clients | Payments/s | p50 per call | p95    | p99    | Failed |
|--------------------|------------|--------------|--------|--------|--------|
| 16                 | 351        | 21 ms        | 33 ms  | 44 ms  | 0      |
| 32                 | 381        | 38 ms        | 71 ms  | 92 ms  | 0      |
| 64                 | 319        | 82 ms        | 206 ms | 339 ms | 0      |

After 72,192 payments: all captured, no hold left open, and each merchant's settle balance equals tender's captures.

## Run and test it

Needs JDK 25 (`mise install`) and Docker. Wallets are funded from outside tender, by another settle client.

```sh
./gradlew check         # formatting, Error Prone + NullAway, Modulith module boundaries, integration tests
./gradlew bootBuildImage :simulator:bootBuildImage && docker compose --profile stack up -d
scripts/trace-check.sh  # one payment: tender :8081 -> settle 0.2.1 :8080 -> Kafka -> tender; Jaeger on :16686
./gradlew gatlingRun    # the load test above, against that stack
```

Each money, concurrency, recovery and signature guarantee above was also proven by breaking the code once.
