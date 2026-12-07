# tender

A payment gateway in front of [settle](https://github.com/crowbett/settle), the double-entry ledger it uses as its book
of record. Merchants authorise, capture, cancel and refund payments through tender; settle holds and moves the money.

**Status:** T1 (wallets), T2 (cards) and T3 (webhooks) are done; T4 (both services together) is in progress. Plan: [docs/roadmap.md](docs/roadmap.md).

## What it shows

- **Payments on holds.** Authorising places a pending transfer in settle from the customer's wallet to the merchant,
  with a timeout; capturing posts it, in full or in part; cancelling voids it; refunds are transfers back.
- **Cards through a provider.** A card payment is authorised, captured, voided and refunded at a card provider (a
  simulator in this repo, run as a container); captured money reaches the merchant in settle from a clearing account.
  Calls are retried with their key behind a circuit breaker, and one that timed out is looked up before tender
  decides anything, so a card is never charged twice. The provider's callbacks are HMAC-signed with a timestamp;
  tender refuses forged or stale ones, applies each once, and only ever moves a payment forward.
- **A saga that moves money once.** Each settle call is recorded before it is made, keyed from the merchant's key; if
  tender dies before committing settle's answer, recovery or a retry repeats the call and settle replays its answer.
- **The database agrees.** A trigger enforces the state machine (tested against the code for all 30 pairs of states);
  constraints cap refunds at the captured amount and allow one settle call in flight per payment.
- **Races resolve once.** A racing capture and cancel cannot both win, racing refunds stop at the captured amount and
  one request sent eight times at once places one hold; a lease keeps two same-key settle calls from overlapping.
- **Expiry from events.** Tender expires a payment from settle's `settle.pending-transfers` topic, from a capture
  that finds the hold expired, or from a sweep for holds whose event never arrived.
- **Webhooks from an outbox.** Each payment change queues its event in the same transaction. A dispatcher signs it
  (HMAC-SHA256 with a timestamp), retries with exponential backoff for about two days, records every attempt, and
  replays on request. [`verifier/`](verifier) is the sample a merchant copies; the tests check every delivery with it.
- **Two kinds of caller.** Merchants and operators use API keys (a public prefix plus a secret stored only as its
  SHA-256 hash); tender calls settle as an OAuth2 client-credentials client with a cached token.
- **A pinned contract.** Tender never reads settle's database. Integration tests run the released
  `ghcr.io/crowbett/settle:0.2.1` image, with its own Postgres and Kafka, through Testcontainers.
- **One trace end to end.** OpenTelemetry follows a payment from the merchant's request through tender, settle and
  settle's Kafka event back to tender; a test and CI's compose run (in Jaeger) both check every hop is in the trace.

## API

| Call | Caller | Notes |
|---|---|---|
| `POST /api/v1/merchants`, `POST /api/v1/customers`, `GET /api/v1/customers/{id}` | operator | a merchant comes with its API key |
| `POST /api/v1/payments` | merchant | `customerId` (wallet) or `card` (provider token), `amount`, `currency` |
| `POST /api/v1/payments/{id}/capture`, `/cancel`, `/refunds` | merchant | capture takes an optional smaller `amount` |
| `GET /api/v1/payments/{id}`, `GET /api/v1/payments/{id}/refunds` | merchant | |
| `PUT`/`GET /api/v1/webhook-endpoint` | merchant | registering returns the signing secret, once |
| `GET /api/v1/webhook-events`, `/{id}`; `POST /api/v1/webhook-events/{id}/replay` | merchant | attempts per event |
| `POST /api/v1/provider/callbacks` | card provider | no key: a `Cardsim-Signature` HMAC, within five minutes |

Every `POST` that changes a payment needs an `Idempotency-Key`; repeating it returns the first result with
`Idempotent-Replayed: true`, or `409 request-in-progress` while the first is still waiting for settle. Errors are
RFC 9457 problem details. Amounts are integers in minor units.

## Run it

Needs JDK 25 (`mise install`) and Docker. Wallets are funded from outside tender, by another settle client.

```sh
./gradlew bootBuildImage :simulator:bootBuildImage && docker compose --profile stack up -d
scripts/trace-check.sh  # one payment: tender :8081 -> settle 0.2.1 :8080 -> Kafka -> tender; Jaeger on :16686
```

## Test it

`./gradlew check` runs formatting, Error Prone + NullAway, Modulith's module boundaries and the integration tests.
Each money, concurrency, recovery and signature guarantee above was also proven by breaking the code once.
