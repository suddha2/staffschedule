package staffschedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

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
import com.midco.rota.service.ContinuitySeedService;
import com.midco.rota.util.ContractType;
import com.midco.rota.util.ShiftType;

/** Variation (V047): a share of non-permanent carers' carry-overs changes hands each period. */
class RotateCarryOverTest {

	private static final LocalDate MON = LocalDate.of(2027, 1, 4);

	private static Employee carer(int id, ContractType contract) {
		Employee e = new Employee();
		e.setId(id);
		e.setFirstName("C" + id);
		e.setLastName("Test");
		e.setContractType(contract);
		return e;
	}

	/** 28 days x {@code templates} day shifts, each seeded to {@code carer} as carry-over would. */
	private static List<ShiftAssignment> seededPeriod(Employee carer, int templates, List<String> skills) {
		List<Shift> shifts = new ArrayList<>();
		for (int t = 0; t < templates; t++) {
			ShiftTemplate tpl = new ShiftTemplate();
			tpl.setId(10_000 + t);
			tpl.setRegion("BARNET");
			tpl.setLocation("HOUSE " + t);
			tpl.setShiftType(ShiftType.DAY);
			tpl.setShiftTypeCode("DAY");
			tpl.setStartTime(LocalTime.of(8, 0));
			tpl.setEndTime(LocalTime.of(20, 0));
			tpl.setEmpCount(1);
			tpl.setRequiredSkills(skills);
			for (int d = 0; d < 28; d++) {
				shifts.add(new Shift(MON.plusDays(d), tpl, 1));
			}
		}
		List<ShiftAssignment> all = ShiftAssignmentFactory.createAll(shifts);
		for (ShiftAssignment sa : all) {
			sa.setEmployee(carer);
			sa.setSeededEmployeeId(carer.getId());
		}
		return all;
	}

	@Test
	void offAtZeroKeepsEveryCarryOver() {
		List<ShiftAssignment> all = seededPeriod(carer(1, ContractType.ZERO_HOURS), 10, null);
		assertEquals(0, ContinuitySeedService.releaseForRotation(all, 0));
		assertTrue(all.stream().allMatch(sa -> sa.getEmployee() != null));
	}

	@Test
	void aboutTwentyPercentOfZeroHoursCarryOversChangeHandsAndAreMarked() {
		Employee zh = carer(1, ContractType.ZERO_HOURS);
		List<ShiftAssignment> all = seededPeriod(zh, 20, null); // 560 shifts
		int released = ContinuitySeedService.releaseForRotation(all, 20);
		assertTrue(released > 560 * 0.15 && released < 560 * 0.25, "about 20%, was " + released);
		ShiftAssignment picked = all.stream().filter(sa -> sa.getRotatedFromEmployeeId() != null).findFirst().orElseThrow();
		assertNull(picked.getEmployee());
		assertNull(picked.getSeededEmployeeId());
		assertEquals(1, picked.getRotatedFromEmployeeId());
	}

	@Test
	void samePeriodPicksTheSameShiftsEveryRun() {
		Employee zh = carer(1, ContractType.ZERO_HOURS);
		List<ShiftAssignment> a = seededPeriod(zh, 5, null);
		List<ShiftAssignment> b = seededPeriod(zh, 5, null);
		ContinuitySeedService.releaseForRotation(a, 30);
		ContinuitySeedService.releaseForRotation(b, 30);
		for (int i = 0; i < a.size(); i++) {
			assertEquals(a.get(i).getRotatedFromEmployeeId() != null, b.get(i).getRotatedFromEmployeeId() != null);
		}
	}

	@Test
	void permanentCarersAndLeadShiftsAndPinsAreNeverRotated() {
		assertEquals(0, ContinuitySeedService.releaseForRotation(seededPeriod(carer(2, ContractType.PERMANENT), 10, null), 100));
		assertEquals(0, ContinuitySeedService.releaseForRotation(
				seededPeriod(carer(3, ContractType.ZERO_HOURS), 10, List.of("SHIFT_LEAD")), 100));
		List<ShiftAssignment> pinned = seededPeriod(carer(4, ContractType.ZERO_HOURS), 2, null);
		pinned.forEach(sa -> sa.setPinned(true));
		assertEquals(0, ContinuitySeedService.releaseForRotation(pinned, 100));
	}

	@Test
	void givingARotatedShiftBackToTheSameCarerIsPenalised() {
		Employee zh = carer(1, ContractType.ZERO_HOURS);
		List<ShiftAssignment> all = seededPeriod(zh, 1, null);
		ContinuitySeedService.releaseForRotation(all, 100);
		all.forEach(sa -> sa.setEmployee(zh)); // solver put them all back
		RotaConstraintConfiguration config = new RotaConstraintConfiguration();
		config.setRotatedShiftKeptBySameCarer(HardSoftLongScore.ofSoft(300_000));
		Rota rota = new Rota(new ArrayList<>(List.of(zh)), all);
		rota.setConstraintConfiguration(config);
		SolutionManager<Rota, HardSoftLongScore> manager = SolutionManager.create(
				SolverFactory.create(SolverConfig.createFromXmlResource("solverConfig.xml")));
		long matches = manager.explain(rota).getConstraintMatchTotalMap().values().stream()
				.filter(t -> t.getConstraintName().equals("Rotated shift kept by the same carer"))
				.mapToLong(t -> t.getConstraintMatchCount()).sum();
		assertEquals(28, matches);
	}

	@Test
	void settingIsOffAndRuleIsSoftInV047() throws Exception {
		try (var in = RotateCarryOverTest.class.getResourceAsStream("/db/migration/V047__rotate_carry_over.sql")) {
			String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
			assertTrue(sql.contains("VALUES ('rotateCarryOverPct', 0,"));
			assertTrue(sql.contains("('Rotated shift kept by the same carer', 300000, 'SOFT', true"));
		}
	}
}
