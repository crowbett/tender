-- Card payments. A payment is now paid by a wallet (a settle hold, as before) or by a card through the provider. For a
-- card, the provider authorises, captures, voids and refunds; settle records the money as it reaches the merchant,
-- from a clearing account per currency that stands for what the card network owes tender.

alter table payment add column method varchar(8) not null default 'WALLET' check (method in ('WALLET', 'CARD'));
alter table payment alter column method drop default;
alter table payment alter column customer_id drop not null;
-- A token the provider issued for the card; tender never sees the card number.
alter table payment add column card_token varchar(100);
alter table payment add column provider_authorization_id varchar(100) unique;
alter table payment add constraint payment_paid_by_one
    check ((method = 'WALLET' and customer_id is not null and card_token is null)
        or (method = 'CARD' and customer_id is null and card_token is not null));

alter table payment drop constraint payment_hold_known_once_authorized;
alter table payment add constraint payment_hold_known_once_authorized
    check (status in ('AUTHORIZING', 'DECLINED')
        or (expires_at is not null
            and ((method = 'WALLET' and settle_pending_id is not null)
                or (method = 'CARD' and provider_authorization_id is not null))));

-- The lifecycle rules of V1, now also keeping a payment's method, card and provider authorisation fixed once set.
create or replace function assert_payment_transition() returns trigger language plpgsql as $$
begin
    if new.id <> old.id or new.merchant_id <> old.merchant_id or new.method <> old.method
       or new.customer_id is distinct from old.customer_id or new.card_token is distinct from old.card_token
       or new.amount <> old.amount or new.currency <> old.currency or new.timeout_seconds <> old.timeout_seconds
       or new.created_at <> old.created_at
       or (old.settle_pending_id is not null and new.settle_pending_id is distinct from old.settle_pending_id)
       or (old.provider_authorization_id is not null
           and new.provider_authorization_id is distinct from old.provider_authorization_id) then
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

-- What the provider called an operation's result (an authorisation or refund id). A card operation may succeed with
-- no settle transfer (an authorisation or void), so success needs one or the other.
alter table payment_operation add column provider_reference varchar(100);
alter table payment_operation drop constraint payment_operation_outcome;
alter table payment_operation add constraint payment_operation_outcome check (
    (state = 'PENDING' and completed_at is null and settle_transfer_id is null and provider_reference is null
        and failure is null)
    or (state = 'SUCCEEDED' and completed_at is not null
        and (settle_transfer_id is not null or provider_reference is not null) and failure is null)
    or (state = 'FAILED' and completed_at is not null and failure is not null));

-- Tender's card clearing account in settle for each currency: a SYSTEM account, which can go negative, debited as
-- captured card money is credited to merchants and credited back by refunds.
create table clearing_account (
    currency          varchar(3)  primary key check (currency ~ '^[A-Z]{3}$'),
    settle_account_id uuid        not null unique,
    created_at        timestamptz not null
);
