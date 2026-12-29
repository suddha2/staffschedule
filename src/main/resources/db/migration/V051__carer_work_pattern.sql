-- V051: carer work patterns (2026-12-22), from the People Planner day and shift-type analysis.
--
-- One row says one thing about when, where or on what a carer works:
--   NEVER  they can't work it. For patterns confirmed by ops or contract.
--   AVOID  they don't normally work it. For patterns People Planner shows but nobody confirmed.
--   USUAL  they normally work it (needs a day):
--            without a location = one of their days. All such rows together are the carer's full
--            list of days: any other day, or a week of the cycle with none, is off-pattern.
--            with a location    = on that day they are at this house (says nothing about other days).
-- Blank day / location / shift_type = any. A row never touches lead shifts unless its shift_type
-- is SHIFT_LEAD, so a lead can be kept off care shifts on some days without losing the lead
-- shifts (employee.restricted_days blocks both).
--
-- status: only CONFIRMED rows reach the solver. SUGGESTED rows are patterns loaded from People
-- Planner that wait on the Work Patterns screen for ops to confirm, change or dismiss.
--
-- Two- and four-week rotas: cycle_weeks 2 or 4 with week_of_cycle. Week 1 is counted from
-- Monday 31 Mar 2025, the first pay period, so week 1..4 = week 1..4 of every pay period and
-- cycle week 1 of 2 = weeks 1 and 3.
--
-- Rules (weights here, not in code). A shift costs at most one of the three soft ones, and each
-- is well below an unfilled shift (1,000,000), so a pattern never leaves a shift empty by itself.
-- While the table is empty all four do nothing.
BEGIN;

CREATE TABLE IF NOT EXISTS carer_work_pattern (
    id            bigserial    PRIMARY KEY,
    employee_id   integer      NOT NULL REFERENCES employee(id) ON DELETE CASCADE,
    strength      varchar(10)  NOT NULL CHECK (strength IN ('NEVER', 'AVOID', 'USUAL')),
    day_of_week   varchar(10)  CHECK (day_of_week IN ('MONDAY','TUESDAY','WEDNESDAY','THURSDAY','FRIDAY','SATURDAY','SUNDAY')),
    cycle_weeks   integer      NOT NULL DEFAULT 1 CHECK (cycle_weeks IN (1, 2, 4)),
    week_of_cycle integer      NOT NULL DEFAULT 1,
    location      varchar(255),            -- live service location (shift_templates.location)
    shift_type    varchar(50),             -- shift_type code
    source        varchar(10)  NOT NULL DEFAULT 'OPS' CHECK (source IN ('PP', 'OPS')),
    valid_from    date,
    valid_to      date,
    status        varchar(10)  NOT NULL DEFAULT 'CONFIRMED' CHECK (status IN ('SUGGESTED', 'CONFIRMED')),
    note          varchar(500),
    created_at    timestamp    NOT NULL DEFAULT now(),
    updated_by    varchar(255),            -- who last confirmed or changed it on the screen
    updated_at    timestamp,
    CHECK (week_of_cycle BETWEEN 1 AND cycle_weeks),
    CHECK (day_of_week IS NOT NULL OR location IS NOT NULL OR shift_type IS NOT NULL),
    CHECK (strength <> 'USUAL' OR (day_of_week IS NOT NULL AND shift_type IS NULL)),
    CHECK (strength <> 'NEVER' OR source = 'OPS')  -- history alone never makes a hard bar
);
-- For a database that had this table before the screen was added.
ALTER TABLE carer_work_pattern
    ADD COLUMN IF NOT EXISTS status     varchar(10) NOT NULL DEFAULT 'CONFIRMED' CHECK (status IN ('SUGGESTED', 'CONFIRMED')),
    ADD COLUMN IF NOT EXISTS updated_by varchar(255),
    ADD COLUMN IF NOT EXISTS updated_at timestamp;
CREATE INDEX IF NOT EXISTS carer_work_pattern_employee ON carer_work_pattern (employee_id);

INSERT INTO constraint_setting (constraint_name, score_weight, constraint_type, enabled, description) VALUES
 ('Carer never works this pattern', 1000, 'HARD', true,
  'Shift matches a NEVER row in carer_work_pattern (confirmed by ops); pins and carry-overs that break it are skipped (V051)'),
 ('Carer does not usually work this', 300000, 'SOFT', true,
  'Per shift matching an AVOID row in carer_work_pattern: a day, or a shift type at a house, the carer does not normally do (V051)'),
 ('Off the carer''s usual days', 150000, 'SOFT', true,
  'Per shift on a day outside the carer''s USUAL days for that week of their rota; carers with none listed are not judged (V051)'),
 ('Away from the usual house for the day', 75000, 'SOFT', true,
  'Per shift elsewhere on a day the carer is normally at a given house (USUAL row with a location) (V051)')
ON CONFLICT (constraint_name) DO UPDATE
   SET score_weight = EXCLUDED.score_weight,
       constraint_type = EXCLUDED.constraint_type,
       enabled = EXCLUDED.enabled,
       description = EXCLUDED.description
 WHERE constraint_setting.description LIKE 'Seeded%' OR constraint_setting.description LIKE '%(V051)%';

COMMIT;
