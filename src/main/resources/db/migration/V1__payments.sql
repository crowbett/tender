-- Tender's own records. Settle holds and moves the money; tender keeps who is paying whom, each payment's state, and
-- the intent behind every settle call, so a payment left half-done by a crash can be finished with the same keys.

-- Merchants and wallet customers, each mapped to an account in settle that tender's settle client owns.
create table merchant (
    id                uuid         primary key,
    name              varchar(100) not null check (name <> ''),
    currency          varchar(3)   not null check (currency ~ '^[A-Z]{3}$'),
    settle_account_id uuid         not null unique,
    created_at        timestamptz  not null
);

create table customer (
    id                uuid         primary key,
    name              varchar(100) not null check (name <> ''),
    currency          varchar(3)   not null check (currency ~ '^[A-Z]{3}$'),
    settle_account_id uuid         not null unique,
    created_at        timestamptz  not null
);

-- API keys: a public prefix to find the key and a secret kept only as its SHA-256 hash. A merchant key acts for its
-- merchant; a key without a merchant is an operator key, which manages merchants and customers.
create table api_key (
    id          uuid        primary key,
    prefix      varchar(16) not null unique,
    secret_hash bytea       not null check (length(secret_hash) = 32),
    merchant_id uuid        references merchant (id),
    created_at  timestamptz not null,
    revoked_at  timestamptz
);

-- A payment moves from AUTHORIZING to AUTHORIZED or DECLINED, and from AUTHORIZED to CAPTURED, VOIDED or EXPIRED.
-- Refunds are separate records; refunded_amount is their running total and can never exceed the captured amount.
create table payment (
    id                uuid         primary key,
    merchant_id       uuid         not null references merchant (id),
    customer_id       uuid         not null references customer (id),
    amount            bigint       not null check (amount > 0),
    currency          varchar(3)   not null check (currency ~ '^[A-Z]{3}$'),
    status            varchar(16)  not null
        check (status in ('AUTHORIZING', 'AUTHORIZED', 'DECLINED', 'CAPTURED', 'VOIDED', 'EXPIRED')),
    timeout_seconds   bigint       not null check (timeout_seconds > 0),
    settle_pending_id uuid         unique,
    expires_at        timestamptz,
    decline_reason    varchar(64),
    captured_amount   bigint       not null default 0 check (captured_amount >= 0 and captured_amount <= amount),
    refunded_amount   bigint       not null default 0 check (refunded_amount >= 0),
    created_at        timestamptz  not null,
    updated_at        timestamptz  not null,
    constraint payment_refunds_within_capture check (refunded_amount <= captured_amount),
    constraint payment_captured_only_when_captured check ((status = 'CAPTURED') = (captured_amount > 0)),
    constraint payment_hold_known_once_authorized
        check (status in ('AUTHORIZING', 'DECLINED') or (settle_pending_id is not null and expires_at is not null))
);
create index payment_merchant_idx on payment (merchant_id, created_at);
create index payment_authorized_expiry_idx on payment (expires_at) where status = 'AUTHORIZED';

-- Postgres enforces the lifecycle too, as settle guards its own invariants: a payment can only move along an edge of
-- the state machine, and its identity, amount and hold never change once set.
create function assert_payment_transition() returns trigger language plpgsql as $$
begin
    if new.id <> old.id or new.merchant_id <> old.merchant_id or new.customer_id <> old.customer_id
       or new.amount <> old.amount or new.currency <> old.currency or new.timeout_seconds <> old.timeout_seconds
       or new.created_at <> old.created_at
       or (old.settle_pending_id is not null and new.settle_pending_id is distinct from old.settle_pending_id) then
        raise exception 'payment % cannot change what it is', old.id using errcode = 'check_violation';
    end if;
    if new.captured_amount <> old.captured_amount and old.status <> 'AUTHORIZED' then
        raise exception 'payment % can only be captured once', old.id using errcode = 'check_violation';
    end if;
    if new.refunded_amount <> old.refunded_amount and old.status <> 'CAPTURED' then
        raise exception 'payment % refunds only once captured', old.id using errcode = 'check_violation';
    end if;
    if new.status <> old.status and not (
           (old.status = 'AUTHORIZING' and new.status in ('AUTHORIZED', 'DECLINED'))
        or (old.status = 'AUTHORIZED' and new.status in ('CAPTURED', 'VOIDED', 'EXPIRED'))) then
        raise exception 'payment % cannot move from % to %', old.id, old.status, new.status
            using errcode = 'check_violation';
    end if;
    return new;
end
$$;

create trigger payment_transition before update on payment
    for each row execute function assert_payment_transition();

create function reject_payment_delete() returns trigger language plpgsql as $$
begin
    raise exception 'payments are never deleted' using errcode = 'check_violation';
end
$$;

create trigger payment_never_deleted before delete on payment
    for each row execute function reject_payment_delete();

create function assert_new_payment_authorizing() returns trigger language plpgsql as $$
begin
    if new.status <> 'AUTHORIZING' or new.captured_amount <> 0 or new.refunded_amount <> 0 then
        raise exception 'payment % must start AUTHORIZING with nothing captured', new.id
            using errcode = 'check_violation';
    end if;
    return new;
end
$$;

create trigger payment_starts_authorizing before insert on payment
    for each row execute function assert_new_payment_authorizing();

-- Each settle call a payment needs, recorded before the call is made: what it does, the idempotency key settle will
-- see, and how it ended. A payment has at most one call in flight, so a racing capture and cancel cannot both start;
-- the recovery job repeats calls still PENDING with the same key, which settle answers by replaying. The merchant's
-- own idempotency key names one operation, so a retried request finds the first one instead of starting another.
-- attempt_until is a lease: whoever is making the settle call holds it, so two calls with one key never run at once
-- (settle answers the second with a refusal, not a replay, while the first is still running).
create table payment_operation (
    id              uuid         primary key,
    payment_id      uuid         not null references payment (id),
    merchant_id     uuid         not null references merchant (id),
    kind            varchar(16)  not null check (kind in ('AUTHORIZE', 'CAPTURE', 'VOID', 'REFUND')),
    amount          bigint       not null check (amount > 0),
    settle_key      varchar(100) not null unique,
    state           varchar(16)  not null check (state in ('PENDING', 'SUCCEEDED', 'FAILED')),
    idempotency_key varchar(255) not null,
    request_hash    varchar(64)  not null,
    settle_transfer_id uuid,
    failure         varchar(64),
    attempt_until   timestamptz  not null,
    created_at      timestamptz  not null,
    completed_at    timestamptz,
    unique (merchant_id, idempotency_key),
    constraint payment_operation_outcome check (
        (state = 'PENDING' and completed_at is null and settle_transfer_id is null and failure is null)
        or (state = 'SUCCEEDED' and completed_at is not null and settle_transfer_id is not null and failure is null)
        or (state = 'FAILED' and completed_at is not null and failure is not null))
);
create unique index payment_operation_one_in_flight on payment_operation (payment_id) where state = 'PENDING';
create index payment_operation_pending_idx on payment_operation (attempt_until) where state = 'PENDING';

-- Refunds after capture: each one a settle transfer from merchant to customer, made by the REFUND operation with the
-- same id, whose state is the refund's. Every refund not FAILED counts towards payment.refunded_amount.
create table refund (
    id         uuid        primary key references payment_operation (id),
    payment_id uuid        not null references payment (id),
    amount     bigint      not null check (amount > 0),
    created_at timestamptz not null
);
create index refund_payment_idx on refund (payment_id);
