-- Discrepancies an operator can close. A capture or refund no file has settled by the grace period after a file's cutoff
-- is MISSING; a late line settling it resolves that, as tender recording a capture after a file listed it resolves the
-- UNKNOWN line. Anything else is written off to an adjustments account: WRITING_OFF from before the settle transfer
-- until it is recorded, so a late line never settles what is being written off.

alter table settlement_account drop constraint settlement_account_purpose_check;
alter table settlement_account add constraint settlement_account_purpose_check
    check (purpose in ('NETWORK', 'FEES', 'ADJUSTMENTS'));

-- A MISSING capture or refund written off no longer waits for a file.
alter table settlement_item add column written_off_at timestamptz;
drop index settlement_item_unsettled_idx;
create index settlement_item_unsettled_idx on settlement_item (currency, recorded_at)
    where settled_by is null and written_off_at is null;

-- amount is what the line, or for MISSING the capture or refund, says; difference stays what a line moved clearing
-- beyond tender's records, which for MISSING is nothing: its item is still counted as unsettled.
alter table settlement_discrepancy alter column file_id drop not null;
alter table settlement_discrepancy alter column line_number drop not null;
alter table settlement_discrepancy add column amount bigint;
update settlement_discrepancy d set amount = l.amount
from settlement_line l
where l.file_id = d.file_id and l.line_number = d.line_number;
alter table settlement_discrepancy alter column amount set not null;
alter table settlement_discrepancy add constraint settlement_discrepancy_amount_check check (amount > 0);
alter table settlement_discrepancy add column closed_at timestamptz;
alter table settlement_discrepancy add column write_off_transfer_id uuid;
-- The lease of whoever is making a write-off's settle transfer; recovery takes over once it runs out.
alter table settlement_discrepancy add column attempt_until timestamptz;
alter table settlement_discrepancy add constraint settlement_discrepancy_attempt_check
    check (state <> 'WRITING_OFF' or attempt_until is not null);

alter table settlement_discrepancy drop constraint settlement_discrepancy_kind_check;
alter table settlement_discrepancy add constraint settlement_discrepancy_kind_check
    check (kind in ('MISSTATED', 'DUPLICATE', 'UNKNOWN', 'MISSING'));
alter table settlement_discrepancy drop constraint settlement_discrepancy_state_check;
alter table settlement_discrepancy add constraint settlement_discrepancy_state_check
    check (state in ('OPEN', 'WRITING_OFF', 'WRITTEN_OFF', 'RESOLVED'));
alter table settlement_discrepancy drop constraint settlement_discrepancy_difference_check;
alter table settlement_discrepancy add constraint settlement_discrepancy_difference_check
    check ((kind = 'MISSING') = (difference = 0));
alter table settlement_discrepancy add constraint settlement_discrepancy_line_check
    check ((kind = 'MISSING') = (file_id is null and line_number is null));
alter table settlement_discrepancy add constraint settlement_discrepancy_closed_check
    check ((state in ('WRITTEN_OFF', 'RESOLVED')) = (closed_at is not null));
alter table settlement_discrepancy add constraint settlement_discrepancy_written_off_check
    check ((state = 'WRITTEN_OFF') = (write_off_transfer_id is not null));

-- One MISSING discrepancy at a time per capture or refund.
create unique index settlement_discrepancy_one_missing on settlement_discrepancy (type, provider_reference)
    where kind = 'MISSING' and state in ('OPEN', 'WRITING_OFF');

drop index settlement_discrepancy_open_idx;
create index settlement_discrepancy_open_idx on settlement_discrepancy (currency)
    where state in ('OPEN', 'WRITING_OFF');
create index settlement_discrepancy_writing_off_idx on settlement_discrepancy (attempt_until)
    where state = 'WRITING_OFF';
