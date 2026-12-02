package com.midco.rota.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.midco.rota.model.Employee;
import com.midco.rota.model.FollowerShiftAssignment;
import com.midco.rota.model.ShiftAssignment;
import com.midco.rota.model.WorkShiftAssignment;
import com.midco.rota.repository.ShiftAssignmentRepository;
import com.midco.rota.util.ContractType;

/**
 * Continuity seeding — the person-level "carry the previous period forward" step.
 *
 * <p>House-level affinity gets a cold solve to ~72% familiar; it cannot express
 * "the same carer keeps this exact slot". This does: before solving, each new
 * shift is pre-assigned to whoever held the equivalent slot one 28-day cycle back
 * in the region's current published rota, and its {@code seededEmployeeId} is
 * recorded. The construction heuristic then only fills the gaps, and the soft
 * "Continuity — keep carer in seeded slot" constraint keeps the seed unless a
 * change scores better (leave, a hard limit, a strong preference).
 *
 * <p>Seeds are skipped when the prior carer has left the pool or is unavailable
 * on the day (so seeding never fights leave), and pinned assignments are left
 * untouched (hard pins win). With no prior published rota the seed is empty and
 * the solve falls back to affinity.
 */
@Service
public class ContinuitySeedService {

	private static final Logger logger = LoggerFactory.getLogger(ContinuitySeedService.class);

	/** Pay-cycle length; the equivalent slot one period back is exactly this many days earlier. */
	private static final int CYCLE_DAYS = 28;

	private final ShiftAssignmentRepository shiftAssignmentRepository;

	public ContinuitySeedService(ShiftAssignmentRepository shiftAssignmentRepository) {
		this.shiftAssignmentRepository = shiftAssignmentRepository;
	}

	/**
	 * Seed the given assignments from the region's prior published period. Safe
	 * no-op when there is no prior rota. {@code windowStart}/{@code windowEnd} are
	 * the (already week-snapped) solve window.
	 *
	 * @return number of assignments seeded
	 */
	public int seedFromPriorPeriod(List<ShiftAssignment> assignments, List<Employee> employees,
			String region, LocalDate windowStart, LocalDate windowEnd) {
		List<Object[]> prior;
		try {
			prior = shiftAssignmentRepository.findPriorPublishedAllocation(
					region, windowStart, windowStart.minusDays(CYCLE_DAYS), windowEnd.minusDays(CYCLE_DAYS));
		} catch (Exception e) {
			logger.warn("Continuity seed lookup failed for region {} ({}); solving without a seed. Cause: {}",
					region, windowStart, e.toString());
			return 0;
		}
		if (prior == null || prior.isEmpty()) {
			logger.info("Continuity seed: no prior published rota for region {} before {}; cold solve", region, windowStart);
			return 0;
		}

		// seedByKey: (templateId|priorDate) -> ordered list of employee ids that held that slot
		Map<String, List<Integer>> seedByKey = new HashMap<>();
		for (Object[] row : prior) {
			Integer templateId = ((Number) row[0]).intValue();
			LocalDate date = ((java.sql.Date) row[1]).toLocalDate();
			Integer empId = ((Number) row[2]).intValue();
			seedByKey.computeIfAbsent(key(templateId, date), k -> new ArrayList<>()).add(empId);
		}

		Map<Integer, Employee> pool = new HashMap<>();
		for (Employee e : employees) {
			pool.put(e.getId(), e);
		}
		int seeded = applySeed(assignments, seedByKey, pool);
		logger.info("Continuity seed: {} of {} assignments seeded from region {}'s prior period",
				seeded, assignments.size(), region);
		return seeded;
	}

	/**
	 * Apply a prebuilt seed map to the assignments. Package-visible and pure (no
	 * DB) so it is unit-testable. The seed key for a new assignment on date D from
	 * template T is (T, D-28). Pinned assignments are skipped; a seed carer that
	 * is not in the pool, is unavailable that day, or would break a hard eligibility
	 * rule (gender, required skill, restriction, not one of their services) is skipped
	 * (leaving the slot for construction). Handles 2:1 by consuming the prior slot's carer list.
	 */
	public int applySeed(List<ShiftAssignment> assignments, Map<String, List<Integer>> seedByKey,
			Map<Integer, Employee> pool) {
		// Group new assignments by their prior-slot key so a 2:1 slot's carers are shared out.
		Map<String, List<ShiftAssignment>> byKey = new HashMap<>();
		for (ShiftAssignment sa : assignments) {
			if (sa.isPinned() || sa.isFloating() || sa.getShift() == null || sa.getShift().getShiftTemplate() == null
					|| sa.getShift().getShiftStart() == null) {
				continue;
			}
			// A paired follower (e.g. SLEEP_IN) always takes its leader's carer, which SolverTrigger
			// copies across after seeding. Seeding it separately can lock it to someone other than
			// its leader (the two prior-slot lists can disagree once a carer is skipped), giving
			// one carer both seats of a 2:1 sleep-in.
			if (sa instanceof FollowerShiftAssignment) {
				continue;
			}
			Integer templateId = sa.getShift().getShiftTemplate().getId();
			if (templateId == null) {
				continue;
			}
			LocalDate priorDate = sa.getShift().getShiftStart().minusDays(CYCLE_DAYS);
			byKey.computeIfAbsent(key(templateId, priorDate), k -> new ArrayList<>()).add(sa);
		}

		int seeded = 0;
		for (Map.Entry<String, List<ShiftAssignment>> entry : byKey.entrySet()) {
			List<Integer> priorCarers = seedByKey.get(entry.getKey());
			if (priorCarers == null || priorCarers.isEmpty()) {
				continue;
			}
			int i = 0;
			for (ShiftAssignment sa : entry.getValue()) {
				// find the next prior carer who is valid + available for this assignment's date
				while (i < priorCarers.size()) {
					Employee carer = pool.get(priorCarers.get(i));
					i++;
					if (carer == null) {
						continue; // left the pool
					}
					if (carer.isUnavailableOn(sa.getShift().getShiftStart())) {
						continue; // on leave that day — don't seed, let construction fill
					}
					if (breaksHardEligibility(carer, sa)) {
						// e.g. wrong gender, or not one of the carer's services: don't carry a past
						// rule break forward (and lock it)
						continue;
					}
					sa.setSeededEmployeeId(carer.getId());
					sa.setEmployee(carer); // warm start; construction skips initialised entities
					seeded++;
					break;
				}
			}
		}
		return seeded;
	}

