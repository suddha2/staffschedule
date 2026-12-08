-- V048: two Hertfordshire houses missing from the service dropdowns (2026-12-04).
--
-- 1. 23 Torquay Drive is filed under Luton (region 80) in the People Planner master with no
--    operating region, so it never appeared in Hertfordshire's dropdowns, although the
--    Hertfordshire rota has had TORQUAY DRIVE shift templates all along. Herts ops could not add
--    it to carers' services (Nqobile Madziba, Tanya Chirisa). The PP region code stays 80; only
--    the operating region and the shift-template name are set.
--
-- 2. PRINTERS (DOWNSTAIRS) is the female live-in at 3 Printers Avenue and has its own shift
--    templates, but no service row, so the dropdown only offered PRINTERS (upstairs, male only).
--    Ops put PRINTERS on the live-in carers' lists, which does not cover the downstairs live-in.
--    Added as a unit under 3 Printers Avenue, like the Alexandra Road flats (V040). It has no
--    People Planner id of its own, so external_id is the parent's id with a -D suffix.
BEGIN;

UPDATE service_location
   SET staffrota_region = 'HERTFORDSHIRE',
       staffrota_location = 'TORQUAY DRIVE'
 WHERE external_id = '80-0793';

INSERT INTO service_location (external_id, region_code, region_name, staffrota_region, service_id, name, mobizio_id, active, staffrota_location)
VALUES ('22-0463-D', '22', 'Hertfordshire', 'HERTFORDSHIRE', '0463', '3 Printers Avenue (Downstairs)', NULL, true, 'PRINTERS (DOWNSTAIRS)')
ON CONFLICT (external_id) DO UPDATE
   SET staffrota_region = EXCLUDED.staffrota_region,
       staffrota_location = EXCLUDED.staffrota_location,
       active = true;

UPDATE service_location f
   SET parent_id = p.id
  FROM service_location p
 WHERE p.external_id = '22-0463'
   AND f.external_id = '22-0463-D';

COMMIT;
