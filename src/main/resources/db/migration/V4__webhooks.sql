-- Where each merchant wants its payment events, and the secret tender signs them with. The secret is kept readable
-- because tender needs it to sign; the merchant sees it only when it registers or rotates the endpoint.
create table webhook_endpoint (
    merchant_id uuid primary key references merchant (id),
    url         varchar(2048) not null,
    secret      varchar(100)  not null,
    created_at  timestamptz   not null,
    updated_at  timestamptz   not null
);

-- The outbox: one row per event for a merchant with an endpoint, written in the transaction that changed the payment,
-- so an event exists exactly when its change committed. The body is stored as it will be signed and sent, so a replay
-- sends the same bytes. A dispatcher claims due rows (claimed_by, with next_attempt_at as the lease), delivers them and
-- records the outcome; DELIVERED and FAILED rows go back to PENDING when the merchant asks for a replay.
create table webhook_event (
    id              uuid primary key,
    merchant_id     uuid         not null references merchant (id),
    type            varchar(64)  not null,
    payload         text         not null,
    status          varchar(16)  not null default 'PENDING',
    attempts        integer      not null default 0,
    next_attempt_at timestamptz  not null,
    claimed_by      uuid,
    delivered_at    timestamptz,
    created_at      timestamptz  not null,
    constraint webhook_event_status check (status in ('PENDING', 'DELIVERED', 'FAILED')),
    constraint webhook_event_attempts check (attempts >= 0),
    constraint webhook_event_delivered_when check ((status = 'DELIVERED') = (delivered_at is not null))
);

-- The dispatcher's query: due events, oldest first.
create index webhook_event_due on webhook_event (next_attempt_at) where status = 'PENDING';
create index webhook_event_by_merchant on webhook_event (merchant_id, created_at desc);

-- Every delivery attempt, append-only: what the endpoint answered, or why it could not.
create table webhook_attempt (
    id           uuid primary key,
    event_id     uuid         not null references webhook_event (id),
    attempted_at timestamptz  not null,
    duration_ms  bigint       not null,
    status_code  integer,
    error        varchar(200),
    -- An endpoint that answered has a status code; one that did not has the reason.
    constraint webhook_attempt_outcome check ((status_code is null) <> (error is null))
);

create index webhook_attempt_by_event on webhook_attempt (event_id, attempted_at);

create function reject_webhook_attempt_change() returns trigger language plpgsql as $$
begin
    raise exception 'webhook_attempt is append-only';
end;
$$;

create trigger webhook_attempt_append_only
    before update or delete on webhook_attempt
    for each row execute function reject_webhook_attempt_change();
