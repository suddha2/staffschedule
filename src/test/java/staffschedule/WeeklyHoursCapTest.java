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
import com.midco.rota.model.WorkShiftAssignment;
import com.midco.rota.opt.RotaConstraintConfiguration;
import com.midco.rota.opt.RotaConstraintProvider;
import com.midco.rota.util.ShiftType;

/**
 * Weekly max hours counts sleep-ins (V046), on Clinton Mariga's January week: day 08-20 at 61
 * Victoria, four long days 08-20 (1 hour break) at 29 Edgeworth each with a sleep-in 20-08, and a
 * Sunday day 08-18 (30 minutes break) = 65.5 worked + 48 sleep-in = 113.5 hours, max 72.
 */
class WeeklyHoursCapTest {

	private static final LocalDate MON = LocalDate.of(2027, 1, 4);

	private static ShiftTemplate tpl(String house, ShiftType type, int fromH, int toH, int breakMins) {
		ShiftTemplate t = new ShiftTemplate();
		t.setRegion("BARNET");
		t.setLocation(house);
		t.setShiftType(type);
		t.setShiftTypeCode(type.name());
		t.setStartTime(LocalTime.of(fromH, 0));
		t.setEndTime(LocalTime.of(toH, 0));
		t.setBreakMinutes(breakMins);
		t.setEmpCount(1);
		return t;
	}

	private static ShiftAssignment at(int day, String house, ShiftType type, int fromH, int toH, int breakMins) {
		return ShiftAssignmentFactory.create(new Shift(MON.plusDays(day), tpl(house, type, fromH, toH, breakMins), 1));
	}

	private static Employee carer(int maxHours) {
		Employee e = new Employee();
		e.setId(1233);
		e.setFirstName("Test");
		e.setLastName("Carer");
		e.setMaxHrs(BigDecimal.valueOf(maxHours));
		return e;
	}

	/** Clinton's week: the long days carry their sleep-ins (linked as pairs). */
	private static List<ShiftAssignment> clintonWeek(Employee c) {
		List<ShiftAssignment> all = new ArrayList<>();
		all.add(at(0, "61 VICTORIA", ShiftType.DAY, 8, 20, 0));
		for (int d = 2; d <= 5; d++) {
			all.add(at(d, "29 EDGEWORTH", ShiftType.LONG_DAY, 8, 20, 60));
			all.add(at(d, "29 EDGEWORTH", ShiftType.SLEEP_IN, 20, 8, 0));
		}
		all.add(at(6, "29 EDGEWORTH", ShiftType.DAY, 8, 18, 30));
		ShiftAssignmentFactory.linkFollowerPairs(all);
		all.forEach(sa -> sa.setEmployee(c));
		return all;
	}

	private static long minutesOver(List<ShiftAssignment> assignments, Employee carer) {
		RotaConstraintConfiguration config = new RotaConstraintConfiguration();
		config.setMaxWeeklyHoursExceeded(HardSoftLongScore.ofHard(1));
		Rota rota = new Rota(new ArrayList<>(List.of(carer)), assignments);
		rota.setConstraintConfiguration(config);
		SolutionManager<Rota, HardSoftLongScore> manager = SolutionManager.create(
				SolverFactory.create(SolverConfig.createFromXmlResource("solverConfig.xml")));
		return manager.explain(rota).getConstraintMatchTotalMap().values().stream()
				.filter(t -> t.getConstraintName().equals("Max weekly hours exceeded"))
				.map(ConstraintMatchTotal::getScore)
				.mapToLong(s -> -((HardSoftLongScore) s).hardScore())
				.sum();
	}

	@Test
	void clintonsWeekIs113AndAHalfHoursSoFortyOneAndAHalfOverWithSleepIns() {
		Employee c = carer(72);
		List<ShiftAssignment> week = clintonWeek(c);
		assertTrue(((WorkShiftAssignment) week.get(1)).getPairedFollower() != null, "sleep-in paired to its long day");
		assertEquals((long) (41.5 * 60), minutesOver(week, c));
	}

	@Test
	void withinMaxIsNoBreach() {
		Employee c = carer(120);
		assertEquals(0, minutesOver(clintonWeek(c), c));
	}

	@Test
	void preSolveCheckCountsTheSleepInThatComesWithALongDay() {
		Employee c = carer(72);
		List<ShiftAssignment> week = clintonWeek(c);
		// held: Monday day (12) + Wed-Fri long days and sleep-ins (3 x 23) = 81 > 72 already at the third pair,
		// so check from the start: Monday day + Wednesday pair = 35, adding Thursday pair = 58: fine
		List<ShiftAssignment> held = new ArrayList<>(week.subList(0, 3));
		assertFalse(RotaConstraintProvider.overWeeklyMax(c, held, week.subList(3, 5)));
		held.addAll(week.subList(3, 5)); // 58
		assertFalse(RotaConstraintProvider.overWeeklyMax(c, held, List.of(week.get(5)))); // + long day 11 = 69
		assertTrue(RotaConstraintProvider.overWeeklyMax(c, held, week.subList(5, 7))); // + long day and sleep-in = 81
	}

	@Test
	void otherWeeksAndNoMaxDoNotCount() {
		Employee c = carer(72);
		List<ShiftAssignment> week = clintonWeek(c);
		ShiftAssignment nextWeek = at(7, "29 EDGEWORTH", ShiftType.DAY, 8, 20, 0);
		assertFalse(RotaConstraintProvider.overWeeklyMax(c, week, List.of(nextWeek)));
		Employee noMax = carer(72);
		noMax.setMaxHrs(null);
		assertFalse(RotaConstraintProvider.overWeeklyMax(noMax, week, List.of(week.get(0))));
	}

	@Test
	void weightComesFromV046AsHard() throws Exception {
		try (var in = WeeklyHoursCapTest.class.getResourceAsStream("/db/migration/V046__weekly_hours_cap_and_sleep_in_rest.sql")) {
			String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
			assertTrue(sql.contains("('Max weekly hours exceeded', 1, 'HARD', true"));
		}
	}
}
