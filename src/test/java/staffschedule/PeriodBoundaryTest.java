package staffschedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.optaplanner.core.api.score.buildin.hardsoftlong.HardSoftLongScore;
import org.optaplanner.core.api.score.constraint.ConstraintMatchTotal;
import org.optaplanner.core.api.solver.SolutionManager;
import org.optaplanner.core.api.solver.SolverFactory;
import org.optaplanner.core.config.solver.SolverConfig;

import com.midco.rota.dto.ConflictError;
import com.midco.rota.model.Employee;
import com.midco.rota.model.FollowerShiftAssignment;
import com.midco.rota.model.Rota;
import com.midco.rota.model.Shift;
import com.midco.rota.model.ShiftAssignment;
import com.midco.rota.model.ShiftAssignmentFactory;
import com.midco.rota.model.ShiftTemplate;
import com.midco.rota.model.WorkShiftAssignment;
import com.midco.rota.opt.RotaConstraintConfiguration;
import com.midco.rota.opt.RotaConstraintProvider;
import com.midco.rota.opt.SolverTuning;
import com.midco.rota.repository.EmployeeRepository;
import com.midco.rota.repository.ShiftAssignmentRepository;
import com.midco.rota.repository.ShiftTemplateRepository;
import com.midco.rota.service.PinValidationService;
import com.midco.rota.service.PriorShiftHistoryService;
import com.midco.rota.util.ShiftType;

/**
 * The rules that look across days hold across the period start: what the carer worked at the end
 * of the previous rota is on them as history ({@link Employee#getPriorShifts}). Day 0 is the
 * first Monday of the new rota; negative days are the previous rota.
 */
class PeriodBoundaryTest {

	private static final LocalDate MON = LocalDate.of(2026, 11, 9);
	private static final String PRINTERS_D = "PRINTERS (DOWNSTAIRS)";
	private SolverTuning before;

	@BeforeEach
	void elevenHoursRestTwoDaysOff() {
		before = SolverTuning.current();
		SolverTuning t = new SolverTuning();
		t.setMinRestHours(11);
		t.setDaysOffAfterLiveIn(2);
		SolverTuning.apply(t);
	}

	@AfterEach
	void restore() {
		SolverTuning.apply(before);
	}

	private static ShiftTemplate tpl(int id, String house, ShiftType type, int fromH, int toH) {
		ShiftTemplate t = new ShiftTemplate();
		t.setId(id);
		t.setRegion("HERTFORDSHIRE");
		t.setLocation(house);
		t.setShiftType(type);
		t.setShiftTypeCode(type.name());
		t.setStartTime(LocalTime.of(fromH, 0));
		t.setEndTime(LocalTime.of(toH, 0));
		t.setBreakMinutes(0);
		t.setEmpCount(1);
		return t;
	}

	private static ShiftAssignment at(int day, String house, ShiftType type, int fromH, int toH) {
		return ShiftAssignmentFactory.create(new Shift(MON.plusDays(day), tpl(0, house, type, fromH, toH), 1));
	}

	private static Employee carer(int maxHours) {
		Employee e = new Employee();
		e.setId(1325);
		e.setFirstName("Boundary");
		e.setLastName("Carer");
		e.setMaxHrs(BigDecimal.valueOf(maxHours));
		return e;
	}

	/** Long day 07-22 + its sleep-in at {@code house} on days {@code from..to}, linked as the solver links them. */
	private static List<ShiftAssignment> liveIn(String house, int from, int to) {
		List<ShiftAssignment> all = new ArrayList<>();
		for (int d = from; d <= to; d++) {
			all.add(at(d, house, ShiftType.LONG_DAY, 7, 22));
			all.add(at(d, house, ShiftType.SLEEP_IN, 22, 7));
		}
		ShiftAssignmentFactory.linkFollowerPairs(all);
		return all;
	}

	private static List<ShiftAssignment> days(int from, int to) {
		return days(from, to, "SHEARWATER");
	}

