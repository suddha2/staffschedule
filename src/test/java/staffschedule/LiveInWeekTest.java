package staffschedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.optaplanner.core.api.score.buildin.hardsoftlong.HardSoftLongScore;
import org.optaplanner.core.api.score.constraint.ConstraintMatchTotal;
import org.optaplanner.core.api.solver.SolutionManager;
import org.optaplanner.core.api.solver.SolverFactory;
import org.optaplanner.core.config.solver.SolverConfig;

import com.midco.rota.model.Employee;
import com.midco.rota.model.Rota;
import com.midco.rota.model.Shift;
import com.midco.rota.model.ShiftAssignment;
import com.midco.rota.model.ShiftAssignmentFactory;
import com.midco.rota.model.ShiftTemplate;
import com.midco.rota.opt.RotaConstraintConfiguration;
import com.midco.rota.opt.RotaConstraintProvider;
import com.midco.rota.util.ShiftType;

/**
 * Live-in weeks (V049), on Hertfordshire's Printers (Downstairs) live-in: long day 07:00-22:00
 * (15 hours, no break) plus its sleep-in 22:00-07:00, one carer Monday to Sunday.
 */
class LiveInWeekTest {

	private static final LocalDate MON = LocalDate.of(2026, 12, 7);
	private static final String PRINTERS_D = "PRINTERS (DOWNSTAIRS)";

	private static ShiftTemplate tpl(String house, ShiftType type, int fromH, int toH, int breakMins) {
		ShiftTemplate t = new ShiftTemplate();
		t.setRegion("HERTFORDSHIRE");
		t.setLocation(house);
		t.setShiftType(type);
		t.setShiftTypeCode(type.name());
		t.setStartTime(LocalTime.of(fromH, 0));
		t.setEndTime(LocalTime.of(toH, 0));
		t.setBreakMinutes(breakMins);
		t.setEmpCount(1);
		return t;
	}

	private static ShiftAssignment at(int day, String house, ShiftType type, int fromH, int toH) {
		return ShiftAssignmentFactory.create(new Shift(MON.plusDays(day), tpl(house, type, fromH, toH, 0), 1));
	}

	private static Employee carer(int maxHours) {
		Employee e = new Employee();
		e.setId(1298);
		e.setFirstName("Live");
		e.setLastName("In");
		e.setMaxHrs(BigDecimal.valueOf(maxHours));
		return e;
	}

	/** Long day + sleep-in at {@code house} on each of {@code days}; linked as the solver links them. */
	private static List<ShiftAssignment> liveIn(String house, int fromDay, int toDay, boolean link) {
		List<ShiftAssignment> all = new ArrayList<>();
		for (int d = fromDay; d <= toDay; d++) {
			all.add(at(d, house, ShiftType.LONG_DAY, 7, 22));
			all.add(at(d, house, ShiftType.SLEEP_IN, 22, 7));
		}
		if (link) {
			ShiftAssignmentFactory.linkFollowerPairs(all);
		}
		return all;
	}

	private static List<ShiftAssignment> give(Employee c, List<ShiftAssignment> shifts) {
		shifts.forEach(sa -> sa.setEmployee(c));
		return shifts;
	}

	private static Map<String, Long> hardByRule(List<ShiftAssignment> assignments, Employee carer) {
		RotaConstraintConfiguration config = new RotaConstraintConfiguration();
		config.setMaxWeeklyHoursExceeded(HardSoftLongScore.ofHard(1));
		config.setMaxConsecutiveWorkingDays(HardSoftLongScore.ofHard(1000));
		config.setDaysOffAfterLiveInWeek(HardSoftLongScore.ofHard(1000));
		// off in constraint_setting (enabled = false); on, it would count a live-in week's 14 shifts
		// at one house against its cap of 10
		config.setMaxNonFloatingShiftsPerLocationPerWeek(HardSoftLongScore.ZERO);
		Rota rota = new Rota(new ArrayList<>(List.of(carer)), assignments);
		rota.setConstraintConfiguration(config);
		SolutionManager<Rota, HardSoftLongScore> manager = SolutionManager.create(
				SolverFactory.create(SolverConfig.createFromXmlResource("solverConfig.xml")));
		return manager.explain(rota).getConstraintMatchTotalMap().values().stream()
				.filter(t -> ((HardSoftLongScore) t.getScore()).hardScore() < 0)
				.collect(Collectors.toMap(ConstraintMatchTotal::getConstraintName,
						t -> -((HardSoftLongScore) t.getScore()).hardScore()));
	}

	private static TreeSet<LocalDate> dates(List<ShiftAssignment> shifts) {
		return shifts.stream().map(sa -> sa.getShift().getShiftStart()).collect(Collectors.toCollection(TreeSet::new));
	}

	@Test
	void aFullLiveInWeekIsAllowedBy6To1() {
		Employee c = carer(105);
		List<ShiftAssignment> week = give(c, liveIn(PRINTERS_D, 0, 6, true));
		assertEquals(1, RotaConstraintProvider.sevenDayRuns(dates(week)), "7 days in a row by date");
		assertEquals(0, RotaConstraintProvider.sixOneBreaches(week));
		assertTrue(RotaConstraintProvider.workRuns(week).get(0).liveInWeek());
		assertEquals(Map.of(), hardByRule(week, c), "no hard rule broken: 6:1, hours (7 x 15 = 105) or days off");
	}