	/**
	 * Would this carer break a HARD eligibility rule on this shift? Same checks the solver
	 * scores (gender, required skills, restricted day / shift type / service, not one of the
	 * carer's services). A carry-over must never lock in a rule break: once seed-locked under
	 * CONTINUITY the solver can't move it, so it stays a hard violation period after period.
	 * Template pin application uses the same check.
	 */
	public static boolean breaksHardEligibility(Employee carer, ShiftAssignment sa) {
		return hardEligibilityReason(carer, sa) != null;
	}

	/** Why this carer can't take this shift under a HARD eligibility rule, or null if they can. */
	public static String hardEligibilityReason(Employee carer, ShiftAssignment sa) {
		com.midco.rota.model.ShiftTemplate t = sa.getShift().getShiftTemplate();
		if (com.midco.rota.opt.RotaConstraintProvider.isGenderMismatch(carer, t.getGender())) {
			return "Wrong gender for this shift (needs " + t.getGender() + ")";
		}
		if (com.midco.rota.opt.RotaConstraintProvider.isMissingRequiredSkill(carer, t.getRequiredSkills())) {
			return "Missing a required skill";
		}
		String restriction = com.midco.rota.opt.RotaConstraintProvider.restrictionBroken(carer, sa);
		if (restriction != null) {
			return "Carer is restricted from this " + restriction;
		}
		if (com.midco.rota.opt.RotaConstraintProvider.isOutsideServices(carer, t)) {
			return "Not one of the carer's services";
		}
		return null;
	}

	private static String key(Integer templateId, LocalDate date) {
		return templateId + "|" + date;
	}

	/**
	 * Variation (V047): pick about {@code pct}% of the carried-over shifts to change hands this
	 * period. Core staff keep theirs: a shift carried over to a PERMANENT carer is never picked,
	 * nor a pinned shift, a lead shift (those are pinned to leads), or a sleep-in (it follows its
	 * long day). A picked shift loses its seed (so it is not locked or pulled back by the
	 * continuity rule) and records who had it, so "Rotated shift kept by the same carer" pushes it
	 * to someone else. The pick is a fixed function of template, date and seat, so the same
	 * period picks the same shifts every run, and each period picks a different set.
	 *
	 * @return number of shifts released for rotation
	 */
	public static int releaseForRotation(List<ShiftAssignment> assignments, int pct) {
		if (pct <= 0) {
			return 0;
		}
		int share = Math.min(pct, 100);
		Map<String, Integer> seatsSeen = new HashMap<>();
		int released = 0;
		for (ShiftAssignment sa : assignments) {
			Employee carer = sa.getEmployee();
			if (!(sa instanceof WorkShiftAssignment) || sa.isPinned() || carer == null
					|| sa.getSeededEmployeeId() == null || !sa.getSeededEmployeeId().equals(carer.getId())
					|| sa.getShift() == null || sa.getShift().getShiftTemplate() == null
					|| sa.getShift().getShiftStart() == null || sa.getShift().getShiftTemplate().getId() == null) {
				continue;
			}
			Integer templateId = sa.getShift().getShiftTemplate().getId();
			LocalDate date = sa.getShift().getShiftStart();
			int seat = seatsSeen.merge(key(templateId, date), 1, Integer::sum);
			if (carer.getContractType() == ContractType.PERMANENT || requiresLead(sa)) {
				continue; // core staff and lead shifts stay
			}
			if (rotationBucket(templateId, date, seat) >= share) {
				continue;
			}
			sa.setRotatedFromEmployeeId(carer.getId());
			sa.setSeededEmployeeId(null);
			sa.setSeedLocked(false);
			sa.setEmployee(null);
			released++;
		}
		return released;
	}

	/** 0-99, spread evenly and fixed for a (template, date, seat). */
	static int rotationBucket(int templateId, LocalDate date, int seat) {
		long h = templateId * 1_000_003L + date.toEpochDay() * 7_919L + seat;
		h ^= h >>> 33;
		h *= 0xff51afd7ed558ccdL;
		h ^= h >>> 33;
		h *= 0xc4ceb9fe1a85ec53L;
		h ^= h >>> 33;
		return (int) Math.floorMod(h, 100L);
	}

	private static boolean requiresLead(ShiftAssignment sa) {
		List<String> required = sa.getShift().getShiftTemplate().getRequiredSkills();
		return required != null && required.stream().anyMatch(r -> r != null && r.trim().equalsIgnoreCase("SHIFT_LEAD"));
	}
}