	/** Day shifts 08-20 at {@code house}. */
	private static List<ShiftAssignment> days(int from, int to, String house) {
		List<ShiftAssignment> all = new ArrayList<>();
		for (int d = from; d <= to; d++) {
			all.add(at(d, house, ShiftType.DAY, 8, 20));
		}
		return all;
	}

	private static List<ShiftAssignment> give(Employee c, List<ShiftAssignment> shifts) {
		shifts.forEach(sa -> sa.setEmployee(c));
		return shifts;
	}

	/** {@code history} becomes the carer's previous rota; {@code rota} is scored. Matches per hard rule. */
	private static Map<String, Long> matches(Employee c, List<ShiftAssignment> history, List<ShiftAssignment> rota) {
		c.setPriorShifts(give(c, history));
		give(c, rota);
		RotaConstraintConfiguration config = new RotaConstraintConfiguration();
		config.setMaxConsecutiveWorkingDays(HardSoftLongScore.ofHard(1000));
		config.setDaysOffAfterLiveInWeek(HardSoftLongScore.ofHard(1000));
		config.setMaxWeeklyHoursExceeded(HardSoftLongScore.ofHard(1));
		config.setMinRestBetweenShifts(HardSoftLongScore.ofHard(1000));
		config.setWakingNightThenNextDayShift(HardSoftLongScore.ofHard(1000));
		config.setMaxNonFloatingShiftsPerLocationPerWeek(HardSoftLongScore.ZERO); // off in constraint_setting
		Rota r = new Rota(new ArrayList<>(List.of(c)), rota);
		r.setConstraintConfiguration(config);
		SolutionManager<Rota, HardSoftLongScore> manager = SolutionManager.create(
				SolverFactory.create(SolverConfig.createFromXmlResource("solverConfig.xml")));
		return manager.explain(r).getConstraintMatchTotalMap().values().stream()
				.filter(t -> ((HardSoftLongScore) t.getScore()).hardScore() < 0)
				.collect(Collectors.toMap(ConstraintMatchTotal::getConstraintName, t -> (long) t.getConstraintMatchCount()));
	}

	// ---- days off after a live-in week that ended on the last Sunday of the previous rota ----

	@Test
	void liveInWeekEndingLastSundayNeedsItsDaysOffInTheNewRota() {
		Employee c = carer(200);
		assertEquals(Map.of("Days off after a live-in week", 1L),
				matches(c, liveIn(PRINTERS_D, -7, -1), days(1, 1)), "Tuesday is the 2nd day off");
		// at the same house, so the 07:00 end of Sunday's sleep-in needs no rest before it
		assertEquals(Map.of("Max 6 consecutive working days", 1L),
				matches(c, liveIn(PRINTERS_D, -7, -1), days(0, 0, PRINTERS_D)), "Monday makes it 8 days in a row");
		assertEquals(Map.of(), matches(c, liveIn(PRINTERS_D, -7, -1), days(2, 2)), "Wednesday: both days off had");
		assertEquals(Map.of(), matches(c, List.of(), days(1, 1)), "without the history the rota can't see it");
	}

	// ---- 6:1 carried across the period start ----

	@Test
	void fourDaysAtTheEndOfLastRotaAndThreeAtTheStartAreSevenInARow() {
		Employee c = carer(200);
		assertEquals(Map.of("Max 6 consecutive working days", 1L), matches(c, days(-4, -1), days(0, 2)));
		assertEquals(List.of(MON.plusDays(2)), RotaConstraintProvider.sixOneBreachDays(c, days(0, 2)));
		assertEquals(Map.of(), matches(c, days(-4, -1), days(0, 1)), "six days is fine");
	}

	@Test
	void breachesInsideTheHistoryAreNotChargedToTheNewRota() {
		Employee c = carer(200);
		List<ShiftAssignment> eightDays = days(-8, -1);
		eightDays.add(at(-2, "SHEARWATER", ShiftType.WAKING_NIGHT, 22, 8)); // also a night then a day, all last rota
		assertEquals(Map.of(), matches(c, eightDays, days(1, 2)), "Monday off: a new run");
	}