	@Test
	void eightDaysOrAnotherShiftInTheRunStillBreak6To1() {
		Employee c = carer(200);
		assertEquals(2, RotaConstraintProvider.sixOneBreaches(give(c, liveIn(PRINTERS_D, 0, 7, true))), "8 days = 2");
		List<ShiftAssignment> mixed = liveIn(PRINTERS_D, 0, 5, true);
		mixed.add(at(6, "SHEARWATER", ShiftType.DAY, 8, 20));
		assertEquals(1, RotaConstraintProvider.sixOneBreaches(give(c, mixed)), "6 live-in days + a day shift");
		List<ShiftAssignment> twoHouses = liveIn(PRINTERS_D, 0, 3, true);
		twoHouses.addAll(liveIn("EDDINGTON", 4, 6, true));
		assertEquals(1, RotaConstraintProvider.sixOneBreaches(give(c, twoHouses)), "live-in at two houses");
		assertEquals(1000L, hardByRule(give(c, liveIn(PRINTERS_D, 0, 7, true)), c).get("Max 6 consecutive working days") / 2);
	}

	@Test
	void twoDaysOffAfterALiveInWeek() {
		Employee c = carer(200);
		List<ShiftAssignment> tooSoon = liveIn(PRINTERS_D, 0, 6, true);
		tooSoon.add(at(8, "SHEARWATER", ShiftType.DAY, 8, 20)); // one day off, then work
		give(c, tooSoon);
		assertEquals(0, RotaConstraintProvider.sixOneBreaches(tooSoon));
		assertEquals(List.of(MON.plusDays(8)), RotaConstraintProvider.liveInRestBreachDays(tooSoon, 2));
		assertEquals(0, RotaConstraintProvider.liveInRestBreaches(tooSoon, 0), "0 = rule off");
		assertEquals(1000L, hardByRule(tooSoon, c).get("Days off after a live-in week"));

		List<ShiftAssignment> rested = liveIn(PRINTERS_D, 0, 6, true);
		rested.add(at(9, "SHEARWATER", ShiftType.DAY, 8, 20)); // two days off
		assertEquals(0, RotaConstraintProvider.liveInRestBreaches(give(c, rested), 2));
	}

	@Test
	void sleepInsOfAPartWeekStillCountTowardMaxHours() {
		Employee c = carer(105);
		// 5 days of long day + sleep-in, not a live-in week: 5 x (15 + 9) = 120 h, 15 h over 105
		List<ShiftAssignment> part = give(c, liveIn(PRINTERS_D, 0, 4, true));
		assertEquals(15 * 60, RotaConstraintProvider.weeklyExcessMinutes(c, part));
		assertEquals(15L * 60, hardByRule(part, c).get("Max weekly hours exceeded"));
		// the full week leaves its sleep-ins out: 7 x 15 = 105, within 105
		assertEquals(0, RotaConstraintProvider.weeklyExcessMinutes(c, give(c, liveIn(PRINTERS_D, 0, 6, true))));
	}

	@Test
	void preSolveHoursCheckTakesAPinnedWeekAsLiveInFromItsFirstDay() {
		Employee c = carer(105);
		List<ShiftAssignment> week = give(c, liveIn(PRINTERS_D, 0, 6, true));
		List<ShiftAssignment> held = new ArrayList<>(week.subList(0, 8)); // Mon-Thu, 96 h with sleep-ins
		List<ShiftAssignment> friday = week.subList(8, 10);
		assertTrue(RotaConstraintProvider.overWeeklyMax(c, held, friday), "without the plan: 120 h > 105");
		Set<LocalDate> planned = RotaConstraintProvider.plannedLiveInWeekDates(week);
		assertEquals(7, planned.size());
		assertFalse(RotaConstraintProvider.overWeeklyMax(c, held, friday, planned), "planned live-in week: 75 h");
	}

	@Test
	void plannedWeekNeedsSevenDaysAtOneHouse() {
		Employee c = carer(105);
		assertEquals(Set.of(), RotaConstraintProvider.plannedLiveInWeekDates(give(c, liveIn(PRINTERS_D, 0, 5, true))));
		assertEquals(7, RotaConstraintProvider.plannedLiveInWeekDates(give(c, liveIn(PRINTERS_D, 0, 8, true))).size(),
				"9 days pinned: the first 7");
	}

	@Test
	void aSavedRotaWithoutLinksStillSeesTheLiveInWeek() {
		Employee c = carer(105);
		List<ShiftAssignment> week = give(c, liveIn(PRINTERS_D, 0, 6, false));
		assertEquals(0, RotaConstraintProvider.sixOneBreaches(week));
	}

	@Test
	void v049AddsTheRuleHardAndTwoDaysOff() throws Exception {
		try (var in = LiveInWeekTest.class.getResourceAsStream("/db/migration/V049__live_in_week.sql")) {
			String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
			assertTrue(sql.contains("('Days off after a live-in week', 1000, 'HARD', true"));
			assertTrue(sql.contains("('daysOffAfterLiveIn', 2,"));
		}
	}
}
