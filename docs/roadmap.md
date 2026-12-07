# Roadmap

Tender is a payment gateway; settle is its ledger. The bar is settle's: Java 25 and Spring Boot 4.2, every guarantee
proven by a test that fails when the code is broken, and performance numbers only when measured.

## Decisions
- **Separate service, separate repo.** Tender reaches settle only through its HTTP API (a Spring HTTP interface
  client) and its Kafka events, never its database. Tender owns payment state in its own Postgres database; settle
  owns money.
- **Settle is pinned.** Integration tests run `ghcr.io/crowbett/settle:<version>` with Testcontainers, so bumping the
  pin is the contract check. Consumer-driven contracts (Pact) were rejected: they need a broker both repos can reach.
- **Two kinds of caller.** Merchants use API keys: a public prefix plus a secret stored only as a SHA-256 hash, scoped
  and rotatable, the usual shape for a payments API. Tender itself is an OAuth2 client-credentials client of settle,
  with tokens cached until they expire.
- **Settlement files without Spring Batch.** A file is imported in one transaction keyed by the provider's file id, and
  its settle postings follow the operation pattern (recorded first, keyed, finished by recovery). Batch's chunked
  restarts would only matter for files too large for one transaction.

## T1: wallet payments and the payment lifecycle (done; runs on settle v0.2.1)
- [x] Merchants and customers are mapped to settle accounts.
- [x] A payment is a state machine (authorized, captured, voided, expired, declined), with refunds as separate records.
  Transitions are enforced in code and by a Postgres trigger, as settle guards its own invariants.
- [x] Authorising places a pending transfer in settle from customer to merchant, with a timeout. Capturing posts it,
  in full or in part, and cancelling voids it.
- [x] Idempotency end to end: every mutating merchant call takes an `Idempotency-Key`, and each settle call uses a key
  derived from it, so a retry at any layer moves money once.
- [x] Crash recovery: tender records its intent before calling settle, and a recovery job resumes payments stuck
  between steps by repeating the settle call with the same key.
- [x] Refunds after capture, each a settle transfer from merchant to customer. The total refunded can never exceed
  the amount captured (Postgres constraint).
- [x] Expiry: settle's `settle.pending-transfers` events expire payments, and a sweep expires any authorised payment
  whose hold outlived its timeout with no settle call in flight, in case the event never arrived.
- [x] One settle call per operation at a time: a lease on the operation. Settle 0.2.0 could refuse, rather than
  replay, a second call with the same key while the first was running; tender found it and settle 0.2.1 fixed it, but
  tender keeps its own guarantee. Duplicates get `409 request-in-progress`.
- [x] Done when: tests cover every legal and illegal transition, racing capture and cancel, partial capture, refund
  caps, and a process that fails between settle's answer and tender's commit yet still moves the money once.

## T2: card payments through a simulated provider
- [x] A provider simulator, a small app in this repo run as its own container, that authorises, captures and refunds
  cards and can be told to be slow, fail, time out after acting, or call back twice.
- [x] Unknown outcomes: after a timeout tender asks the provider for the payment's status before deciding, and never
  charges twice.
- [x] Provider callbacks are HMAC-signed with a timestamp (replay window), deduplicated, and applied in state order
  even when they arrive out of order.
- [x] Captured card money is posted in settle from a card clearing account to the merchant.
- [x] Timeouts, retries with backoff and a circuit breaker on provider calls (Resilience4j), each failure mode tested.

## T3: merchant webhooks
- [x] Payment events reach merchant endpoints from a transactional outbox: HMAC-SHA256 signed with a timestamp,
  retried with exponential backoff, recorded per attempt and replayable on request.
- [x] Done when: an endpoint that fails, times out or is slow still receives every event at least once, and the
  verification sample rejects a tampered body or a stale timestamp.

## T4: both services together
- [x] A compose file runs tender, settle, the provider simulator, Postgres and Kafka.
- [x] One trace follows a payment from the merchant's request through tender, settle and Kafka.
- [x] A Gatling test of authorise-and-capture across both services; record measured numbers with hardware and method.

## Hardening after T4
- [x] Settle cut off mid-operation (a Toxiproxy proxy in tests): a wallet authorisation, and a card capture whose
  merchant credit gets no answer after the card was charged, both finish once by recovery.
- [x] Webhooks go only to public addresses, checked at registration and inside the DNS lookup each delivery's
  connection uses, so a name that turns private after the check (DNS rebinding) is refused too.
- [x] Least privilege at settle: tender opens clearing accounts with settle 0.3.0's `accounts:system`, not `admin`.
- [x] Load measured again on settle 0.3.0: throughput levels off near 380 payments/s from 32 clients. Not hot merchant
  rows (100 merchants instead of 10 changed little) nor settle's connection pool (20 instead of 10 changed nothing);
  the machine is near its 12 cores, and Postgres commits are part of it (synchronous commit off gave ~19% more).

## v0.1.1: first release (done)
- [x] A `v*` tag runs the gate, smoke-tests the image natively on amd64 and arm64 (a traced payment through the
  compose stack) and publishes `ghcr.io/crowbett/tender:<version>`. A `v0.1.0` attempt published nothing (its
  build also ran the simulator's image build under the same name, and the two collided), so its tag was removed.

## T5: settlement, reconciliation and payouts
Card money reaches tender days after capture, less the provider's fees, in a settlement file. Until then the merchant's
balance in settle is backed only by the clearing account's claim on the network. T5 closes that loop.
- [x] The simulator settles: it cuts a settlement file per currency (each capture and refund once, with the provider's
  fee per capture) and serves it over its API, with control totals. Per card it can leave a line out until the next
  file, misstate its amount, or repeat it.
- [x] Tender imports each file once, by the provider's file id, and matches every line to the capture or refund it
  recorded. In settle, the network pays the file's net into clearing and a provider-fees account covers the fees, so a
  clean file brings clearing back to what is still unsettled. Fees are tender's cost; merchant pricing is out of scope.
- [x] Anything that does not match becomes a discrepancy for an operator: a line tender never made, a misstated amount,
  a repeated line, or a capture no file has settled by the grace period. A late line closes its own discrepancy; the
  rest are written off to an adjustments account. A reconciliation report shows clearing's balance in settle beside
  what tender's records say it should be.
- [x] Payouts: a scheduled run pays each merchant, once per day, its available balance less card money the network has
  not settled yet, from the merchant's settle account to a payouts account. A payout is recorded before its settle call
  and keyed from its id; one that settle refuses (a refund got there first) fails and the next run recomputes it. A
  `payout.paid` webhook tells the merchant.
- [x] Done when: tests show a clean file leaves the report at zero difference, importing a file again changes nothing,
  a file posted while settle is cut off finishes once by recovery, each discrepancy kind is found and resolved, and a
  payout never runs twice nor pays out unsettled card money.

## v0.2.0: settlement and payouts (done)
- [x] T5 released as `ghcr.io/crowbett/tender:0.2.0` (amd64, arm64), still on settle 0.3.0; its API only adds calls and
  fields, and the webhook body adds a `payout` member for `payout.paid`.
