-- Settlement: the card provider pays tender for captures, less refunds and its fees, in settlement files. Tender
-- imports each file once, matches its lines to the captures and refunds it recorded, and posts what the file paid into
-- the clearing account in settle. What does not match is kept as a discrepancy for an operator.

-- Tender's SYSTEM accounts in settle for settlement, per currency: NETWORK stands for the card network paying tender
-- (it goes negative as money arrives), FEES for the provider's fees tender has paid.
create table settlement_account (
    currency          varchar(3)  not null check (currency ~ '^[A-Z]{3}$'),
    purpose           varchar(16) not null check (purpose in ('NETWORK', 'FEES')),
    settle_account_id uuid        not null unique,
    created_at        timestamptz not null,
    primary key (currency, purpose)
);

-- A file as the provider listed it, with its control totals. A file is POSTING from the transaction that imports it
-- until settle has recorded its postings; attempt_until is the poster's lease, as on payment_operation.
create table settlement_file (
    id                  varchar(100) primary key,
    currency            varchar(3)   not null check (currency ~ '^[A-Z]{3}$'),
    cutoff_at           timestamptz  not null,
    line_count          integer      not null check (line_count >= 0),
    captured            bigint       not null check (captured >= 0),
    refunded            bigint       not null check (refunded >= 0),
    fees                bigint       not null check (fees >= 0),
    net                 bigint       not null,
    state               varchar(16)  not null check (state in ('POSTING', 'POSTED')),
    attempt_until       timestamptz  not null,
    network_transfer_id uuid,
    fee_transfer_id     uuid,
    imported_at         timestamptz  not null,
    posted_at           timestamptz,
    constraint settlement_file_net check (net = captured - refunded - fees),
    constraint settlement_file_posted check ((state = 'POSTED') = (posted_at is not null))
);
create index settlement_file_currency_idx on settlement_file (currency, cutoff_at);
create index settlement_file_posting_idx on settlement_file (attempt_until) where state = 'POSTING';

-- Every card capture and refund that moved money in settle, by the provider's id for it (the authorisation for a
-- capture, the refund for a refund), until a file settles it. Written in the transaction that records the operation.
create table settlement_item (
    type               varchar(8)   not null check (type in ('CAPTURE', 'REFUND')),
    provider_reference varchar(100) not null,
    payment_id         uuid         not null references payment (id),
    merchant_id        uuid         not null references merchant (id),
    amount             bigint       not null check (amount > 0),
    currency           varchar(3)   not null check (currency ~ '^[A-Z]{3}$'),
    recorded_at        timestamptz  not null,
    settled_by         varchar(100) references settlement_file (id),
    primary key (type, provider_reference)
);
create index settlement_item_unsettled_idx on settlement_item (currency, recorded_at) where settled_by is null;

-- Card captures and refunds from before settlement existed are waiting for a file too.
insert into settlement_item (type, provider_reference, payment_id, merchant_id, amount, currency, recorded_at)
select o.kind, o.provider_reference, o.payment_id, o.merchant_id, o.amount, p.currency, o.completed_at
from payment_operation o join payment p on p.id = o.payment_id
where p.method = 'CARD' and o.kind in ('CAPTURE', 'REFUND') and o.state = 'SUCCEEDED';

-- A file's lines as the provider sent them, and what each matched: the item it settled, one it misstated, one already
-- settled (a repeat), or nothing tender recorded.
create table settlement_line (
    file_id          varchar(100) not null references settlement_file (id),
    line_number      integer      not null check (line_number > 0),
    type             varchar(8)   not null check (type in ('CAPTURE', 'REFUND')),
    authorization_id varchar(100) not null,
    refund_id        varchar(100),
    amount           bigint       not null check (amount > 0),
    fee              bigint       not null check (fee >= 0),
    occurred_at      timestamptz  not null,
    outcome          varchar(16)  not null check (outcome in ('MATCHED', 'MISSTATED', 'DUPLICATE', 'UNKNOWN')),
    primary key (file_id, line_number),
    constraint settlement_line_refund_id check ((type = 'REFUND') = (refund_id is not null))
);

-- What a line that did not match leaves in clearing beyond tender's records: difference is the amount, signed as it
-- moved clearing (positive for money the provider paid that tender cannot account for).
create table settlement_discrepancy (
    id                 uuid         primary key,
    kind               varchar(16)  not null check (kind in ('MISSTATED', 'DUPLICATE', 'UNKNOWN')),
    currency           varchar(3)   not null check (currency ~ '^[A-Z]{3}$'),
    file_id            varchar(100) not null,
    line_number        integer      not null,
    type               varchar(8)   not null check (type in ('CAPTURE', 'REFUND')),
    provider_reference varchar(100) not null,
    payment_id         uuid         references payment (id),
    difference         bigint       not null check (difference <> 0),
    state              varchar(16)  not null check (state in ('OPEN')),
    opened_at          timestamptz  not null,
    foreign key (file_id, line_number) references settlement_line (file_id, line_number)
);
create index settlement_discrepancy_open_idx on settlement_discrepancy (currency) where state = 'OPEN';
