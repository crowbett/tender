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

## T1: wallet payments and the payment lifecycle (needs settle v0.2.0, its M5)
- [ ] Merchants and customers are mapped to settle accounts.
- [ ] A payment is a state machine (authorized, captured, voided, expired, declined), with refunds as separate records.
  Transitions are enforced in code and by a Postgres trigger, as settle guards its own invariants.
- [ ] Authorising places a pending transfer in settle from customer to merchant, with a timeout. Capturing posts it,
  in full or in part, and cancelling voids it.
- [ ] Idempotency end to end: every mutating merchant call takes an `Idempotency-Key`, and each settle call uses a key
  derived from it, so a retry at any layer moves money once.
- [ ] Crash recovery: tender records its intent before calling settle, and a recovery job resumes payments stuck
  between steps by repeating the settle call with the same key.
- [ ] Refunds after capture, each a settle transfer from merchant to customer. The total refunded can never exceed
  the amount captured (Postgres constraint).
- [ ] Done when: tests cover every legal and illegal transition, racing capture and cancel, partial capture, refund
  caps, and a process that fails between settle's answer and tender's commit yet still moves the money once.

## T2: card payments through a simulated provider
- [ ] A provider simulator, a small app in this repo run as its own container, that authorises, captures and refunds
  cards and can be told to be slow, fail, time out after acting, or call back twice.
- [ ] Unknown outcomes: after a timeout tender asks the provider for the payment's status before deciding, and never
  charges twice.
- [ ] Provider callbacks are HMAC-signed with a timestamp (replay window), deduplicated, and applied in state order
  even when they arrive out of order.
- [ ] Captured card money is posted in settle from a card clearing account to the merchant.
- [ ] Timeouts, retries with backoff and a circuit breaker on provider calls (Resilience4j), each failure mode tested.

## T3: merchant webhooks
- [ ] Payment events reach merchant endpoints from a transactional outbox: HMAC-SHA256 signed with a timestamp,
  retried with exponential backoff, recorded per attempt and replayable on request.
- [ ] Done when: an endpoint that fails, times out or is slow still receives every event at least once, and the
  verification sample rejects a tampered body or a stale timestamp.

## T4: both services together
- [ ] A compose file runs tender, settle, the provider simulator, Postgres and Kafka.
- [ ] One trace follows a payment from the merchant's request through tender, settle and Kafka.
- [ ] A Gatling test of authorise-and-capture across both services; record measured numbers with hardware and method.
