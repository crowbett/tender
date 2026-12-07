# tender

A payment gateway in front of [settle](https://github.com/crowbett/settle), the double-entry ledger it uses as its book
of record. Merchants authorise, capture, cancel and refund payments through tender; settle holds and moves the money.

**Status:** T1 (wallet payments) and T2 (card payments) are done; T3 is next. Plan: [docs/roadmap.md](docs/roadmap.md).

## What it shows

- **Payments on holds.** Authorising places a pending transfer in settle from the customer's wallet to the merchant,
  with a timeout; capturing posts it, in full or in part; cancelling voids it; refunds are transfers back.
- **Cards through a provider.** A card payment is authorised, captured, voided and refunded at a card provider (a
  simulator in this repo, run as a container); captured money reaches the merchant in settle from a clearing account.
  Calls are retried with their key behind a circuit breaker, and one that timed out is looked up before tender
  decides anything, so a card is never charged twice. The provider's callbacks are HMAC-signed with a timestamp;
  tender refuses forged or stale ones, applies each once, and only ever moves a payment forward.
- **A saga that moves money once.** Every settle call is recorded before it is made, with an idempotency key derived
  from the merchant's. If tender dies between settle's answer and its own commit, a recovery job, or the merchant
  retrying with the same key, repeats the call and settle replays its first answer.
- **The database agrees.** A Postgres trigger enforces the payment state machine (a test checks it allows exactly the
  transitions the code allows, for all 30 pairs of states), refunds can never exceed the captured amount (check
  constraint), and a payment has at most one settle call in flight (partial unique index).
- **Races resolve once.** A racing capture and cancel cannot both win, racing refunds stop at the captured amount and
  one request sent eight times at once places one hold. The row lock and the in-flight index each suffice alone; a
  lease on each operation keeps two same-key settle calls from running at once.
- **Expiry from events.** Tender consumes settle's `settle.pending-transfers` topic and expires a payment when its hold
  expires; a capture that reaches an expired hold first is refused and expires the payment too, and a sweep catches
  holds whose event never arrived.
- **Two kinds of caller.** Merchants and operators use API keys (a public prefix plus a secret stored only as its
  SHA-256 hash); tender calls settle as an OAuth2 client-credentials client with a cached token.
- **A pinned contract.** Tender never reads settle's database. Integration tests run the released
  `ghcr.io/crowbett/settle:0.2.1` image, with its own Postgres and Kafka, through Testcontainers.

## API

| Call | Caller | Notes |
|---|---|---|
| `POST /api/v1/merchants`, `POST /api/v1/customers`, `GET /api/v1/customers/{id}` | operator | a merchant comes with its API key |
| `POST /api/v1/payments` | merchant | `customerId` (wallet) or `card` (provider token), `amount`, `currency` |
| `POST /api/v1/payments/{id}/capture`, `/cancel`, `/refunds` | merchant | capture takes an optional smaller `amount` |
| `GET /api/v1/payments/{id}`, `GET /api/v1/payments/{id}/refunds` | merchant | |
| `POST /api/v1/provider/callbacks` | card provider | no key: a `Cardsim-Signature` HMAC, within five minutes |

Every `POST` that changes a payment needs an `Idempotency-Key`; repeating it returns the first result with
`Idempotent-Replayed: true`, or `409 request-in-progress` while the first is still waiting for settle. Errors are
RFC 9457 problem details. Amounts are integers in minor units.

## Run it

Needs JDK 25 (`mise install`) and Docker. Wallets are funded from outside tender, by another settle client.

```sh
./gradlew bootTestRun   # tender on :8081; settle 0.2.1, the card simulator, Postgres and Kafka in containers
curl -X POST localhost:8081/api/v1/merchants -H 'Authorization: Bearer tk_demooperator_demo-operator-secret' \
  -H 'Content-Type: application/json' -d '{"name":"shop","currency":"USD"}'
```

## Test it

`./gradlew check` runs formatting, Error Prone + NullAway, Spring Modulith's module boundaries and the integration
tests against the pinned settle image. Each money, concurrency and recovery guarantee above was also checked by
breaking the code once and watching its test fail.
