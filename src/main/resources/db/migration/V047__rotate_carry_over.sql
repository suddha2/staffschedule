-- V047: variation setting - rotate a share of carried-over shifts each period (Barnet January
-- 2027 feedback, 2026-12-02). Applies to every region.
--
-- Why: the January rota repeated December almost exactly (week 1: 360 of 367 filled slots the
-- same person, 140 of them pinned). Carry-over copies who held each shift 28 days back and,
-- under CONTINUITY, locks it for the solve, so nothing ever changes hands.
--
-- How it works (code: ContinuitySeedService.releaseForRotation, SolverTrigger.loadData):
--   - solver_tuning rotateCarryOverPct = share (%) of carried-over shifts that change hands
--     each period. 0 = off (every carry-over kept, as before).
--   - core staff keep theirs: shifts carried over to PERMANENT carers are never rotated, nor
--     pinned shifts, lead shifts or sleep-ins (a sleep-in follows its long day).
--   - a picked shift is not locked and not pulled back by 'Continuity - keep carer in seeded
--     slot'; 'Rotated shift kept by the same carer' (SOFT) pushes it to someone else. It is
--     below 'Unassigned shift' (1,000,000), so a shift nobody else can take still goes back to
--     last period's carer rather than staying open.
--   - the pick is fixed per template, date and seat: re-running a period picks the same shifts,
--     and each new period picks a different set.
--
-- Left OFF (0) here: ops switch it on in Solver Settings > Tuning. Takes effect on the next solve.
BEGIN;

INSERT INTO solver_tuning (setting_key, int_value, description)
VALUES ('rotateCarryOverPct', 0,
        'Variation: % of carried-over shifts of non-permanent carers that change hands each period; 0 = off (V047)')
ON CONFLICT (setting_key) DO UPDATE
   SET description = EXCLUDED.description;

INSERT INTO constraint_setting (constraint_name, score_weight, constraint_type, enabled, description)
VALUES ('Rotated shift kept by the same carer', 300000, 'SOFT', true,
        'A carried-over shift picked to change hands (rotateCarryOverPct) went back to last period''s carer (V047)')
ON CONFLICT (constraint_name) DO UPDATE
   SET score_weight = EXCLUDED.score_weight,
       constraint_type = EXCLUDED.constraint_type,
       enabled = EXCLUDED.enabled,
       description = EXCLUDED.description;

COMMIT;
