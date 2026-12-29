package staffschedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.optaplanner.core.api.score.buildin.hardsoftlong.HardSoftLongScore;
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
import com.midco.rota.opt.WorkPattern;
import com.midco.rota.opt.WorkPattern.Strength;
import com.midco.rota.service.ContinuitySeedService;
import com.midco.rota.util.ShiftType;

/** Carer work patterns (V051): never / avoid / usual, by day, week of a rota, house and shift type. */
class WorkPatternTest {

	/** Week 1 of a pay period, so also week 1 of a 2- and a 4-week rota. */
	private static final LocalDate MON = LocalDate.of(2026, 11, 9);

	private static WorkPattern row(Strength s, DayOfWeek day, int cycle, int week, String house, String type) {
		return new WorkPattern(s, day, cycle, week, house, type, null, null);
	}

	private static WorkPattern row(Strength s, DayOfWeek day) {
		return row(s, day, 1, 1, null, null);
	}

	private static Employee carer(WorkPattern... patterns) {
		Employee e = new Employee();
		e.setId(7);
		e.setFirstName("Pat");
		e.setLastName("Tern");
		e.setWorkPatterns(List.of(patterns));
		return e;
	}

	private static ShiftAssignment shift(int dayOffset, String house, ShiftType type, int from, int to) {
		LocalDate date = MON.plusDays(dayOffset);
		ShiftTemplate t = new ShiftTemplate();
		t.setRegion("GLOUCOXF");
		t.setLocation(house);
		t.setShiftType(type);
		t.setShiftTypeCode(type.name());
		t.setDayOfWeek(date.getDayOfWeek());
		t.setStartTime(LocalTime.of(from, 0));
		t.setEndTime(LocalTime.of(to, 0));
		t.setBreakMinutes(0);
		t.setEmpCount(1);
		return ShiftAssignmentFactory.create(new Shift(date, t, 1));
	}

	private static ShiftAssignment day(int dayOffset, String house) {
		return shift(dayOffset, house, ShiftType.DAY, 9, 17);
	}

	private static ShiftAssignment lead(int dayOffset) {
		ShiftAssignment sa = day(dayOffset, "THE PARK");
		sa.getShift().getShiftTemplate().setShiftType(null);
		sa.getShift().getShiftTemplate().setShiftTypeCode("SHIFT_LEAD");
		sa.getShift().getShiftTemplate().setRequiredSkills(List.of("SHIFT_LEAD"));
		return sa;
	}

	@Test
	void cycleWeeksCountFromTheFirstPayPeriod() {
		assertEquals(1, WorkPattern.weekOfCycle(LocalDate.of(2025, 3, 31), 4));
		assertEquals(1, WorkPattern.weekOfCycle(LocalDate.of(2026, 9, 14), 2), "Wk 1 in the PP workbook");
		assertEquals(1, WorkPattern.weekOfCycle(MON.plusDays(6), 4), "Sunday belongs to its Monday's week");
		assertEquals(2, WorkPattern.weekOfCycle(MON.plusDays(7), 2));
		assertEquals(4, WorkPattern.weekOfCycle(MON.plusDays(27), 4));
		assertEquals(1, WorkPattern.weekOfCycle(MON.plusDays(28), 4));
		assertEquals(4, WorkPattern.weekOfCycle(LocalDate.of(2025, 3, 30), 4), "before the anchor still counts back");
	}

	@Test
	void twoWeekRotaJudgesEachWeekByItsOwnDays() {
		// Deborah Clarke: Mon/Wed/Thu, then Thu/Sat/Sun
		Employee deborah = carer(row(Strength.USUAL, DayOfWeek.MONDAY, 2, 1, null, null),
				row(Strength.USUAL, DayOfWeek.WEDNESDAY, 2, 1, null, null),
				row(Strength.USUAL, DayOfWeek.THURSDAY, 2, 1, null, null),
				row(Strength.USUAL, DayOfWeek.THURSDAY, 2, 2, null, null),
				row(Strength.USUAL, DayOfWeek.SATURDAY, 2, 2, null, null),
				row(Strength.USUAL, DayOfWeek.SUNDAY, 2, 2, null, null));
		assertFalse(WorkPattern.offUsualDays(deborah, day(0, "A")), "Mon of week 1");
		assertTrue(WorkPattern.offUsualDays(deborah, day(5, "A")), "Sat of week 1");
		assertTrue(WorkPattern.offUsualDays(deborah, day(7, "A")), "Mon of week 2");
		assertFalse(WorkPattern.offUsualDays(deborah, day(12, "A")), "Sat of week 2");
		assertFalse(WorkPattern.offUsualDays(deborah, day(14, "A")), "Mon of week 3 = week 1 again");
	}

