# tender

A payment gateway in front of [settle](https://github.com/crowbett/settle), the double-entry ledger it uses as its book
of record: merchants authorise, capture, cancel and refund through tender; settle holds and moves the money. T1 to T5
are done ([roadmap](docs/roadmap.md)); each money, concurrency, recovery, signature and address guarantee below was
proven by breaking the code once and watching its test fail. Image: `ghcr.io/crowbett/tender:0.1.1` (amd64, arm64).

## What it shows

- **Payments on settle's holds.** Authorising places a pending transfer from the customer's wallet to the merchant;
  capturing posts it, in full or in part; cancelling voids it; refunds are transfers back. Expiry comes from settle's
  `settle.pending-transfers` events, from a capture that finds the hold expired, or from a sweep for lost events.
- **Cards through a provider** (a simulator, run as a container). Calls retry with their key behind a circuit breaker,
  and one that timed out is looked up before tender decides, so a card is never charged twice. The provider's
  callbacks are HMAC-signed with a timestamp; each is applied once and only ever moves a payment forward.
- **Money moves once.** Each settle call is recorded before it is made, keyed from the merchant's key, so recovery
  repeats it and settle replays its answer, even when settle went silent mid-call (cut off through Toxiproxy in tests).
  A trigger enforces the state machine; a racing capture and cancel cannot both win, nor refunds exceed the capture.
- **Webhooks from an outbox,** queued in the change's transaction, HMAC-signed, retried for about two days, replayable;
  only to public addresses, checked in each connection's DNS lookup (no DNS rebinding). Sample: [`verifier/`](verifier).
- **Settlement and payouts.** Provider files are imported once, matched line by line and reconciled with clearing in
  settle; mismatches are resolved or written off. Merchants are paid out once a day, never card money not yet settled.
- **Contract.** Tender is settle's OAuth2 client, never reads its database, and is tested against released settle 0.3.0.
- **One trace end to end:** request, tender, settle, settle's Kafka event, tender; checked by a test and in CI (Jaeger).

## API

| Call | Caller | Notes |
|---|---|---|
| `POST /api/v1/merchants`, `POST /api/v1/customers`, `GET /api/v1/customers/{id}` | operator | a merchant comes with its API key, stored only as a SHA-256 hash |
| `POST /api/v1/payments` | merchant | `customerId` (wallet) or `card` (provider token), `amount` in minor units, `currency` |
| `POST /api/v1/payments/{id}/capture`, `/cancel`, `/refunds`; `GET` the payment and its refunds | merchant | capture takes an optional smaller `amount` |
| `PUT`/`GET /api/v1/webhook-endpoint`; `GET /api/v1/webhook-events`, `/{id}`; `POST /{id}/replay`; `GET /api/v1/payouts` | merchant | registering returns the signing secret, once |
| `POST /api/v1/settlement-files/import`, `/settlement-discrepancies/{id}/write-off`; `GET` files, discrepancies, `/reconciliation/{currency}` | operator | files are also imported every five minutes |
| `POST /api/v1/provider/callbacks` | card provider | no key: a `Cardsim-Signature` HMAC, within five minutes |

Every `POST` that changes a payment needs an `Idempotency-Key`; a repeat replays the first result, marked
`Idempotent-Replayed: true`, or gets `409 request-in-progress` while the first still waits on settle. RFC 9457 errors.

## Performance

Measured with `src/gatling` against a fresh compose stack on an Apple M3 Pro (12 cores, 18 GB; Docker VM 12 CPUs,
8 GB), Gatling on the same machine: closed model, 60 s per run after a warm-up. Each client authorises a wallet payment
(one of 1,000 customers to one of 10 merchants) and captures it: two calls to tender, each one to settle.

| Concurrent clients | Payments/s | p50 per call | p95    | p99    | Failed |
|--------------------|------------|--------------|--------|--------|--------|
| 16                 | 328        | 23 ms        | 36 ms  | 50 ms  | 0      |
| 32                 | 379        | 37 ms        | 78 ms  | 113 ms | 0      |
| 64                 | 388        | 67 ms        | 165 ms | 227 ms | 0      |

Throughput levels off near 380/s (containers on ~9 of 12 cores beside Gatling); more clients only queue, and runs vary
by ~10%. After 71,677 payments none was left open and each merchant's settle balance equalled its captures.

## Run and test it (JDK 25 from `mise install`, and Docker)

```sh
./gradlew check         # formatting, Error Prone + NullAway, Modulith module boundaries, integration tests
./gradlew bootBuildImage :simulator:bootBuildImage && docker compose --profile stack up -d
scripts/trace-check.sh  # one payment: tender :8081 -> settle 0.3.0 :8080 -> Kafka -> tender; Jaeger on :16686
./gradlew gatlingRun    # the load test above, against that stack
```
