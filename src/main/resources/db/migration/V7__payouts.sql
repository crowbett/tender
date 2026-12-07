-- Tender's SYSTEM account in settle that merchants are paid out to, per currency: money leaving the ledger for the
-- merchant's bank.
create table payout_account (
    currency          varchar(3)  primary key check (currency ~ '^[A-Z]{3}$'),
    settle_account_id uuid        not null unique,
    created_at        timestamptz not null
);

-- A payout is recorded PENDING, leased to whoever makes its settle transfer, before the call; the transfer's key is
-- derived from its id, so recovery repeating it moves money once. Settle refusing it (a refund spent the money first)
-- makes it FAILED, and the next run computes the merchant's payout again.
create table payout (
    id                 uuid         primary key,
    merchant_id        uuid         not null references merchant (id),
    currency           varchar(3)   not null check (currency ~ '^[A-Z]{3}$'),
    payout_date        date         not null,
    amount             bigint       not null check (amount > 0),
    state              varchar(8)   not null check (state in ('PENDING', 'PAID', 'FAILED')),
    attempt_until      timestamptz  not null,
    settle_transfer_id uuid,
    failure            varchar(200),
    created_at         timestamptz  not null,
    completed_at       timestamptz,
    constraint payout_outcome check (
        (state = 'PENDING' and completed_at is null and settle_transfer_id is null and failure is null)
        or (state = 'PAID' and completed_at is not null and settle_transfer_id is not null and failure is null)
        or (state = 'FAILED' and completed_at is not null and settle_transfer_id is null and failure is not null))
);
-- At most one payout per merchant per day, whoever runs it: a failed one makes way for the next run's.
create unique index payout_once_a_day on payout (merchant_id, payout_date) where state <> 'FAILED';
create index payout_pending_idx on payout (attempt_until) where state = 'PENDING';
create index payout_merchant_idx on payout (merchant_id, created_at);

-- A merchant's captures no file has settled yet, which a payout holds back.
create index settlement_item_unsettled_merchant_idx on settlement_item (merchant_id)
    where type = 'CAPTURE' and settled_by is null and written_off_at is null;