	// ---- weekly hours: a live-in week that started last period still leaves its sleep-ins out ----

	@Test
	void liveInWeekAcrossThePeriodStartIsStillALiveInWeek() {
		Employee c = carer(60);
		List<ShiftAssignment> friToSun = liveIn(PRINTERS_D, -3, -1);
		List<ShiftAssignment> monToThu = liveIn(PRINTERS_D, 0, 3);
		assertEquals(Map.of(), matches(c, friToSun, monToThu), "7 live-in days; 4 x 15 = 60 h this week");
		c.setPriorShifts(List.of());
		assertEquals(36 * 60, RotaConstraintProvider.weeklyExcessMinutes(c, monToThu), "alone: 4 x 24 = 96 h");

		List<ShiftAssignment> thenSaturday = liveIn(PRINTERS_D, 0, 3);
		thenSaturday.add(at(5, "SHEARWATER", ShiftType.DAY, 8, 20));
		assertEquals(Map.of("Days off after a live-in week", 1L),
				matches(carer(200), liveIn(PRINTERS_D, -3, -1), thenSaturday), "Saturday is the 2nd day off");
	}

	// ---- waking night on the last Sunday, then Monday ----

	@Test
	void dayShiftStraightAfterLastSundaysWakingNightBreaks() {
		Employee c = carer(200);
		List<ShiftAssignment> sundayNight = List.of(at(-1, "WALKER", ShiftType.WAKING_NIGHT, 22, 7));
		Map<String, Long> m = matches(c, new ArrayList<>(sundayNight), days(0, 0));
		assertEquals(1L, m.get("Shift straight after a waking night"));
		assertEquals(Map.of(), matches(c, new ArrayList<>(sundayNight),
				new ArrayList<>(List.of(at(0, "WALKER", ShiftType.WAKING_NIGHT, 22, 7)))), "another night is fine");
	}

	// ---- minimum rest ----

	@Test
	void restFromTheLastShiftOfThePreviousRota() {
		Employee c = carer(200);
		List<ShiftAssignment> mondayLongDay = new ArrayList<>(List.of(at(0, "LAVENDER", ShiftType.LONG_DAY, 7, 22)));
		assertEquals(1L, matches(c, new ArrayList<>(List.of(at(-1, "WALKER", ShiftType.DAY, 8, 22))), mondayLongDay)
				.get("Minimum rest between shifts"), "Sunday to 22:00, Monday from 07:00: 9 hours");
		List<RotaConstraintProvider.ShiftPair> pairs = RotaConstraintProvider.shortRestPairs(c, mondayLongDay, 11 * 60);
		assertEquals(1, pairs.size());
		assertTrue(pairs.get(0).firstIsHistory());
		assertEquals(Map.of(), matches(c, new ArrayList<>(List.of(at(-1, "WALKER", ShiftType.DAY, 8, 20))),
				new ArrayList<>(List.of(at(0, "LAVENDER", ShiftType.LONG_DAY, 7, 22)))), "to 20:00: 11 hours");
		// Tuesday listed first: only Monday, the carer's first shift, is measured from Sunday
		List<ShiftAssignment> monTue = new ArrayList<>(List.of(at(1, "LAVENDER", ShiftType.DAY, 8, 20),
				at(0, "LAVENDER", ShiftType.LONG_DAY, 7, 22)));
		assertEquals(2L, matches(c, new ArrayList<>(List.of(at(-1, "WALKER", ShiftType.DAY, 8, 22))), monTue)
				.get("Minimum rest between shifts"), "Sunday to Monday 9 h, Monday to Tuesday 10 h");
		assertEquals(2, RotaConstraintProvider.shortRestPairs(c, monTue, 11 * 60).size(), "save check agrees");
	}

	@Test
	void restInsideTheRotaStillCountsOncePerPair() {
		Employee c = carer(200);
		// three days 08-22 back to back: 2 short gaps of 10 hours
		List<ShiftAssignment> three = new ArrayList<>();
		for (int d = 0; d < 3; d++) {
			three.add(at(d, "CLAYDON", ShiftType.DAY, 8, 22));
		}
		assertEquals(2L, matches(c, List.of(), three).get("Minimum rest between shifts"));
	}

