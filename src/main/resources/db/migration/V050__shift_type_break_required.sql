-- V050: a shift type can be marked as not needing a statutory break (Barnet feedback, 2026-12-14).
-- Templates of a working type over 6 hours worked must have a 20-minute break before they save
-- (V045, ShiftTemplateRules). Where staff take compensatory rest instead, such as on waking nights
-- in care, the type can be switched to "no break required" on the Shift Types screen and its
-- templates then save without a break. Every type starts as needing a break: switching one off is
-- an HR decision, so nothing changes until someone does.
BEGIN;

ALTER TABLE shift_type ADD COLUMN IF NOT EXISTS break_required boolean NOT NULL DEFAULT true;

COMMIT;