	@Test
	void aWeekOffTheRotaIsOffPattern() {
		Employee alternate = carer(row(Strength.USUAL, DayOfWeek.TUESDAY, 2, 2, null, null));
		assertTrue(WorkPattern.offUsualDays(alternate, day(1, "A")));
		assertFalse(WorkPattern.offUsualDays(alternate, day(8, "A")));
	}

	@Test
	void nobodyIsJudgedWithoutUsualDays() {
		assertFalse(WorkPattern.offUsualDays(carer(), day(0, "A")));
		assertFalse(WorkPattern.offUsualDays(null, day(0, "A")));
		assertFalse(WorkPattern.offUsualDays(carer(row(Strength.USUAL, DayOfWeek.MONDAY, 1, 1, "A", null)), day(3, "B")),
				"a house for Monday says nothing about Thursday");
	}

	@Test
	void shiftTypeAtOneHouseLeavesOtherHousesAlone() {
		// Victor Coombs: days at Barford, nights at City Point
		Employee victor = carer(row(Strength.AVOID, null, 1, 1, "Barford ", "WAKING_NIGHT"));
		assertTrue(WorkPattern.avoided(victor, shift(0, "BARFORD", ShiftType.WAKING_NIGHT, 22, 7)));
		assertFalse(WorkPattern.avoided(victor, day(0, "BARFORD")));
		assertFalse(WorkPattern.avoided(victor, shift(0, "CITY POINT", ShiftType.WAKING_NIGHT, 22, 7)));
	}

	@Test
	void dayTiedToAHouse() {
		Employee sheryl = carer(row(Strength.USUAL, DayOfWeek.WEDNESDAY, 1, 1, "Flat H", null));
		assertFalse(WorkPattern.awayFromUsualHouse(sheryl, day(2, "FLAT H ")));
		assertTrue(WorkPattern.awayFromUsualHouse(sheryl, day(2, "FLAT E")));
		assertFalse(WorkPattern.awayFromUsualHouse(sheryl, day(3, "FLAT E")));
	}

	@Test
	void barsOnDaysLeaveLeadShiftsAloneUnlessNamed() {
		Employee lead = carer(row(Strength.NEVER, DayOfWeek.MONDAY));
		assertTrue(WorkPattern.never(lead, day(0, "THE PARK")));
		assertFalse(WorkPattern.never(lead, lead(0)));
		assertTrue(WorkPattern.never(carer(row(Strength.NEVER, DayOfWeek.MONDAY, 1, 1, null, "SHIFT_LEAD")), lead(0)));
		assertFalse(WorkPattern.offUsualDays(carer(row(Strength.USUAL, DayOfWeek.FRIDAY)), lead(0)));
	}

	@Test
	void datesLimitAPattern() {
		Employee until = carer(new WorkPattern(Strength.NEVER, DayOfWeek.MONDAY, 1, 1, null, null, null, MON));
		assertTrue(WorkPattern.never(until, day(0, "A")));
		assertFalse(WorkPattern.never(until, day(7, "A")));
		Employee from = carer(new WorkPattern(Strength.USUAL, DayOfWeek.MONDAY, 1, 1, null, null, MON.plusDays(7), null));
		assertFalse(WorkPattern.offUsualDays(from, day(1, "A")), "not in force yet");
		assertTrue(WorkPattern.offUsualDays(from, day(8, "A")));
	}

	@Test
	void pinsAndCarryOversObeyNeverIncludingThePairedSleepIn() {
		Employee c = carer(row(Strength.NEVER, null, 1, 1, "THE PARK", "SLEEP_IN"));
		ShiftAssignment longDay = shift(0, "THE PARK", ShiftType.LONG_DAY, 7, 22);
		ShiftAssignment sleepIn = shift(0, "THE PARK", ShiftType.SLEEP_IN, 22, 7);
		assertNull(ContinuitySeedService.hardEligibilityReason(c, longDay));
		ShiftAssignmentFactory.linkFollowerPairs(new ArrayList<>(List.of(longDay, sleepIn)));
		assertNotNull(ContinuitySeedService.hardEligibilityReason(c, longDay));
		assertNull(ContinuitySeedService.hardEligibilityReason(
				carer(row(Strength.AVOID, null, 1, 1, "THE PARK", "SLEEP_IN")), longDay), "avoid is not a bar");
	}

	/** Scores a rota through the real solver config; every rule but the four is left at its default. */
	private static Map<String, HardSoftLongScore> score(Employee c, ShiftAssignment... shifts) {
		return score(c, false, shifts);
	}

