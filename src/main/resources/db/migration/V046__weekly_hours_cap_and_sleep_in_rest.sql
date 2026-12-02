-- V046: weekly max hours counts sleep-ins and is HARD; a day shift then a sleep-in needs the
-- normal rest (Barnet January 2027 feedback, 2026-12-02). Applies to every region:
-- constraint_setting is global, company-wide standard rules.
--
-- 1. 'Max weekly hours exceeded' (each carer's own max hours, Mon-Sun):
--    - now counts every shift, sleep-ins included (code: RotaConstraintProvider
--      .maxWeeklyHoursConstraint). Before, sleep-ins were left out, so Clinton Mariga was on
--      65.5 worked hours + four sleep-ins = 113.5 a week against a max of 72, and George
--      Akabogu 60 + 36 = 96 against 60.
--    - HARD, 1 per minute over: when nobody else can take the shift it stays open.
--      Template pins that would go over are skipped (listed in rota_skipped_pin), carry-overs
--      and lead locks are released before the solve.
--    - On the January rota (485) this would have put 13 carers over in 49 carer-weeks
--      (1,081 hours), so expect more open shifts until ops review those carers' max hours.
--
-- 2. 'Minimum rest between shifts' (V043) keeps its weight. Only its exemptions change, in code
--    (RotaConstraintProvider.shortRestPair): a long day then its own sleep-in at the same house,
--    and after a sleep-in the next shift at the same house, stay exempt. Any other shift then a
--    sleep-in now needs the full rest (61 Victoria: day to 20:00, sleep-in from 22:00 = 2 hours).
--
-- Tune here, not in code. To make the hours cap a preference again, set constraint_type =
-- 'SOFT' with a soft weight; the pre-solve checks then stand down.
BEGIN;

INSERT INTO constraint_setting (constraint_name, score_weight, constraint_type, enabled, description)
VALUES ('Max weekly hours exceeded', 1, 'HARD', true,
        'Carer''s hours in a week (Mon-Sun) over their max hours, sleep-ins included; per minute over (V046)')
ON CONFLICT (constraint_name) DO UPDATE
   SET score_weight = EXCLUDED.score_weight,
       constraint_type = EXCLUDED.constraint_type,
       enabled = EXCLUDED.enabled,
       description = EXCLUDED.description;

UPDATE constraint_setting
   SET description = 'At least solver_tuning minRestHours between a shift and the carer''s next; long day + its sleep-in is one block; after a sleep-in the same house is exempt; a day shift then a sleep-in is not (V043, V046)'
 WHERE constraint_name = 'Minimum rest between shifts';

UPDATE solver_tuning
   SET description = 'Minimum hours'' rest between a carer''s consecutive shifts (long day + its sleep-in, and sleep-in then same house, exempt); 0 = rule off (V043, V046)'
 WHERE setting_key = 'minRestHours';

COMMIT;
