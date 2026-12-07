-- Every callback event the card provider sent that tender accepted, by the provider's event id. An event is recorded
-- in the transaction that applies it, so a repeat of it, which providers send freely, is acknowledged and not applied
-- twice.
create table provider_event (
    id          varchar(100) primary key,
    type        varchar(64)  not null,
    received_at timestamptz  not null
);