	// ---- loading the history ----

	@Test
	void historyIsReadForTheDaysBeforeTheWindowAndLinked() {
		ShiftAssignmentRepository rows = mock(ShiftAssignmentRepository.class);
		ShiftTemplateRepository templates = mock(ShiftTemplateRepository.class);
		ShiftTemplate ld = tpl(12714, PRINTERS_D, ShiftType.LONG_DAY, 7, 22);
		ShiftTemplate si = tpl(13707, PRINTERS_D, ShiftType.SLEEP_IN, 22, 7);
		when(templates.findAllById(any())).thenReturn(List.of(ld, si));
		LocalDate sunday = MON.minusDays(1);
		int days = RotaConstraintProvider.historyDays();
		when(rows.findRecentWorkForCarers(anyCollection(), eq(MON), eq(MON.minusDays(days)), eq(sunday)))
				.thenReturn(List.of(new Object[] { 1325, 12714, Date.valueOf(sunday), "WORK" },
						new Object[] { 1325, 13707, Date.valueOf(sunday), "FOLLOWER" },
						new Object[] { 9999, 12714, Date.valueOf(sunday), "WORK" }));
		Employee c = carer(105);
		Employee other = carer(105);
		other.setId(42);

		int n = new PriorShiftHistoryService(rows, templates).attach(List.of(c, other), MON);

		assertEquals(10, days, "a live-in week, 2 days off, and the day before the week");
		assertEquals(2, n);
		assertEquals(2, c.getPriorShifts().size());
		WorkShiftAssignment leader = (WorkShiftAssignment) c.getPriorShifts().stream()
				.filter(sa -> sa instanceof WorkShiftAssignment).findFirst().orElseThrow();
		FollowerShiftAssignment follower = (FollowerShiftAssignment) c.getPriorShifts().stream()
				.filter(sa -> sa instanceof FollowerShiftAssignment).findFirst().orElseThrow();
		assertSame(follower, leader.getPairedFollower());
		assertSame(c, follower.getEmployee());
		assertTrue(other.getPriorShifts().isEmpty());
	}

	@Test
	void aFailedLookupLeavesTheSolveAsBefore() {
		ShiftAssignmentRepository rows = mock(ShiftAssignmentRepository.class);
		when(rows.findRecentWorkForCarers(anyCollection(), any(), any(), any())).thenThrow(new RuntimeException("db down"));
		Employee c = carer(105);
		c.setPriorShifts(days(-2, -1));
		assertEquals(0, new PriorShiftHistoryService(rows, mock(ShiftTemplateRepository.class)).attach(List.of(c), MON));
		assertTrue(c.getPriorShifts().isEmpty());
	}

	// ---- save-time check ----

	@Test
	void saveCheckCountsTheEndOfThePreviousRota() {
		Employee c = carer(200);
		PriorShiftHistoryService history = mock(PriorShiftHistoryService.class);
		doAnswer(inv -> {
			Collection<Employee> carers = inv.getArgument(0);
			assertEquals(MON, inv.getArgument(1));
			carers.forEach(e -> e.setPriorShifts(give(e, days(-4, -1))));
			return 4;
		}).when(history).attach(anyCollection(), any());
		PinValidationService svc = new PinValidationService(mock(EmployeeRepository.class), history);

		List<ConflictError> conflicts = svc.validateAssignments(give(c, days(0, 2)));

		assertEquals(1, conflicts.size());
		assertEquals(MON.plusDays(2), conflicts.get(0).getDate());
		assertTrue(conflicts.get(0).getReason().startsWith("Day 7 in a row"), conflicts.get(0).getReason());
		assertTrue(conflicts.get(0).getReason().contains("previous rota"), conflicts.get(0).getReason());
		assertFalse(conflicts.stream().anyMatch(x -> x.getDate().isBefore(MON)), "nothing flagged on the previous rota");
	}
}
