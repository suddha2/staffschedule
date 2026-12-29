-- V052: work pattern suggestions from People Planner, on demand (2026-12-29).
--
-- The app downloads recent People Planner shifts each night (peopleplanner.shifts-url and
-- shifts-key; off until both are set). "Suggest from People Planner" on the Work Patterns screen
-- then works out one region's suggestions from the stored copy.
BEGIN;

-- Recent staffed shifts, one row per carer, house, day and kind of shift. Replaced by each download.
CREATE TABLE IF NOT EXISTS pp_shift (
    pp_employee_id  varchar(50)  NOT NULL,   -- employee.pp_employee_id
    pp_location_id  integer      NOT NULL,
    shift_date      date         NOT NULL,
    kind            varchar(20)  NOT NULL,   -- DAY, FLOATING, WAKING_NIGHT, SLEEP_IN, SHIFT_LEAD, SENIOR_CARER
    PRIMARY KEY (pp_employee_id, pp_location_id, shift_date, kind)
);

-- How the downloads are going: one row.
CREATE TABLE IF NOT EXISTS pp_shift_download (
    id            integer   PRIMARY KEY CHECK (id = 1),
    data_to       date,          -- last day of the last full week in the data
    downloaded_at timestamp,     -- last download that worked
    tried_at      timestamp,
    problem       varchar(500)   -- why the last try failed; blank if it worked
);
INSERT INTO pp_shift_download (id) VALUES (1) ON CONFLICT DO NOTHING;

-- Which app house each People Planner house is. One can be several app houses and the other way
-- round. Renaming a house on the Services screen updates this. A new house needs a row here before it gets house suggestions.
CREATE TABLE IF NOT EXISTS pp_house (
    id             bigserial    PRIMARY KEY,
    pp_location_id integer      NOT NULL,
    location       varchar(255) NOT NULL,    -- shift_templates.location
    UNIQUE (pp_location_id, location)
);
INSERT INTO pp_house (pp_location_id, location) VALUES
 (1157, 'RIVERDALE'),
 (1529, '13 EDINBURG'),
 (8, '1ST AVENUE'),
 (1678, '17A AVENUE'),
 (1190, '13 EDINBURG'),
 (1395, '2 GOLDERTON'),
 (9, '20 GLEBE'),
 (1418, '29 EDGEWORTH'),
 (1313, '3 HIGHFIELDS'),
 (2, 'GOLDERS RISE'),
 (1399, '4 AUDLEY'),
 (10, '57 STURGESS'),
 (1419, '61 VICTORIA'),
 (1102, '9 CLAYDON'),
 (1768, 'Alexandra Waking NIght 1'),
 (1768, 'Alexandra Waking Night 2'),
 (1784, 'Alexandra Flat A - KC'),
 (1785, 'Alexandra Flat B - LC'),
 (1786, 'Alexandra Flat E - RF'),
 (1787, 'Alexandra Flat F - GT'),
 (1788, 'Alexandra Flat G -AA'),
 (1789, 'Alexandra Flat H - GFH'),
 (26, 'FLAT 2 AUDLEY'),
 (1599, 'FLAT 3 AUDLEY'),
 (1535, '8 BARFORD'),
 (1806, '57 STURGESS'),
 (1516, '10 Allonby Way'),
 (1584, '14 Western Dene Road'),
 (1731, '95 Foskett Way'),
 (1586, 'Drake Close'),
 (1562, 'Hughenden'),
 (1561, '21 Knight''s Templar Way'),
 (1505, '2 Topaz Lane'),
 (1650, 'Cober Cottage'),
 (1716, 'Roskear'),
 (1717, 'Roskear'),
 (1931, 'Stret Kosti Veur Wartha'),
 (1752, 'The Birches'),
 (1420, 'Cherry Tree'),
 (1420, 'Cherry Tree SS'),
 (1836, 'Beech Grove No. 20'),
 (1837, 'Beech Grove No. 21'),
 (1839, '133 Bisley Road'),
 (1840, '54 Church Street'),
 (1687, 'Lambert Gardens'),
 (1578, '26 Lauriston Park'),
 (1518, '104 The Park'),
 (1184, 'BISHOPS'),
 (1665, 'LOWER BARN'),
 (1460, 'SHEARWATER'),
 (1139, 'CITY POINT'),
 (1366, 'TORQUAY DRIVE'),
 (1263, 'PRINTERS'),
 (1263, 'PRINTERS (DOWNSTAIRS)'),
 (1216, 'WALKER'),
 (1338, 'LAVENDER'),
 (1199, 'NAPSBURY'),
 (1382, 'BAYLIE LANE'),
 (1551, 'EDDINGTON'),
 (1610, 'CAMPION'),
 (1592, 'CHELWOOD'),
 (1643, 'ONSLOW'),
 (1629, 'POPLARS'),
 (1542, 'WELBENT'),
 (1571, 'WOOD LANE END'),
 (1380, 'BRAMLING 18'),
 (1704, 'PINEWOOD'),
 (1347, 'BLACKTHORN A'),
 (1348, 'BLACKTHORN B'),
 (1356, 'BLACKTHORN C'),
 (1311, 'AUCKLAND'),
 (1504, 'BRAMLING 28'),
 (1510, 'PARK ROAD'),
 (1195, 'SHERIDEN 3'),
 (1214, 'SHERIDEN  5'),
 (1780, 'SHERIDAN 6'),
 (1570, 'TAYLOR CLOSE'),
 (1802, 'TRUJILLO COURT'),
 (1568, 'VIOLET PLACE'),
 (1807, '30 Cavendish Road'),
 (1611, '17 Regent Avenue'),
 (1808, '1 Warwick Avenue'),
 (1375, 'RUSHTON'),
 (1375, 'RUSHTON - CARER 1'),
 (1375, 'RUSHTON - CARER 2'),
 (1375, 'RUSHTON - CARER 3'),
 (1375, 'RUSHTON - CARER 4'),
 (1375, 'RUSHTON - WAKING NIGHT'),
 (1842, 'ADMIRAL COURT'),
 (1845, 'APPLETON GARDENS'),
 (1841, 'DA VINCI COURT'),
 (1668, 'MEADWAY'),
 (1810, 'OAK TREE RISE FLAT 2'),
 (1811, 'OAK TREE RISE FLAT 3'),
 (1812, 'OAK TREE RISE FLAT 4'),
 (1813, 'OAK TREE RISE FLAT 5'),
 (1814, 'OAK TREE RISE FLAT 6'),
 (1815, 'OAK TREE RISE FLAT 7'),
 (1816, 'OAK TREE RISE FLAT 8'),
 (1817, 'OAK TREE RISE FLAT 9'),
 (1809, 'OAK TREE RISE'),
 (1843, 'SOUTHBROOK'),
 (1667, 'TIVERTON'),
 (1844, 'WEST GLEBE ROAD')
ON CONFLICT DO NOTHING;

-- Dismissed suggestions are kept, out of sight, so the button does not bring them back.
ALTER TABLE carer_work_pattern DROP CONSTRAINT IF EXISTS carer_work_pattern_status_check;
ALTER TABLE carer_work_pattern ADD CONSTRAINT carer_work_pattern_status_check
    CHECK (status IN ('SUGGESTED', 'CONFIRMED', 'DISMISSED'));

COMMIT;
