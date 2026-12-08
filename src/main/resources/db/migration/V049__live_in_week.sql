-- V049: live-in weeks (Hertfordshire feedback on the P9 rota, 2026-12-07). Applies to every
-- region: constraint_setting is global, company-wide standard rules.
--
-- A live-in day is a long day (07:00-22:00) plus its own sleep-in (22:00-07:00) at the same
-- house, nothing else that date. Eddington and Printers (Downstairs) need one carer for the whole
-- week (ops, 4 Dec). People Planner shows those carers going straight on to other shifts after
-- the week (runs of 20-55 days); the rota will not do that.
--
-- Code: RotaConstraintProvider.workRuns / sixOneBreaches / liveInRestBreaches / weeklyMinutes.
--
-- 1. 'Max 6 consecutive working days' keeps its weight. One run of 7 days is allowed: a full
--    live-in week, exactly 7 days in a row, every day a live-in day at one house. 8 or more
--    days, or a 7-day run with any other shift in it, still breaks 6:1.
--
-- 2. New 'Days off after a live-in week' (HARD 1000, one per day worked): the carer has
--    solver_tuning daysOffAfterLiveIn days off straight after a full live-in week (default 2,
--    so a live-in week plus its days off keeps 2 rest days in every 14). 0 = rule off.
--
-- 3. 'Max weekly hours exceeded' (V046) keeps counting sleep-ins, except the sleep-ins of a full
--    live-in week: there the long days count (Eddington 7 x 13 = 91h, Printers (Downstairs)
--    7 x 15 = 105h). A carer doing a live-in week needs a max of at least that.
--
-- Pins and carry-overs are checked against all three before the solve (SolverTrigger).
-- Across the period start: each carer's last days on the previous current rota are loaded as
-- read-only history (PriorShiftHistoryService), so a live-in week ending on the last day of the
-- period still carries its days off into the next period's solve.
BEGIN;

INSERT INTO constraint_setting (constraint_name, score_weight, constraint_type, enabled, description)
VALUES ('Days off after a live-in week', 1000, 'HARD', true,
        'Days worked within solver_tuning daysOffAfterLiveIn days after a full live-in week (7 days of long day + its sleep-in at one house) (V049)')
ON CONFLICT (constraint_name) DO UPDATE
   SET score_weight = EXCLUDED.score_weight,
       constraint_type = EXCLUDED.constraint_type,
       enabled = EXCLUDED.enabled,
       description = EXCLUDED.description;

INSERT INTO solver_tuning (setting_key, int_value, description)
VALUES ('daysOffAfterLiveIn', 2,
        'Days off straight after a full live-in week (7 days of long day + sleep-in at one house); 0 = rule off (V049)')
ON CONFLICT (setting_key) DO UPDATE
   SET description = EXCLUDED.description;

UPDATE constraint_setting
   SET description = 'No carer works 7 days in a row, any contract; a full live-in week (7 days of long day + its sleep-in at one house) is the one exception (V031, V049)'
 WHERE constraint_name = 'Max 6 consecutive working days';

UPDATE constraint_setting
   SET description = 'Carer''s hours in a week (Mon-Sun) over their max hours, sleep-ins included except in a full live-in week; per minute over (V046, V049)'
 WHERE constraint_name = 'Max weekly hours exceeded';

COMMIT;
