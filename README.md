# tender

A payment gateway in front of [settle](https://github.com/crowbett/settle), the double-entry ledger it uses as its book
of record. Merchants authorise, capture, cancel and refund payments through tender; settle holds and moves the money.

**Status: planned.** The build, gate and CI are in place, with no payment code yet. The plan of record is
[docs/roadmap.md](docs/roadmap.md).

What it is meant to show, on top of what settle already proves:

- **A saga across two services.** Tender records its intent, calls settle with derived idempotency keys and recovers a
  payment left half-done by a crash, so money moves once even when a process dies between steps.
- **An unreliable provider.** Card payments go through a simulated provider that can be slow, fail, time out after
  acting or call back twice; a timeout is treated as an unknown outcome, never as a decline.
- **Webhooks merchants can trust.** Signed, retried, logged per attempt and replayable.
- **Versioned contracts.** Integration tests run against a pinned `ghcr.io/crowbett/settle` release.