	private static Map<String, HardSoftLongScore> score(Employee c, boolean sameTemplate, ShiftAssignment... shifts) {
		List<ShiftAssignment> all = new ArrayList<>(List.of(shifts));
		long id = 1;
		for (ShiftAssignment sa : all) {
			sa.setPlanningId(String.valueOf(id));
			sa.getShift().setId(id);
			sa.getShift().getShiftTemplate().setId(sameTemplate ? 1 : (int) id);
			id++;
			sa.setEmployee(c);
		}
		ShiftAssignmentFactory.linkFollowerPairs(all);
		RotaConstraintConfiguration cfg = new RotaConstraintConfiguration();
		cfg.setCarerNeverWorksPattern(HardSoftLongScore.ofHard(1000));
		cfg.setCarerDoesNotUsuallyWork(HardSoftLongScore.ofSoft(300_000));
		cfg.setOffUsualDays(HardSoftLongScore.ofSoft(150_000));
		cfg.setAwayFromUsualHouse(HardSoftLongScore.ofSoft(75_000));
		cfg.setWeeklyPatternConsistency(HardSoftLongScore.ofSoft(500_000));
		Rota rota = new Rota(List.of(c), all);
		rota.setPlanningId(1L);
		rota.setConstraintConfiguration(cfg);
		var manager = SolutionManager.<Rota, HardSoftLongScore>create(
				SolverFactory.<Rota>create(SolverConfig.createFromXmlResource("solverConfig.xml")));
		return manager.explain(rota).getConstraintMatchTotalMap().values().stream()
				.collect(java.util.stream.Collectors.toMap(t -> t.getConstraintName(), t -> t.getScore()));
	}

	@Test
	void eachShiftCountsUnderOneRuleOnly() {
		Employee c = carer(row(Strength.NEVER, DayOfWeek.SUNDAY), row(Strength.AVOID, DayOfWeek.SATURDAY),
				row(Strength.USUAL, DayOfWeek.MONDAY), row(Strength.USUAL, DayOfWeek.TUESDAY),
				row(Strength.USUAL, DayOfWeek.TUESDAY, 1, 1, "B", null));
		Map<String, HardSoftLongScore> s = score(c, day(0, "A"), day(1, "A"), day(3, "A"), day(5, "A"), day(6, "A"));
		assertEquals(HardSoftLongScore.ofHard(-1000), s.get("Carer never works this pattern"), "Sunday");
		assertEquals(HardSoftLongScore.ofSoft(-300_000), s.get("Carer does not usually work this"), "Saturday");
		assertEquals(HardSoftLongScore.ofSoft(-150_000), s.get("Off the carer's usual days"), "Thursday");
		assertEquals(HardSoftLongScore.ofSoft(-75_000), s.get("Away from the usual house for the day"), "Tuesday at A");
	}

	@Test
	void aPairedSleepInIsNotChargedTwice() {
		Map<String, HardSoftLongScore> s = score(carer(row(Strength.AVOID, DayOfWeek.MONDAY)),
				shift(0, "A", ShiftType.LONG_DAY, 7, 22), shift(0, "A", ShiftType.SLEEP_IN, 22, 7));
		assertEquals(HardSoftLongScore.ofSoft(-300_000), s.get("Carer does not usually work this"));
	}

	@Test
	void repeatingAShiftIsOnlyRewardedInsideTheCarersPattern() {
		String rule = "Weekly pattern consistency";
		ShiftAssignment[] fourMondays = { day(0, "A"), day(7, "A"), day(14, "A"), day(21, "A") };
		assertEquals(HardSoftLongScore.ofSoft(3_000_000), score(carer(), true, fourMondays).get(rule),
				"no pattern: every pair of weeks counts, as before");
		assertEquals(HardSoftLongScore.ofSoft(500_000),
				score(carer(row(Strength.USUAL, DayOfWeek.MONDAY, 2, 1, null, null)), true, fourMondays).get(rule),
				"two-week rota: only the two on-weeks");
		assertEquals(null,
				score(carer(row(Strength.AVOID, DayOfWeek.MONDAY)), true, fourMondays).get(rule), "avoided day");
	}

	@Test
	void weightsLiveInTheMigrationNotTheCode() throws Exception {
		RotaConstraintConfiguration cfg = new RotaConstraintConfiguration();
		assertEquals(HardSoftLongScore.ZERO, cfg.getCarerNeverWorksPattern());
		assertEquals(HardSoftLongScore.ZERO, cfg.getCarerDoesNotUsuallyWork());
		assertEquals(HardSoftLongScore.ZERO, cfg.getOffUsualDays());
		assertEquals(HardSoftLongScore.ZERO, cfg.getAwayFromUsualHouse());
		try (var in = WorkPatternTest.class.getResourceAsStream("/db/migration/V051__carer_work_pattern.sql")) {
			String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
			assertTrue(sql.contains("('Carer never works this pattern', 1000, 'HARD', true"));
			assertTrue(sql.contains("('Carer does not usually work this', 300000, 'SOFT', true"));
			assertTrue(sql.contains("('Off the carer''s usual days', 150000, 'SOFT', true"));
			assertTrue(sql.contains("('Away from the usual house for the day', 75000, 'SOFT', true"));
		}
	}
}
