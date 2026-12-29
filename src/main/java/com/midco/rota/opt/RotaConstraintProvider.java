package com.midco.rota.opt;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.time.temporal.WeekFields;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.optaplanner.core.api.score.stream.Constraint;
import org.optaplanner.core.api.score.stream.ConstraintCollectors;
import org.optaplanner.core.api.score.stream.ConstraintFactory;
import org.optaplanner.core.api.score.stream.ConstraintProvider;
import org.optaplanner.core.api.score.stream.Joiners;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import com.midco.rota.model.Employee;
import com.midco.rota.model.ShiftAssignment;
import com.midco.rota.model.ShiftTemplate;
import com.midco.rota.model.FollowerShiftAssignment;
import com.midco.rota.model.WorkShiftAssignment;
import com.midco.rota.service.PeriodService;
import com.midco.rota.util.ContractType;
import com.midco.rota.util.Gender;
import com.midco.rota.util.ShiftType;

public class RotaConstraintProvider implements ConstraintProvider {

	@Autowired
	private PeriodService periodService;

	private static final Logger logger = LoggerFactory.getLogger(RotaConstraintProvider.class);

	/**
	 * Anchor for week-of-period maths: the first Monday of the very first pay
	 * period on record (Period 1 = 2025-03-31 → 2025-04-27). Every pay period
	 * in the system is a Mon-aligned 28-day block from this anchor, so
	 * {@code ((daysFromAnchor / 7) % 4) + 1} yields week 1..4 within whichever
	 * period any date falls into. This is used by the permanent-employee
	 * alternating cap so we don't need to inject the rota's period start as a
	 * problem fact.
	 */
	static final LocalDate PERIOD_ANCHOR = LocalDate.of(2025, 3, 31);

	/**
	 * 1..4 week-of-period for the ISO Monday of any date, anchored at
	 * {@link #PERIOD_ANCHOR}. Pre-anchor dates clamp to week 1 (defensive; not
	 * expected in normal use).
	 */
	private static int weekOfPeriod(LocalDate weekMonday) {
		long days = ChronoUnit.DAYS.between(PERIOD_ANCHOR, weekMonday);
		if (days < 0) {
			return 1;
		}
		return (int) ((days / 7) % 4) + 1;
	}

	/**
	 * SLEEP_IN is now a shadow assignment (mirrors its paired LONG_DAY) and is
	 * therefore visible to the constraint streams. Most rules were written when
	 * SLEEP_IN was invisible (null during solving), so they must exclude it or a
	 * SLEEP_IN region becomes massively hard-infeasible. This predicate marks the
	 * assignments those rules still apply to (everything except SLEEP_IN).
	 */
	private static boolean countsAsWork(ShiftAssignment sa) {
		// Data-driven "counts as work" (was: type != SLEEP_IN). A new non-work type
		// (e.g. a salaried shift-lead) is excluded from these rules by seeding its
		// shift_type row with counts_as_work=false — no code change.
		if (sa.getShift() == null || sa.getShift().getShiftTemplate() == null
				|| sa.getShift().getShiftTemplate().getShiftTypeCode() == null) {
			return true;
		}
		return ShiftTypeMeta.countsAsWork(sa.getShift().getShiftTemplate().getShiftTypeCode());
	}

	/**
	 * A slot needs a carer unless it's a follower (shadow) shift, which is filled
	 * automatically by mirroring its leader. Used by the coverage (unassigned)
	 * penalty so genuine slots — including new types like a shift-lead — are pushed
	 * to be filled, while SLEEP_IN followers are not spuriously penalised. For the
	 * six built-ins this matches the old {@code countsAsWork} filter exactly (SLEEP_IN
	 * is the only follower), so it is behaviour-neutral for existing data.
	 */
	private static boolean coverageRequired(ShiftAssignment sa) {
		// A paired follower (e.g. SLEEP_IN mirroring its LONG_DAY) is covered by its leader.
		// Decided by the entity, not the template: a standalone sleep-in, or one left without
		// a long day to pair with, is a genuine work shift that must be covered.
		return !(sa instanceof FollowerShiftAssignment);
	}

	/**
	 * Every constraint the system knows about is registered here, unconditionally.
	 * Whether a constraint actually runs is decided by its weight in the
	 * {@code constraint_setting} table, not by membership of this array.
	 *
	 * <p>That is safe because OptaPlanner compares each constraint weight against
	 * zero when it builds the scoring session and skips zero-weight constraints
	 * before they enter the node network, so a disabled rule costs nothing to
	 * leave registered. Thirteen of these have never been in force and seed as
	 * {@code enabled = false}; see
	 * {@link RotaConstraintConfiguration#INACTIVE_BY_DEFAULT}.
	 *
	 * <p>Do not comment entries out to disable a rule — set its weight to zero, or
	 * {@code enabled = false}, in the database instead. Removing an entry here
	 * while its {@code @ConstraintWeight} remains is harmless, but the reverse
	 * (registering a constraint with no weight) fails at bootstrap.
	 */
	@Override
	public Constraint[] defineConstraints(ConstraintFactory factory) {
		return new Constraint[] {
				// Physical impossibilities
				preventDuplicateAssignments(factory), tooManyEmployeesPerShift(factory),
				noInvalidSameDayShifts(factory), // MOVED: Before noBackToBack
				dayShiftOnlyFollowedBySleepIn(factory), wakingNightThenNextDayShift(factory),
				noBackToBack(factory), noOverlappingShifts(factory), minRestBetweenShifts(factory),

				// Eligibility
				genderConstraint(factory), restrictedDayOfWeekConstraint(factory),
				restrictedShiftTypeConstraint(factory), restrictedServiceConstraint(factory),
				requiredSkillsConstraint(factory), shiftLeadOnCareShift(factory),
				employeeSchedulePatternConstraint(factory),
				weekOnWeekOffPattern(factory), employeeUnavailableConstraint(factory),

				// Working-time limits
				maxHoursPerShiftTypePerDay(factory), limitWeeklyShiftTypeCounts(factory),
				maxWeeklyHoursConstraint(factory), employeeMaxHours(factory),
				maxDaysOnIn4Weeks(factory), minDaysOffIn4Weeks(factory),
				maxConsecutiveWeeksOn(factory), minWeeksOffAfterStreak(factory),
				maxMonthlyHoursWithExclusions(factory),
				maxShiftsPerLocationPerWeek(factory), maxLocationsPerEmployeePerPeriod(factory),

				// Contractual weekly shape (soft since the constraint gap analysis)
				permanentWeeklyAlternatingCap(factory), permanentWeeklyMinimum(factory),

				// Coverage and hours
				unassignedShiftConstraint(factory), rewardAssignedShift(factory),
				minWeeklyHoursConstraint(factory), permanentIdleWeek(factory), penalizeOverloading(factory),
				permanentBelowWeeklyMinimum(factory), permanentBelowUsualEarnings(factory),
				permanentAboveUsualHours(factory), zeroHoursFairShare(factory),
				maxConsecutiveWorkingDays(factory), daysOffAfterLiveInWeek(factory),
				encourageBalancedHours(factory), rewardZeroHoursAssignments(factory),

				// Preferences
				preferedWorkingDaysConstraint(factory), preferedShiftTypeConstraint(factory),
				prioritizedAllocation(factory), lastResortAssignmentPenalty(factory),
				prioritizeHighPriorityLocations(factory),
				serviceMixTarget(factory), carerNewToHouse(factory), carerNeverWorkedAtHouse(factory),
				outsideCarerServices(factory), lowerWeightService(factory),
				carerNeverWorksPattern(factory), carerDoesNotUsuallyWork(factory),
				offUsualDays(factory), awayFromUsualHouse(factory),

				// Continuity of place
				minDaysPerLocationPerWeek(factory), maxDaysPerLocationPerWeek(factory),
				limitLocationChangesPerWeek(factory), penalizeDailyLocationSwitches(factory),
				rewardConsecutiveDaysAtLocation(factory),

				// Continuity of person (seed from prior period) + intra-period weekly consistency
				continuityKeepSeededCarer(factory), weeklyPatternConsistency(factory),
				rotatedShiftKeptBySameCarer(factory), };
	}

	private Constraint penalizeOverloading(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class).filter(sa -> sa.getEmployee() != null)
				.filter(sa -> sa.getEmployee().getMinHrs() != null)
				.filter(RotaConstraintProvider::countsAsWork)
				.groupBy(ShiftAssignment::getEmployee,
						ConstraintCollectors.sumLong(sa -> sa.getShift().getDurationInMins()))
				.filter((emp, totalMins) -> {
					long minMins = emp.getMinHrs().longValue() * 60;
					return totalMins > (minMins * 1.3);
				}).penalizeConfigurable((emp, totalMins) -> {
					long minMins = emp.getMinHrs().longValue() * 60;
					long threshold = (long) (minMins * 1.3);
					long excess = totalMins - threshold;
					int excessHours = (int) (excess / 60);
					return excessHours * excessHours;
				}).asConstraint("Penalize overloading individual employees");
	}

	private Constraint encourageBalancedHours(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class).filter(sa -> sa.getEmployee() != null)
				.filter(RotaConstraintProvider::countsAsWork)
				.groupBy(ShiftAssignment::getEmployee,
						ConstraintCollectors.sumLong(sa -> sa.getShift().getDurationInMins()))
				.rewardConfigurable((emp, totalMins) -> {
					double hours = totalMins / 60.0;
					double min = emp.getMinHrs() != null ? emp.getMinHrs().doubleValue() : 0;
					double max = emp.getMaxHrs() != null ? emp.getMaxHrs().doubleValue() : 999;
					double target = (min + max) / 2.0;
					double distanceFromTarget = Math.abs(hours - target);

					if (distanceFromTarget <= 5) {
						return 100;
					} else if (distanceFromTarget <= 10) {
						return 50;
					} else if (distanceFromTarget <= 20) {
						return 20;
					} else {
						return 5;
					}
				}).asConstraint("Encourage balanced hours around midpoint");
	}

	// ========== HARD CONSTRAINTS ==========

	private Constraint employeeMaxHours(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class).filter(sa -> sa.getEmployee() != null)
				.filter(sa -> sa.getEmployee().getMaxHrs() != null)
				.filter(RotaConstraintProvider::countsAsWork)
				.groupBy(ShiftAssignment::getEmployee, sa -> YearWeek.from(sa.getShift().getShiftStart()),
						ConstraintCollectors.sumLong(sa -> sa.getShift().getDurationInMins()))
				.filter((emp, week, totalMins) -> {
					long maxMins = emp.getMaxHrs().longValue() * 60;
					return totalMins > maxMins;
				}).penalizeConfigurable((emp, week, totalMins) -> {
					long maxMins = emp.getMaxHrs().longValue() * 60;
					long excessMins = totalMins - maxMins;
					return (int) (excessMins / 60);
				}).asConstraint("Max hours per week");
	}

	private Constraint unassignedShiftConstraint(ConstraintFactory factory) {
		return factory.forEachIncludingNullVars(ShiftAssignment.class).filter(sa -> sa.getEmployee() == null)
				.filter(RotaConstraintProvider::coverageRequired)
				.penalizeConfigurable().asConstraint("Unassigned shift");
	}

	private Constraint requiredSkillsConstraint(ConstraintFactory factory) {
		// Hard constraint: an assigned employee must possess every skill the shift template requires.
		// Skill matching is case-insensitive and trim-tolerant. Templates with no required skills are
		// ignored (the common case), so this does not degrade allocation for the bulk of the data.
		return factory.forEachIncludingNullVars(ShiftAssignment.class)
				.filter(sa -> isMissingRequiredSkill(sa.getEmployee(), sa.getShift().getShiftTemplate().getRequiredSkills()))
				.penalizeConfigurable().asConstraint("Missing required skill");
	}

	/** True when the carer lacks at least one of the shift's required skills (case-insensitive, trimmed). */
	public static boolean isMissingRequiredSkill(Employee emp, List<String> required) {
		if (emp == null || required == null || required.isEmpty()) return false;
		List<String> empSkills = emp.getSkills();
		Set<String> have = new HashSet<>();
		if (empSkills != null) {
			for (String s : empSkills) {
				if (s != null) have.add(s.trim().toLowerCase());
			}
		}
		for (String r : required) {
			if (r == null) continue;
			if (!have.contains(r.trim().toLowerCase())) {
				return true; // missing at least one required skill
			}
		}
		return false;
	}

	/**
	 * Supervisor-only: a shift lead marked supervisor for this solve (matched to a service that
	 * has lead shifts — see SolverTrigger.pinLeadShifts) must not be given a care shift, i.e.
	 * any shift whose template does not require SHIFT_LEAD. Covers followers too, so a sleep-in
	 * mirroring a supervisor's long day is caught as well.
	 */
	private Constraint shiftLeadOnCareShift(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null && sa.getEmployee().isSupervisor()
						&& sa.getShift() != null && sa.getShift().getShiftTemplate() != null
						&& !templateRequiresSkill(sa.getShift().getShiftTemplate(), "SHIFT_LEAD"))
				.penalizeConfigurable()
				.asConstraint("Shift lead on care shift");
	}

	private static boolean templateRequiresSkill(com.midco.rota.model.ShiftTemplate template, String skill) {
		List<String> required = template.getRequiredSkills();
		if (required == null) {
			return false;
		}
		for (String r : required) {
			if (r != null && r.trim().equalsIgnoreCase(skill)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * HARD: an employee must not be assigned to a shift that starts on a day they
	 * are unavailable (booked leave, sickness, ...). Availability spans are loaded
	 * as problem facts for the solve window and joined by employee id; the span is
	 * whole-day and inclusive. This is the fix for staff being allocated onto
	 * booked leave.
	 */
	/**
	 * SOFT: keep each carer in the slot they held last period. The pre-solve
	 * continuity seed records {@code seededEmployeeId} per assignment; this
	 * penalises assigning anyone else, so the solver carries the prior period
	 * forward unless a change scores better. This is the person-level continuity
	 * that house-level affinity cannot express. Pure O(1) filter.
	 */
	/**
	 * SOFT (V047 variation): a shift picked to change hands this period
	 * ({@code rotatedFromEmployeeId}, solver_tuning rotateCarryOverPct) went back to the carer
	 * who had it last period. Weight in constraint_setting; below the unassigned penalty, so a
	 * shift nobody else can take still goes to them rather than staying open.
	 */
	private Constraint rotatedShiftKeptBySameCarer(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null && sa.getRotatedFromEmployeeId() != null
						&& sa.getRotatedFromEmployeeId().equals(sa.getEmployee().getId()))
				.penalizeConfigurable()
				.asConstraint("Rotated shift kept by the same carer");
	}

	private Constraint continuityKeepSeededCarer(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null
						&& sa.getSeededEmployeeId() != null
						&& !sa.getSeededEmployeeId().equals(sa.getEmployee().getId()))
				.penalizeConfigurable()
				.asConstraint("Continuity - keep carer in seeded slot");
	}

	/**
	 * Intra-period weekly consistency: reward each pair of shifts the same carer works on
	 * the SAME template in different weeks (a template is one weekday-slot at one service),
	 * so the solver keeps a carer in their weekday-slot across the period instead of
	 * scattering them. Needs no prior-period data, so even a cold solve is internally
	 * stable — this is the intrinsic-continuity lever, not seeding or pins. The reward
	 * compounds (a carer in all 4 weeks of a slot earns 6 pairs), so full consistency is
	 * strongly preferred; tune/disable the weight in Solver Settings.
	 */
	private Constraint weeklyPatternConsistency(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null && sa.getShift() != null
						&& sa.getShift().getShiftTemplate() != null
						&& sa.getShift().getShiftTemplate().getId() != null
						&& coverageRequired(sa))
				.join(ShiftAssignment.class,
						Joiners.equal(ShiftAssignment::getEmployee),
						Joiners.equal(sa -> sa.getShift().getShiftTemplate().getId()),
						Joiners.lessThan(ShiftAssignment::getPlanningId))
				// Repeating a shift the carer's own pattern rules out is not a stable week; without this
				// the reward outweighs the pattern and a two-week rota can never win.
				.filter((a, b) -> WorkPattern.fits(a.getEmployee(), a) && WorkPattern.fits(b.getEmployee(), b))
				.rewardConfigurable()
				.asConstraint("Weekly pattern consistency");
	}

	private Constraint employeeUnavailableConstraint(ConstraintFactory factory) {
		// The pre-solve step (SolverTrigger/RotaController loadData) builds each
		// employee's unavailable-date set from EmployeeAvailability spans clipped
		// to the solve window, so this is an O(1) lookup rather than a stream join.
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null && sa.getShift() != null
						&& sa.getShift().getShiftStart() != null
						&& sa.getEmployee().isUnavailableOn(sa.getShift().getShiftStart()))
				.penalizeConfigurable()
				.asConstraint("Employee unavailable (leave)");
	}

	private Constraint preventDuplicateAssignments(ConstraintFactory factory) {
		return factory.forEachIncludingNullVars(ShiftAssignment.class)
				.filter(assignment -> assignment.getEmployee() != null)
				.groupBy(assignment -> assignment.getShift(), assignment -> assignment.getEmployee(),
						ConstraintCollectors.count())
				.filter((shift, employee, count) -> count > 1).penalizeConfigurable()
				.asConstraint("Duplicate assignment of employee to same shift");
	}

	/*
	 * Eligibility rules (gender, restricted day / shift type / service) apply to EVERY shift a
	 * carer is on, sleep-ins included. They used to skip types that don't count as worked hours
	 * (SLEEP_IN), which was harmless while every sleep-in copied its long-day carer - but an
	 * own-carer sleep-in is chosen by the solver, so women were put on male-only sleep-ins.
	 * Hours/workload rules still skip sleep-ins (their hours aren't worked hours).
	 */
	private Constraint genderConstraint(ConstraintFactory factory) {
		return factory.forEachIncludingNullVars(ShiftAssignment.class)
				.filter(sa -> isGenderMismatch(sa.getEmployee(), sa.getShift().getShiftTemplate().getGender()))
				.penalizeConfigurable().asConstraint("Gender mismatch");
	}

	/**
	 * True when the carer can't work a shift because of its gender requirement. A template
	 * with no gender set (NULL) means ANY: treating NULL as a requirement made every carer a
	 * HARD mismatch, so the solver left those slots empty.
	 */
	public static boolean isGenderMismatch(Employee employee, Gender required) {
		if (required == null || required == Gender.ANY || employee == null) {
			return false;
		}
		return employee.getGender() != required;
	}

	private Constraint restrictedDayOfWeekConstraint(ConstraintFactory factory) {
		return factory.forEachIncludingNullVars(ShiftAssignment.class)
				.filter(sa -> isRestrictedDay(sa.getEmployee(), sa.getShift().getShiftTemplate()))
				.penalizeConfigurable().asConstraint("Restricted day of week");
	}

	private Constraint restrictedShiftTypeConstraint(ConstraintFactory factory) {
		return factory.forEachIncludingNullVars(ShiftAssignment.class)
				.filter(sa -> isRestrictedShiftType(sa.getEmployee(), sa.getShift().getShiftTemplate()))
				.penalizeConfigurable().asConstraint("Restricted Shift Type");
	}

	private Constraint restrictedServiceConstraint(ConstraintFactory factory) {
		return factory.forEachIncludingNullVars(ShiftAssignment.class)
				.filter(sa -> isRestrictedService(sa.getEmployee(), sa.getShift().getShiftTemplate()))
				.penalizeConfigurable().asConstraint("Restricted Service");
	}

	public static boolean isRestrictedDay(Employee emp, ShiftTemplate t) {
		return emp != null && emp.getRestrictedDays() != null && t.getDay() != null
				&& emp.getRestrictedDays().contains(t.getDay());
	}

	public static boolean isRestrictedShiftType(Employee emp, ShiftTemplate t) {
		// getShiftType() is null for a data-driven type with no enum constant; an immutable
		// List.of(...).contains(null) throws NPE (killed the live solve), so guard it — an
		// enum-typed restricted list can never contain null anyway.
		ShiftType type = t.getShiftType();
		return emp != null && type != null && emp.getRestrictedShifts() != null
				&& emp.getRestrictedShifts().contains(type);
	}

	public static boolean isRestrictedService(Employee emp, ShiftTemplate t) {
		return emp != null && emp.getRestrictedService() != null && t.getLocation() != null
				&& emp.getRestrictedService().contains(t.getLocation());
	}

	/**
	 * Which of the carer's restrictions this shift breaks ("day", "shift type", "service", or a
	 * NEVER line of their work pattern), or null. A long day's paired sleep-in is checked too, since it mirrors the long day's carer.
	 */
	public static String restrictionBroken(Employee emp, ShiftAssignment sa) {
		List<ShiftTemplate> templates = new ArrayList<>();
		templates.add(sa.getShift().getShiftTemplate());
		if (sa instanceof WorkShiftAssignment work && work.getPairedFollower() != null) {
			templates.add(work.getPairedFollower().getShift().getShiftTemplate());
		}
		for (ShiftTemplate t : templates) {
			if (isRestrictedDay(emp, t)) {
				return "day";
			}
			if (isRestrictedShiftType(emp, t)) {
				return "shift type";
			}
			if (isRestrictedService(emp, t)) {
				return "service";
			}
		}
		if (WorkPattern.never(emp, sa) || (sa instanceof WorkShiftAssignment work && work.getPairedFollower() != null
				&& WorkPattern.never(emp, work.getPairedFollower()))) {
			return "day, house or shift type (work pattern)";
		}
		return null;
	}

	/**
	 * A carer's hours in one week (Mon-Sun, by shift start date) may not go over their max hours.
	 * Every shift counts, sleep-ins included (V046: Clinton Mariga was on 65.5 worked hours plus
	 * four sleep-ins, 113.5 in all, against a max of 72), except the sleep-ins of a full live-in
	 * week (V049, {@link #workRuns}): there the long days count and the nights are the "living
	 * in". Penalty per minute over, summed across the weeks. Weight and HARD/SOFT in
	 * constraint_setting; when HARD, pins and carry-overs that would go over are left out before
	 * the solve ({@link #overWeeklyMax}). The live-in work is only done for a carer with a week
	 * over max counting every sleep-in ({@link #weeklyExcessMinutes}).
	 */
	private Constraint maxWeeklyHoursConstraint(ConstraintFactory factory) {
		return factory.forEachIncludingNullVars(ShiftAssignment.class).filter(sa -> sa.getEmployee() != null)
				.filter(sa -> sa.getEmployee().getMaxHrs() != null) // no maximum set = nothing to exceed
				.filter(sa -> sa.getShift() != null && sa.getShift().getShiftStart() != null)
				.groupBy(ShiftAssignment::getEmployee, ConstraintCollectors.toList())
				.filter((employee, shifts) -> weeklyExcessMinutes(employee, shifts) > 0)
				.penalizeConfigurable((employee, shifts) -> (int) Math.min(Integer.MAX_VALUE,
						weeklyExcessMinutes(employee, shifts)))
				.asConstraint("Max weekly hours exceeded");
	}

	private Constraint tooManyEmployeesPerShift(ConstraintFactory factory) {
		return factory.forEachIncludingNullVars(ShiftAssignment.class)
				.groupBy(ShiftAssignment::getShift, ConstraintCollectors.count())
				.filter((shift, count) -> count > shift.getShiftTemplate().getEmpCount())
				.penalizeConfigurable().asConstraint("Too many employees for shift");
	}

	private Constraint maxHoursPerShiftTypePerDay(ConstraintFactory factory) {
		// Per-type daily hour caps are data-driven (shift_type.max_hours_per_day); null = no cap.
		return factory.forEachIncludingNullVars(ShiftAssignment.class).filter(sa -> sa.getEmployee() != null)
				.filter(RotaConstraintProvider::countsAsWork)
				.groupBy(sa -> sa.getEmployee(), sa -> sa.getShift().getShiftStart(),
						sa -> sa.getShift().getShiftTemplate().getShiftTypeCode(),
						ConstraintCollectors.sumLong(sa -> sa.getShift().getDurationInMins()))
				.filter((employee, date, code, totalMinutes) -> {
					Integer maxHours = ShiftTypeMeta.maxHoursPerDay(code);
					return maxHours != null && totalMinutes > maxHours * 60L;
				}).penalizeConfigurable((employee, date, code, totalMinutes) -> {
					Integer maxHours = ShiftTypeMeta.maxHoursPerDay(code);
					long maxMins = (maxHours == null ? 0 : maxHours) * 60L;
					return (int) (totalMinutes - maxMins);
				}).asConstraint("Max hours per shift type per day");
	}

	private Constraint limitWeeklyShiftTypeCounts(ConstraintFactory factory) {
		// Per-type weekly count caps are data-driven (shift_type.max_per_week); null = no cap.
		return factory.forEachIncludingNullVars(ShiftAssignment.class).filter(sa -> sa.getEmployee() != null)
				.filter(RotaConstraintProvider::countsAsWork)
				.groupBy(sa -> sa.getEmployee(), sa -> sa.getShift().getShiftTemplate().getShiftTypeCode(),
						sa -> YearWeek.from(sa.getShift().getShiftStart()), ConstraintCollectors.count())
				.filter((emp, code, week, count) -> {
					Integer lim = ShiftTypeMeta.maxPerWeek(code);
					return lim != null && count > lim;
				})
				.penalizeConfigurable((emp, code, week, count) -> {
					Integer lim = ShiftTypeMeta.maxPerWeek(code);
					return count - (lim == null ? 0 : lim);
				})
				.asConstraint("Weekly limit per shift type");
	}

	/**
	 * HARD upper-bound: for every <b>Permanent</b> employee, the combined count
	 * of shifts that aren't LONG_DAY / SLEEP_IN / FLOATING is capped at <b>6 in
	 * odd weeks (1, 3) and 5 in even weeks (2, 4)</b> of the pay period. This
	 * encodes the 6-5-6-5 alternating roster pattern as a strict ceiling.
	 *
	 * <p>The grouping key is the Monday of the shift's ISO week; the
	 * {@link #weekOfPeriod(LocalDate)} helper turns that into 1..4 relative to
	 * the global {@link #PERIOD_ANCHOR}, so the rule works without injecting a
	 * per-rota period start as a problem fact.
	 *
	 * <p>Non-Permanent (ZERO_HOURS etc.) employees are intentionally excluded:
	 * they are governed only by their contract's max-hours / fit, not by this
	 * weekly cap. This replaces the prior flat ≤6 cap entirely.
	 */
	private Constraint permanentWeeklyAlternatingCap(ConstraintFactory factory) {
		final SolverTuning tuning = SolverTuning.current();
		return factory.forEachIncludingNullVars(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null)
				.filter(sa -> sa.getEmployee().getContractType() == ContractType.PERMANENT)
				.filter(sa -> {
					String code = sa.getShift().getShiftTemplate().getShiftTypeCode();
					return code != null && ShiftTypeMeta.countsTowardWeeklyCap(code);
				})
				.groupBy(ShiftAssignment::getEmployee,
						sa -> sa.getShift().getShiftStart().with(DayOfWeek.MONDAY),
						ConstraintCollectors.count())
				.filter((emp, weekMonday, count) -> count > maxForWeek(weekMonday, tuning))
				.penalizeConfigurable(
						(emp, weekMonday, count) -> count - maxForWeek(weekMonday, tuning))
				.asConstraint("Permanent weekly shift cap");
	}

	/**
	 * HARD lower-bound: for every <b>Permanent</b> employee with at least one
	 * qualifying shift in a given week, that count must be ≥ 5. Combined with
	 * the alternating cap above, this enforces a tight {5, 6} range in odd
	 * weeks and {5} in even weeks.
	 *
	 * <p><b>Important — conditional minimum.</b> This constraint fires only
	 * when the employee already has ≥1 qualifying shift in the week. A
	 * Permanent employee with zero qualifying shifts in a week (e.g. on
	 * holiday, restricted from working any day in that week, or simply not yet
	 * allocated by the solver) does <i>not</i> incur a hard violation here. An
	 * unconditional minimum would otherwise create unsatisfiable hard score on
	 * any week where the staffing fit genuinely doesn't allow 5 — exactly the
	 * trap the previous flat-6 cap fell into when it counted pinned shifts.
	 * The existing {@code minWeeklyHoursConstraint} (soft) continues to pull
	 * the solver toward filling such weeks.
	 */
	private Constraint permanentWeeklyMinimum(ConstraintFactory factory) {
		final int MIN_PER_WEEK = SolverTuning.current().getWeeklyMinPerAllocatedWeek();
		return factory.forEachIncludingNullVars(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null)
				.filter(sa -> sa.getEmployee().getContractType() == ContractType.PERMANENT)
				.filter(sa -> {
					String code = sa.getShift().getShiftTemplate().getShiftTypeCode();
					return code != null && ShiftTypeMeta.countsTowardWeeklyCap(code);
				})
				.groupBy(ShiftAssignment::getEmployee,
						sa -> sa.getShift().getShiftStart().with(DayOfWeek.MONDAY),
						ConstraintCollectors.count())
				.filter((emp, weekMonday, count) -> count < MIN_PER_WEEK)
				.penalizeConfigurable(
						(emp, weekMonday, count) -> MIN_PER_WEEK - count)
				.asConstraint("Permanent weekly shift minimum");
	}

	/**
	 * Upper bound for a given week's Monday, taken from the supplied tuning:
	 * the odd-week cap in weeks 1 and 3 of the period, the even-week cap in
	 * weeks 2 and 4. Both values come from the {@code solver_tuning} table.
	 */
	private static int maxForWeek(LocalDate weekMonday, SolverTuning tuning) {
		return tuning.capForWeekOfPeriod(weekOfPeriod(weekMonday));
	}

	private Constraint maxShiftsPerLocationPerWeek(ConstraintFactory factory) {
		final int MAX_NON_FLOATING_SHIFTS = SolverTuning.current().getMaxNonFloatingShiftsPerLocationPerWeek();

		return factory.forEachIncludingNullVars(ShiftAssignment.class).filter(sa -> {
			Employee emp = sa.getEmployee();
			ShiftType type = sa.getShift().getShiftTemplate().getShiftType();
			return emp != null && type != ShiftType.FLOATING;
		}).groupBy(sa -> sa.getEmployee(), sa -> YearWeek.from(sa.getShift().getShiftStart()),
				sa -> sa.getShift().getShiftTemplate().getLocation(), ConstraintCollectors.count())
				.filter((emp, week, location, count) -> count > MAX_NON_FLOATING_SHIFTS)
				.penalizeConfigurable((emp, week, location, count) -> count - MAX_NON_FLOATING_SHIFTS)
				.asConstraint("Max non-floating shifts per location per week");
	}

	// ✅ FIXED: Same-day constraint (handles all same-day logic)
	private Constraint noInvalidSameDayShifts(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class).filter(sa -> sa.getEmployee() != null && sa.getShift() != null)
				.filter(RotaConstraintProvider::countsAsWork)
				.groupBy(ShiftAssignment::getEmployee, sa -> sa.getShift().getShiftStart(),
						ConstraintCollectors.toList())
				.filter((emp, date, dayAssignments) -> !isAllowedDayAssignments(dayAssignments))
				.penalizeConfigurable().asConstraint("No invalid same-day shift combinations");
	}

	/**
	 * Data-driven overlap: no carer works two shifts whose time windows intersect.
	 * Works for ANY shift type (unlike the enum-keyed same-day/back-to-back rules),
	 * so it catches overlaps those miss — e.g. a shift-lead 09:00–17:00 clashing with a
	 * day 08:00–20:00. Contiguous shifts (LONG_DAY 08:00–20:00 then SLEEP_IN 20:00–08:00)
	 * do NOT overlap, so pairing is unaffected — no exemption needed.
	 */
	private Constraint noOverlappingShifts(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null && sa.getShift() != null
						&& sa.getShift().getShiftTemplate() != null)
				.join(ShiftAssignment.class,
						Joiners.equal(ShiftAssignment::getEmployee),
						Joiners.lessThan(ShiftAssignment::getPlanningId))
				.filter((a, b) -> shiftsOverlap(a, b))
				.penalizeConfigurable()
				.asConstraint("Overlapping shifts");
	}

	/**
	 * A day or long day is the carer's only worked shift that date: the one thing that may
	 * follow it is its sleep-in. Stops non-overlapping stacks such as Day 08:00-18:00 then a
	 * waking night 20:00-08:00, which the time-overlap rules allow. Sleep-ins (not counted as
	 * work) are never matched. Weight in constraint_setting (V035).
	 */
	private Constraint dayShiftOnlyFollowedBySleepIn(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null && sa.getShift() != null && countsAsWork(sa))
				.join(ShiftAssignment.class,
						Joiners.equal(ShiftAssignment::getEmployee),
						Joiners.equal(sa -> sa.getShift().getShiftStart()),
						Joiners.lessThan(ShiftAssignment::getPlanningId))
				.filter(RotaConstraintProvider::dayShiftClash)
				.penalizeConfigurable()
				.asConstraint("Day or long day followed by another shift");
	}

	private static final Set<String> DAY_SHIFT_CODES = Set.of("DAY", "LONG_DAY");

	/**
	 * Two shifts of one carer starting the same date, both worked, at least one a day or long
	 * day: not allowed (only a sleep-in may follow a day or long day). Also used before the
	 * solve so pins, carry-overs and seed locks can't hand the solver this clash fixed.
	 */
	public static boolean dayShiftClash(ShiftAssignment a, ShiftAssignment b) {
		if (a == b || a.getShift() == null || b.getShift() == null || a.getShift().getShiftStart() == null
				|| !a.getShift().getShiftStart().equals(b.getShift().getShiftStart())
				|| !countsAsWork(a) || !countsAsWork(b)) {
			return false;
		}
		return DAY_SHIFT_CODES.contains(a.getShift().getShiftTemplate().getShiftTypeCode())
				|| DAY_SHIFT_CODES.contains(b.getShift().getShiftTemplate().getShiftTypeCode());
	}

	/**
	 * After a waking night the carer's only worked shift the next date may be another waking
	 * night: never a day, long day, floating or lead shift straight off a night. A sleep-in
	 * (not counted as work) is fine. Real-life exceptions are added by hand, not planned.
	 * Weight in constraint_setting (V036).
	 */
	private Constraint wakingNightThenNextDayShift(ConstraintFactory factory) {
		// Pairs of the carer's shifts in this rota, plus each shift paired with itself for a waking
		// night in the carer's history the night before (the window's first day).
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null && sa.getShift() != null && countsAsWork(sa))
				.join(ShiftAssignment.class,
						Joiners.equal(ShiftAssignment::getEmployee),
						Joiners.lessThanOrEqual(ShiftAssignment::getPlanningId),
						Joiners.filtering((a, b) -> a == b ? priorWakingNightBefore(a) != null : wakingNightClash(a, b)))
				.penalizeConfigurable()
				.justifyWith((a, b, score) -> a == b
						? org.optaplanner.core.api.score.stream.DefaultConstraintJustification.of(score, priorWakingNightBefore(a), a)
						: org.optaplanner.core.api.score.stream.DefaultConstraintJustification.of(score, inTimeOrder(a, b)))
				.indictWith((a, b) -> a == b ? List.of(a) : List.of(a, b))
				.asConstraint("Shift straight after a waking night");
	}

	/** The waking night in the carer's history the night before {@code next}, when {@code next} can't follow it. */
	private static ShiftAssignment priorWakingNightBefore(ShiftAssignment next) {
		for (ShiftAssignment p : next.getEmployee().getPriorShifts()) {
			if (wakingNightThen(p, next)) {
				return p;
			}
		}
		return null;
	}

	private static Object[] inTimeOrder(ShiftAssignment a, ShiftAssignment b) {
		java.time.LocalDateTime sa = startOf(a), sb = startOf(b);
		return sa != null && sb != null && sb.isBefore(sa) ? new Object[] { b, a } : new Object[] { a, b };
	}

	/**
	 * Two of a carer's shifts breaking a rule between them, {@code a} first. {@code firstIsHistory}:
	 * {@code a} is from the carer's history before the window ({@link Employee#getPriorShifts}),
	 * not in this rota.
	 */
	public record ShiftPair(ShiftAssignment a, ShiftAssignment b, boolean firstIsHistory) {
		java.util.Collection<Object> inRota() {
			return firstIsHistory ? List.of(b) : List.of(a, b);
		}
	}

	/**
	 * Every (waking night, worked non-waking-night shift the next date) for a carer, with their
	 * history in front, so a waking night on the last night of the previous rota counts. Pairs
	 * wholly in the history are left out.
	 */
	public static List<ShiftPair> wakingNightPairs(Employee emp, java.util.Collection<ShiftAssignment> shifts) {
		List<ShiftPair> out = new ArrayList<>();
		List<ShiftAssignment> prior = emp == null ? List.of() : emp.getPriorShifts();
		List<ShiftAssignment> all = withPrior(emp, shifts);
		for (ShiftAssignment next : shifts) {
			for (ShiftAssignment night : all) {
				if (wakingNightThen(night, next)) {
					out.add(new ShiftPair(night, next, containsSame(prior, night)));
				}
			}
		}
		return out;
	}

	private static boolean containsSame(List<ShiftAssignment> list, ShiftAssignment sa) {
		for (ShiftAssignment x : list) {
			if (x == sa) {
				return true;
			}
		}
		return false;
	}

	private static final String WAKING_NIGHT = "WAKING_NIGHT";

	/** One of the pair is a waking night and the other a worked, non-waking-night shift the next date. */
	public static boolean wakingNightClash(ShiftAssignment a, ShiftAssignment b) {
		return wakingNightThen(a, b) || wakingNightThen(b, a);
	}

	private static boolean wakingNightThen(ShiftAssignment night, ShiftAssignment next) {
		if (night == next || night.getShift() == null || next.getShift() == null
				|| night.getShift().getShiftStart() == null || next.getShift().getShiftStart() == null
				|| !WAKING_NIGHT.equals(night.getShift().getShiftTemplate().getShiftTypeCode())
				|| WAKING_NIGHT.equals(next.getShift().getShiftTemplate().getShiftTypeCode())
				|| !countsAsWork(night) || !countsAsWork(next)) {
			return false;
		}
		return night.getShift().getShiftStart().plusDays(1).equals(next.getShift().getShiftStart());
	}

	/**
	 * Pairs that must never be fixed together before the solve (pins, carry-overs, seed and
	 * lead locks): a day shift with another worked shift that date, or a shift straight after
	 * a waking night. Time overlaps are checked separately.
	 */
	public static boolean restClash(ShiftAssignment a, ShiftAssignment b) {
		return dayShiftClash(a, b) || wakingNightClash(a, b);
	}

	// Time-overlap logic lives in the shared ShiftOverlap util, so the solver and the
	// save-time validator (PinValidationService) can never disagree. These stay as thin
	// delegates because several constraints below (overlap, min-rest) call them.
	private static boolean shiftsOverlap(ShiftAssignment a, ShiftAssignment b) {
		return ShiftOverlap.overlaps(a, b);
	}

	private static java.time.LocalDateTime startOf(ShiftAssignment sa) {
		return ShiftOverlap.startOf(sa);
	}

	private static java.time.LocalDateTime endOf(ShiftAssignment sa) {
		return ShiftOverlap.endOf(sa);
	}

	/**
	 * Minimum rest (solver_tuning {@code minRestHours}; 0 = off) between one shift and the
	 * carer's NEXT shift, from actual times. A long day and its paired sleep-in are one block
	 * that ends when the sleep-in ends, so a 07:00 sleep-in finish followed by an 08:00 day
	 * elsewhere is 1 hour's rest. Exception: after a sleep-in, the next shift at the SAME
	 * house needs no rest (live-in pattern: long day, sleep-in, long day), and a long day's own
	 * sleep-in at the same house needs none. Any other shift then a sleep-in (e.g. a day to 20:00
	 * and a 22:00 sleep-in) needs the full rest (V046). Only consecutive shifts are compared, so
	 * the long-day-to-long-day gap of the live-in pattern is never measured.
	 * Overlaps are left to the overlap rule. Weight and hard/soft in constraint_setting (V043).
	 * The carer's first shift in the window is checked against their last one before it (history).
	 */
	private Constraint minRestBetweenShifts(ConstraintFactory factory) {
		// Consecutive pairs of the carer's blocks in this rota (no other block starts between them),
		// plus the carer's first block paired with itself, standing for (last block in their
		// history, first block in the window).
		return factory.forEach(ShiftAssignment.class)
				.filter(RotaConstraintProvider::restBlock)
				.join(ShiftAssignment.class,
						Joiners.equal(ShiftAssignment::getEmployee),
						Joiners.lessThanOrEqual(ShiftAssignment::getPlanningId),
						Joiners.filtering((a, b) -> restBlock(b)
								&& (a == b ? shortRestPair(lastPriorBlock(a), a, minRestMinutes()) : shortRestPair(a, b, minRestMinutes()))))
				.ifNotExists(ShiftAssignment.class,
						Joiners.equal((a, b) -> a.getEmployee(), ShiftAssignment::getEmployee),
						Joiners.filtering((a, b, z) -> z != a && z != b && restBlock(z)
								&& (a == b ? startOf(z).isBefore(startOf(a)) : startsBetween(a, b, z))))
				.penalizeConfigurable()
				.justifyWith((a, b, score) -> a == b
						? org.optaplanner.core.api.score.stream.DefaultConstraintJustification.of(score, lastPriorBlock(a), a)
						: org.optaplanner.core.api.score.stream.DefaultConstraintJustification.of(score, inTimeOrder(a, b)))
				.indictWith((a, b) -> a == b ? List.of(a) : List.of(a, b))
				.asConstraint("Minimum rest between shifts");
	}

	/** The carer's last rest block in their history (latest start), or null. */
	private static ShiftAssignment lastPriorBlock(ShiftAssignment sa) {
		ShiftAssignment last = null;
		for (ShiftAssignment p : sa.getEmployee().getPriorShifts()) {
			if (restBlock(p) && (last == null || startOf(p).isAfter(startOf(last)))) {
				last = p;
			}
		}
		return last;
	}

	/** z starts strictly between the starts of a and b (in either order): a and b are not consecutive. */
	private static boolean startsBetween(ShiftAssignment a, ShiftAssignment b, ShiftAssignment z) {
		java.time.LocalDateTime sa = startOf(a), sb = startOf(b), sz = startOf(z);
		java.time.LocalDateTime lo = sa.isBefore(sb) ? sa : sb, hi = sa.isBefore(sb) ? sb : sa;
		return sz.isAfter(lo) && sz.isBefore(hi);
	}

	/**
	 * A carer's consecutive blocks (in start order, with their history in front) whose rest is
	 * under {@code minRestMins}: what "Minimum rest between shifts" penalises, one per pair. Only
	 * pairs ending in {@code shifts} count; pairs wholly in the history are left out.
	 */
	public static List<ShiftPair> shortRestPairs(Employee emp, java.util.Collection<ShiftAssignment> shifts,
			long minRestMins) {
		List<ShiftPair> out = new ArrayList<>();
		if (minRestMins <= 0) {
			return out;
		}
		List<ShiftAssignment> prior = emp == null ? List.of() : emp.getPriorShifts();
		List<ShiftAssignment> blocks = new ArrayList<>();
		for (ShiftAssignment sa : withPrior(emp, shifts)) {
			if (restBlock(sa)) {
				blocks.add(sa);
			}
		}
		blocks.sort(java.util.Comparator.comparing(RotaConstraintProvider::startOf));
		for (int i = 1; i < blocks.size(); i++) {
			ShiftAssignment first = blocks.get(i - 1), next = blocks.get(i);
			if (containsSame(prior, next)) {
				continue;
			}
			if (shortRestPair(first, next, minRestMins)) {
				out.add(new ShiftPair(first, next, containsSame(prior, first)));
			}
		}
		return out;
	}

	/** solver_tuning minRestHours in minutes; 0 = rule off. */
	public static long minRestMinutes() {
		return Math.max(0, SolverTuning.current().getMinRestHours()) * 60L;
	}

	/** A shift the rest rule looks at: assigned, timed, and not a paired follower (that is part of its leader's block). */
	private static boolean restBlock(ShiftAssignment sa) {
		return sa.getEmployee() != null && sa.getShift() != null && sa.getShift().getShiftTemplate() != null
				&& !(sa instanceof com.midco.rota.model.FollowerShiftAssignment) && startOf(sa) != null && endOf(sa) != null;
	}


	/** The paired sleep-in carried by this leader for the same carer, or null. */
	private static ShiftAssignment carriedSleepIn(ShiftAssignment sa) {
		if (sa instanceof WorkShiftAssignment w && w.getPairedFollower() != null) {
			ShiftAssignment f = w.getPairedFollower();
			if ((f.getEmployee() == null || f.getEmployee() == sa.getEmployee()) && endOf(f) != null) {
				return f; // before the solve the follower takes the leader's carer; during it, mirrors it
			}
		}
		return null;
	}

	/** End of the block: the paired sleep-in's end when it runs later than the shift itself. */
	private static java.time.LocalDateTime blockEnd(ShiftAssignment sa) {
		java.time.LocalDateTime end = endOf(sa);
		ShiftAssignment f = carriedSleepIn(sa);
		return f != null && endOf(f).isAfter(end) ? endOf(f) : end;
	}

	/** The block includes a sleep-in: a sleep-in shift itself, or a long day carrying one. */
	private static boolean endsWithSleepIn(ShiftAssignment sa) {
		return !countsAsWork(sa) || carriedSleepIn(sa) != null;
	}

	/**
	 * Rest from the earlier of the two blocks to the later one is under {@code minRestMins}.
	 * Consecutiveness is the caller's job. Overlaps return false (the overlap rule owns them).
	 */
	public static boolean shortRestPair(ShiftAssignment a, ShiftAssignment b, long minRestMins) {
		if (minRestMins <= 0 || a == null || b == null || a == b) {
			return false;
		}
		ShiftAssignment first = startOf(a).isAfter(startOf(b)) ? b : a;
		ShiftAssignment next = first == a ? b : a;
		long gap = java.time.Duration.between(blockEnd(first), startOf(next)).toMinutes();
		if (gap < 0 || gap >= minRestMins) {
			return false;
		}
		boolean sameHouse = locationKey(first).equals(locationKey(next));
		if (sameHouse && endsWithSleepIn(first)) {
			return false; // after a sleep-in, the next shift at the same house: live-in pattern
		}
		if (sameHouse && isOwnSleepIn(first, next)) {
			return false; // a long day then its sleep-in at the same house
		}
		return true;
	}

	/**
	 * {@code next} is the sleep-in that goes with {@code first}: a non-work shift whose type is
	 * configured as {@code first}'s follower (LONG_DAY then SLEEP_IN, or any pair set up in
	 * Manage Shift Types). A day shift then a sleep-in is not such a pair, so it needs the normal
	 * rest (V046: 61 Victoria, day to 20:00 then a sleep-in from 22:00).
	 */
	private static boolean isOwnSleepIn(ShiftAssignment first, ShiftAssignment next) {
		if (countsAsWork(next)) {
			return false;
		}
		String firstCode = first.getShift().getShiftTemplate().getShiftTypeCode();
		String nextCode = next.getShift().getShiftTemplate().getShiftTypeCode();
		return ShiftTypeMeta.isFollower(nextCode) && firstCode != null && firstCode.equals(ShiftTypeMeta.pairsWith(nextCode));
	}

	/**
	 * Pre-solve check (pins, carry-overs, lead locks): would {@code candidate} sit under the
	 * minimum rest next to the carer's shift just before or just after it in {@code fixed}?
	 * Followers in {@code fixed} are ignored; they are part of their leader's block.
	 */
	public static boolean shortRestNextTo(java.util.Collection<ShiftAssignment> fixed, ShiftAssignment candidate,
			long minRestMins) {
		if (minRestMins <= 0 || candidate.getShift() == null || startOf(candidate) == null || endOf(candidate) == null
				|| candidate instanceof com.midco.rota.model.FollowerShiftAssignment) {
			return false;
		}
		java.time.LocalDateTime start = startOf(candidate);
		ShiftAssignment before = null, after = null;
		for (ShiftAssignment f : fixed) {
			if (f == candidate || f.getShift() == null || f.getShift().getShiftTemplate() == null
					|| f instanceof com.midco.rota.model.FollowerShiftAssignment || startOf(f) == null || endOf(f) == null) {
				continue;
			}
			java.time.LocalDateTime s = startOf(f);
			if (s.isBefore(start) && (before == null || s.isAfter(startOf(before)))) {
				before = f;
			} else if (s.isAfter(start) && (after == null || s.isBefore(startOf(after)))) {
				after = f;
			}
		}
		return (before != null && shortRestPair(before, candidate, minRestMins))
				|| (after != null && shortRestPair(candidate, after, minRestMins));
	}

	// ✅ FIXED: Back-to-back constraint (handles ONLY next-day transitions)
	private Constraint noBackToBack(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.join(ShiftAssignment.class, Joiners.equal(ShiftAssignment::getEmployee),
						Joiners.lessThan(sa -> sa.getShift().getShiftStart()))
				.filter((sa1, sa2) -> countsAsWork(sa1) && countsAsWork(sa2) && areIncompatibleBackToBack(sa1, sa2))
				.penalizeConfigurable()
				.asConstraint("No incompatible back-to-back shifts");
	}

	private Constraint maxDaysOnIn4Weeks(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null && sa.getEmployee().getDaysOn() != null
						&& sa.getEmployee().getDaysOn() > 0)
				.groupBy(ShiftAssignment::getEmployee,
						ConstraintCollectors.countDistinct(sa -> sa.getShift().getShiftStart()))
				.filter((employee, daysWorked) -> daysWorked > employee.getDaysOn())
				.penalizeConfigurable((employee, daysWorked) -> daysWorked - employee.getDaysOn())
				.asConstraint("Too many working days in 4-week cycle");
	}

	private Constraint minDaysOffIn4Weeks(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null && sa.getEmployee().getDaysOff() != null
						&& sa.getEmployee().getDaysOff() > 0)
				.groupBy(ShiftAssignment::getEmployee,
						ConstraintCollectors.countDistinct(sa -> sa.getShift().getShiftStart()))
				.filter((employee, daysWorked) -> {
					int totalDays = 28;
					int daysOff = totalDays - daysWorked;
					return daysOff < employee.getDaysOff();
				}).penalizeConfigurable((employee, daysWorked) -> {
					int totalDays = 28;
					int actualDaysOff = totalDays - daysWorked;
					return employee.getDaysOff() - actualDaysOff;
				}).asConstraint("Not enough rest days in 4-week cycle");
	}

	private Constraint maxConsecutiveWeeksOn(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null && sa.getEmployee().getWeekOn() != null
						&& sa.getEmployee().getWeekOn() > 0)
				.groupBy(ShiftAssignment::getEmployee, sa -> YearWeek.from(sa.getShift().getShiftStart()))
				.groupBy((employee, week) -> employee, ConstraintCollectors.toList((employee, week) -> week))
				.filter((employee, weeksList) -> {
					int maxConsecutive = calculateMaxConsecutiveWeeks(weeksList);
					return maxConsecutive > employee.getWeekOn();
				}).penalizeConfigurable((employee, weeksList) -> {
					int maxConsecutive = calculateMaxConsecutiveWeeks(weeksList);
					return maxConsecutive - employee.getWeekOn();
				}).asConstraint("Too many consecutive weeks worked");
	}

	private Constraint minWeeksOffAfterStreak(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null && sa.getEmployee().getWeekOn() != null
						&& sa.getEmployee().getWeekOff() != null && sa.getEmployee().getWeekOn() > 0
						&& sa.getEmployee().getWeekOff() > 0)
				.groupBy(ShiftAssignment::getEmployee, sa -> YearWeek.from(sa.getShift().getShiftStart()))
				.groupBy((employee, week) -> employee, ConstraintCollectors.toList((employee, week) -> week))
				.filter((employee, weeksList) -> hasInsufficientWeeksOff(employee, weeksList))
				.penalizeConfigurable().asConstraint("Insufficient weeks off after work streak");
	}

	private Constraint maxMonthlyHoursWithExclusions(ConstraintFactory factory) {
		final long capMinutes = SolverTuning.current().getMonthlyHoursCap() * 60L;

		return factory.forEach(ShiftAssignment.class).filter(sa -> sa.getEmployee() != null)
				.filter(RotaConstraintProvider::countsAsWork)
				.groupBy(ShiftAssignment::getEmployee,
						ConstraintCollectors.sumLong(sa -> sa.getShift().getDurationInMins()))
				.filter((employee, totalMinutes) -> totalMinutes > capMinutes)
				.penalizeConfigurable(
						(employee, totalMinutes) -> (int) Math.min(Integer.MAX_VALUE, (totalMinutes - capMinutes) / 60))
				.asConstraint("Monthly hours cap");
	}

	// ========== SOFT CONSTRAINTS ==========

	private Constraint rewardAssignedShift(ConstraintFactory factory) {
		return factory.forEachIncludingNullVars(ShiftAssignment.class).filter(sa -> sa.getEmployee() != null)
				.rewardConfigurable().asConstraint("Assigned shift");
	}

	/**
	 * A permanent carer's week with no shifts at all. The two minimum rules ("Min weekly
	 * hours not met", "Permanent weekly shift minimum") only see weeks where the carer
	 * already has a shift, so an empty week used to cost nothing: a first shift of the week
	 * cost ~0.8-1.2M in minimum-rule penalties, so the solver piled hours onto people
	 * already working and left others (e.g. new joiners) on zero. This prices the empty
	 * week like a 0-hour week: penalty = minutes of the carer's weekly minimum, times the
	 * weight in constraint_setting (V030 sets 722, so a 37.5h contract costs ~1.6M, the
	 * SPREAD price of a 0-hour, 0-shift week). Tune it in the database, not here.
	 *
	 * <p>Not applied to: supervisors (lead shifts only), carers blocked on all 7 days, or
	 * days on recorded leave (the minimum is pro-rated by available days; a full week of
	 * leave costs nothing). Unrecorded leave can't be seen, so keep employee_availability
	 * up to date, or switch the rule off in constraint_setting.
	 */
	private Constraint permanentIdleWeek(ConstraintFactory factory) {
		return factory.forEachIncludingNullVars(ShiftAssignment.class)
				.filter(sa -> sa.getShift() != null && sa.getShift().getShiftStart() != null)
				.groupBy(sa -> weekStart(sa.getShift().getShiftStart()))
				.join(Employee.class, Joiners.filtering((week, emp) -> idleWeekMinutes(emp, week) > 0))
				.ifNotExists(ShiftAssignment.class,
						Joiners.equal((week, emp) -> emp, ShiftAssignment::getEmployee),
						Joiners.equal((week, emp) -> week, sa -> weekStart(sa.getShift().getShiftStart())),
						Joiners.filtering((week, emp, sa) -> countsAsWork(sa))) // sleep-ins alone don't count
				.penalizeConfigurable((week, emp) -> idleWeekMinutes(emp, week))
				.asConstraint("Permanent idle week");
	}

	/**
	 * Minutes of weekly minimum a permanent carer would miss by having no shifts in the
	 * week starting {@code weekMonday}, pro-rated for days on recorded leave. 0 when the
	 * rule doesn't apply to this carer.
	 */
	public static int idleWeekMinutes(Employee emp, LocalDate weekMonday) {
		return weeklyMinimumMinutes(emp, weekMonday);
	}

	// ---------- Hours fairness (V030). Weights and the earnings floor % live in the database. ----------

	/** Permanent, active, not a supervisor lead, and not restricted on every day. */
	private static boolean fairnessPermanent(Employee emp) {
		if (emp == null || !emp.isActive() || emp.isSupervisor() || emp.getContractType() != ContractType.PERMANENT) {
			return false;
		}
		java.util.List<DayOfWeek> blocked = emp.getRestrictedDays();
		return blocked == null || new java.util.HashSet<>(blocked).size() < 7; // blocked every day: respect the data
	}

	/** Days of the week starting {@code weekMonday} not on recorded leave. */
	private static int availableDays(Employee emp, LocalDate weekMonday) {
		int available = 0;
		for (int i = 0; i < 7; i++) {
			if (!emp.isUnavailableOn(weekMonday.plusDays(i))) {
				available++;
			}
		}
		return available;
	}

	/** Contracted weekly minimum in minutes, pro-rated for leave. 0 when not applicable. */
	public static int weeklyMinimumMinutes(Employee emp, LocalDate weekMonday) {
		if (!fairnessPermanent(emp) || emp.getMinHrs() == null || emp.getMinHrs().signum() <= 0) {
			return 0;
		}
		return (int) Math.round(emp.getMinHrs().doubleValue() * 60 * availableDays(emp, weekMonday) / 7.0);
	}

	/** {@code floorPct}% of usual (People Planner) weekly hours in minutes, pro-rated for leave. 0 when not applicable. */
	public static int earningsFloorMinutes(Employee emp, LocalDate weekMonday, int floorPct) {
		if (floorPct <= 0 || !fairnessPermanent(emp) || emp.getBaselineWeeklyHours() == null) {
			return 0;
		}
		return (int) Math.round(emp.getBaselineWeeklyHours().doubleValue() * 60 * floorPct / 100.0
				* availableDays(emp, weekMonday) / 7.0);
	}

	/** Usual weekly hours in minutes: the People Planner baseline, never below the contracted minimum. 0 when not applicable. */
	public static int usualCapMinutes(Employee emp) {
		if (!fairnessPermanent(emp)) {
			return 0;
		}
		double base = emp.getBaselineWeeklyHours() == null ? 0 : emp.getBaselineWeeklyHours().doubleValue();
		double min = emp.getMinHrs() == null ? 0 : emp.getMinHrs().doubleValue();
		return (int) Math.round(Math.max(base, min) * 60);
	}

	/** Weeks with shifts but under the contracted minimum (the empty-week half is "Permanent idle week"). */
	private Constraint permanentBelowWeeklyMinimum(ConstraintFactory factory) {
		return weeklyWorkMinutes(factory)
				.filter((emp, week, mins) -> mins < weeklyMinimumMinutes(emp, week))
				.penalizeConfigurable((emp, week, mins) -> (int) (weeklyMinimumMinutes(emp, week) - mins))
				.asConstraint("Permanent below weekly minimum");
	}

	/** Keep earnings: a week below the floor % of the carer's usual hours (solver_tuning permanentEarningsFloorPct). */
	private Constraint permanentBelowUsualEarnings(ConstraintFactory factory) {
		return weeklyWorkMinutes(factory)
				.filter((emp, week, mins) -> mins < earningsFloorMinutes(emp, week,
						SolverTuning.current().getPermanentEarningsFloorPct()))
				.penalizeConfigurable((emp, week, mins) -> (int) (earningsFloorMinutes(emp, week,
						SolverTuning.current().getPermanentEarningsFloorPct()) - mins))
				.asConstraint("Permanent below usual earnings");
	}

	/** Beyond their usual hours, extra work should go to zero-hours staff rather than pile onto one permanent. */
	private Constraint permanentAboveUsualHours(ConstraintFactory factory) {
		return weeklyWorkMinutes(factory)
				.filter((emp, week, mins) -> usualCapMinutes(emp) > 0 && mins > usualCapMinutes(emp))
				.penalizeConfigurable((emp, week, mins) -> (int) (mins - usualCapMinutes(emp)))
				.asConstraint("Permanent above usual hours");
	}

	/** Spread zero-hours work evenly: penalise each zero-hours carer's weekly hours squared. */
	private Constraint zeroHoursFairShare(ConstraintFactory factory) {
		return weeklyWorkMinutes(factory)
				.filter((emp, week, mins) -> emp.isActive() && !emp.isSupervisor()
						&& emp.getContractType() == ContractType.ZERO_HOURS)
				.penalizeConfigurable((emp, week, mins) -> zeroHoursShareCost(mins))
				.asConstraint("Zero-hours fair share");
	}

	/**
	 * Compliance 6:1 - no carer works 7 days in a row, whatever their contract (see
	 * {@link #sixOneApplies}). Counts every shift's start date
	 * (sleep-ins included) across week boundaries, so two weeks can't chain into 12 days.
	 * One match per 7-day run (8 days in a row = 2). Weight/severity in constraint_setting
	 * (V031, HARD): a slot with no compliant carer is left empty rather than break it.
	 * Days just before the window count from the carer's history ({@link Employee#getPriorShifts});
	 * only days inside the window are penalised.
	 * <p>One exception (V049): a full live-in week, exactly 7 days in a row each of which is a
	 * long day plus its own sleep-in at one house and nothing else ({@link #workRuns}). It is
	 * followed by days off ("Days off after a live-in week").
	 */
	private Constraint maxConsecutiveWorkingDays(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null && sa.getShift() != null && sa.getShift().getShiftStart() != null)
				.filter(sa -> sixOneApplies(sa.getEmployee()))
				.groupBy(ShiftAssignment::getEmployee, ConstraintCollectors.toList())
				.filter((emp, shifts) -> sixOneBreaches(emp, shifts) > 0)
				.penalizeConfigurable((emp, shifts) -> sixOneBreaches(emp, shifts))
				.asConstraint("Max 6 consecutive working days");
	}

	/**
	 * After a full live-in week (the one 7-day run 6:1 allows, {@link #workRuns}) the carer has
	 * solver_tuning daysOffAfterLiveIn days off (V049). One match per day worked inside that
	 * window. Weight and HARD/SOFT in constraint_setting.
	 */
	private Constraint daysOffAfterLiveInWeek(ConstraintFactory factory) {
		final int daysOff = SolverTuning.current().getDaysOffAfterLiveIn();
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null && sa.getShift() != null && sa.getShift().getShiftStart() != null)
				.filter(sa -> sixOneApplies(sa.getEmployee()))
				.groupBy(ShiftAssignment::getEmployee, ConstraintCollectors.toList())
				.filter((emp, shifts) -> liveInRestBreaches(emp, shifts, daysOff) > 0)
				.penalizeConfigurable((emp, shifts) -> liveInRestBreaches(emp, shifts, daysOff))
				.asConstraint("Days off after a live-in week");
	}

	/**
	 * Regulars first: per shift, 100 - the carer's familiarity with the house (People Planner
	 * share of their work there, see HouseHistoryService): 0 for one of their own houses, 100
	 * for a stranger, in between for a house that is a small sideline for them. Only tracked
	 * houses are judged. Weight in constraint_setting (V033): a stranger costs more than the
	 * hours-fairness and house-mix rules, far less than an unfilled slot, so the house's own
	 * regulars get its shifts first. A paired follower (sleep-in) mirrors its leader and isn't
	 * counted again.
	 */
	private Constraint carerNewToHouse(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null && sa.getShift() != null
						&& !(sa instanceof com.midco.rota.model.FollowerShiftAssignment)
						&& com.midco.rota.service.HouseHistoryService.newcomerPenalty(sa.getEmployee(), sa.getShift().getShiftTemplate()) > 0)
				.penalizeConfigurable(sa -> com.midco.rota.service.HouseHistoryService.newcomerPenalty(sa.getEmployee(), sa.getShift().getShiftTemplate()))
				.asConstraint("Carer new to this house");
	}

	/**
	 * A carer with no People Planner shift at all at a tracked house is never placed there: the
	 * slot stays open for the team to cover, with a shadow shift first. Weight and hard/soft in
	 * constraint_setting (V034). Lead shifts and untracked houses are exempt (see
	 * HouseHistoryService.neverWorkedAt); a paired follower mirrors its leader.
	 */
	private Constraint carerNeverWorkedAtHouse(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null && sa.getShift() != null
						&& !(sa instanceof com.midco.rota.model.FollowerShiftAssignment)
						&& com.midco.rota.service.HouseHistoryService.neverWorkedAt(sa.getEmployee(), sa.getShift().getShiftTemplate()))
				.penalizeConfigurable()
				.asConstraint("Carer never worked at this house");
	}

	/**
	 * A carer only works at the houses in their services (preferred_service, weight > 0); a carer
	 * with no services listed may work anywhere in their region. New staff get their houses by
	 * having them listed. Weight and hard/soft in constraint_setting (V038). Lead shifts are
	 * exempt (pinned to the service's leads); a paired follower mirrors its leader.
	 */
	private Constraint outsideCarerServices(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null && sa.getShift() != null
						&& !(sa instanceof com.midco.rota.model.FollowerShiftAssignment)
						&& isOutsideServices(sa.getEmployee(), sa.getShift().getShiftTemplate()))
				.penalizeConfigurable()
				.asConstraint("Not one of the carer's services");
	}

	/** True when this house is not one of the carer's services (see {@link #outsideCarerServices}). */
	public static boolean isOutsideServices(Employee emp, com.midco.rota.model.ShiftTemplate t) {
		return emp != null && t != null && !isLeadShift(t) && !emp.worksAtService(t.getLocation());
	}

	/**
	 * Priority by weight: per shift, 100 - the carer's weight at the house, so a slot goes to
	 * the carer who lists it highest. "Service mix target" spreads each carer's shifts by the
	 * same weights. 0 for carers with no services listed. Weight in constraint_setting (V038).
	 */
	private Constraint lowerWeightService(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null && sa.getShift() != null
						&& !(sa instanceof com.midco.rota.model.FollowerShiftAssignment)
						&& serviceWeightGap(sa.getEmployee(), sa.getShift().getShiftTemplate()) > 0)
				.penalizeConfigurable(sa -> serviceWeightGap(sa.getEmployee(), sa.getShift().getShiftTemplate()))
				.asConstraint("Lower-weight service");
	}

	/** 100 - the carer's weight at this house (0 when they list no services, or for lead shifts). */
	public static int serviceWeightGap(Employee emp, com.midco.rota.model.ShiftTemplate t) {
		if (emp == null || t == null || isLeadShift(t) || !emp.hasServicePreferences()) {
			return 0;
		}
		return Math.max(0, 100 - Math.min(100, emp.getServiceWeightage(t.getLocation())));
	}

	/**
	 * Work patterns (carer_work_pattern, V051). Four rules, weights and hard/soft in
	 * constraint_setting: a pattern confirmed as never worked, a day or a shift type at a house
	 * the carer doesn't normally do, a day outside their usual days (2- and 4-week rotas
	 * included), and a day they are normally at another house. See {@link WorkPattern}.
	 */
	private Constraint carerNeverWorksPattern(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> WorkPattern.never(sa.getEmployee(), sa))
				.penalizeConfigurable()
				.asConstraint("Carer never works this pattern");
	}

	private Constraint carerDoesNotUsuallyWork(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> WorkPattern.avoided(sa.getEmployee(), sa))
				.penalizeConfigurable()
				.asConstraint("Carer does not usually work this");
	}

	private Constraint offUsualDays(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> WorkPattern.offUsualDays(sa.getEmployee(), sa))
				.penalizeConfigurable()
				.asConstraint("Off the carer's usual days");
	}

	private Constraint awayFromUsualHouse(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> WorkPattern.awayFromUsualHouse(sa.getEmployee(), sa))
				.penalizeConfigurable()
				.asConstraint("Away from the usual house for the day");
	}

	/** A shift that requires the SHIFT_LEAD skill. */
	public static boolean isLeadShift(com.midco.rota.model.ShiftTemplate t) {
		List<String> required = t.getRequiredSkills();
		return required != null && required.stream().anyMatch(s -> s != null && s.trim().equalsIgnoreCase("SHIFT_LEAD"));
	}

	/**
	 * Pre-solve check (pins, carry-overs, lead locks): would giving {@code emp} the shifts in
	 * {@code adding} (a shift and its sleep-in) on top of {@code held} take any of those weeks
	 * over their max hours? Counted the way "Max weekly hours exceeded" counts: every shift,
	 * sleep-ins included, Mon-Sun by start date, except in a full live-in week. False when the
	 * carer has no max set.
	 */
	public static boolean overWeeklyMax(Employee emp, java.util.Collection<ShiftAssignment> held,
			java.util.Collection<ShiftAssignment> adding) {
		return overWeeklyMax(emp, held, adding, Set.of());
	}

	/**
	 * As {@link #overWeeklyMax(Employee, java.util.Collection, java.util.Collection)}, with the
	 * dates of live-in weeks the carer is pinned or carried over for ({@link #plannedLiveInWeekDates}).
	 * Pins go in one day at a time, so a live-in week is only complete at its 7th day: on those
	 * dates the sleep-ins are left out from the first day. SolverTrigger releases anything still
	 * over once everything fixed is in, in case the week did not all go in.
	 */
	public static boolean overWeeklyMax(Employee emp, java.util.Collection<ShiftAssignment> held,
			java.util.Collection<ShiftAssignment> adding, Set<LocalDate> plannedLiveIn) {
		if (emp == null || emp.getMaxHrs() == null || adding.isEmpty()) {
			return false;
		}
		long capMins = emp.getMaxHrs().longValue() * 60;
		java.util.Set<YearWeek> weeks = new HashSet<>();
		for (ShiftAssignment sa : adding) {
			if (sa.getShift() != null && sa.getShift().getShiftStart() != null) {
				weeks.add(YearWeek.from(sa.getShift().getShiftStart()));
			}
		}
		List<ShiftAssignment> all = new ArrayList<>(held);
		all.addAll(adding);
		Map<YearWeek, Long> minsByWeek = weeklyMinutes(emp, all, plannedLiveIn);
		return weeks.stream().anyMatch(wk -> minsByWeek.getOrDefault(wk, 0L) > capMins);
	}

	/**
	 * Dates of the live-in weeks a carer is set up for before the solve: given the long days
	 * (leaders with a paired sleep-in) they are pinned or carried over to, the first 7 days of
	 * every run of 7 or more consecutive days at one house.
	 */
	public static Set<LocalDate> plannedLiveInWeekDates(java.util.Collection<? extends ShiftAssignment> leaders) {
		Map<String, java.util.TreeSet<LocalDate>> byHouse = new java.util.HashMap<>();
		for (ShiftAssignment sa : leaders) {
			if (sa instanceof WorkShiftAssignment w && w.getPairedFollower() != null && sa.getShift() != null
					&& sa.getShift().getShiftStart() != null && sa.getShift().getShiftTemplate() != null) {
				byHouse.computeIfAbsent(sa.getShift().getShiftTemplate().getLocation(), k -> new java.util.TreeSet<>())
						.add(sa.getShift().getShiftStart());
			}
		}
		Set<LocalDate> out = new HashSet<>();
		for (java.util.TreeSet<LocalDate> dates : byHouse.values()) {
			List<LocalDate> run = new ArrayList<>();
			for (LocalDate d : dates) {
				if (!run.isEmpty() && !run.get(run.size() - 1).plusDays(1).equals(d)) {
					run.clear();
				}
				run.add(d);
				if (run.size() == LIVE_IN_WEEK_DAYS) {
					out.addAll(run);
				}
			}
		}
		return out;
	}

	// ========== LIVE-IN WEEKS (V049) ==========

	/** A live-in week: the one run of consecutive days 6:1 allows. */
	public static final int LIVE_IN_WEEK_DAYS = 7;

	/**
	 * One run of consecutive working days for a carer (any shift, sleep-ins included, by start
	 * date). {@code liveInHouse} is set when every day of the run is a live-in day at that one
	 * house; {@code liveInWeek} when such a run is exactly {@link #LIVE_IN_WEEK_DAYS} long.
	 */
	public record WorkRun(LocalDate first, LocalDate last, int days, String liveInHouse) {
		public boolean liveInWeek() {
			return liveInHouse != null && days == LIVE_IN_WEEK_DAYS;
		}

		boolean contains(LocalDate d) {
			return !d.isBefore(first) && !d.isAfter(last);
		}
	}

	/**
	 * The house when a carer's shifts on one date are exactly a leader shift and its own paired
	 * follower (a long day 07:00-22:00 and its sleep-in 22:00-07:00): the way a live-in day is
	 * set up. Null for anything else, including a day with any other shift.
	 */
	static String liveInHouse(List<ShiftAssignment> day) {
		if (day.size() != 2) {
			return null;
		}
		WorkShiftAssignment leader = null;
		FollowerShiftAssignment follower = null;
		for (ShiftAssignment sa : day) {
			if (sa instanceof WorkShiftAssignment w) {
				leader = w;
			} else if (sa instanceof FollowerShiftAssignment f) {
				follower = f;
			}
		}
		if (leader == null || follower == null || leader.getShift().getShiftTemplate() == null
				|| follower.getShift().getShiftTemplate() == null) {
			return null;
		}
		ShiftTemplate lt = leader.getShift().getShiftTemplate();
		ShiftTemplate ft = follower.getShift().getShiftTemplate();
		// Linked in the solver; on a saved rota the link may not be set, so fall back to what the
		// linker pairs on: same house, same date, a configured leader/follower pair of types.
		boolean paired = leader.getPairedFollower() == follower
				|| (lt.getLocation() != null && lt.getLocation().equals(ft.getLocation())
						&& ShiftTypeMeta.isLeaderFollowerPair(lt.getShiftTypeCode(), ft.getShiftTypeCode()));
		return paired ? lt.getLocation() : null;
	}

	/** One carer's shifts by start date, each shift once (the same entity may be passed twice). */
	private static java.util.TreeMap<LocalDate, List<ShiftAssignment>> byDate(java.util.Collection<ShiftAssignment> shifts) {
		java.util.TreeMap<LocalDate, List<ShiftAssignment>> out = new java.util.TreeMap<>();
		Set<ShiftAssignment> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		for (ShiftAssignment sa : shifts) {
			if (sa != null && sa.getShift() != null && sa.getShift().getShiftStart() != null && seen.add(sa)) {
				out.computeIfAbsent(sa.getShift().getShiftStart(), k -> new ArrayList<>()).add(sa);
			}
		}
		return out;
	}

	/** A carer's runs of consecutive working days, in date order. */
	public static List<WorkRun> workRuns(java.util.Collection<ShiftAssignment> shifts) {
		return workRuns(byDate(shifts));
	}

	private static List<WorkRun> workRuns(java.util.TreeMap<LocalDate, List<ShiftAssignment>> byDate) {
		List<WorkRun> runs = new ArrayList<>();
		LocalDate first = null, prev = null;
		String house = null;
		boolean allLiveIn = true;
		for (Map.Entry<LocalDate, List<ShiftAssignment>> e : byDate.entrySet()) {
			LocalDate d = e.getKey();
			String h = liveInHouse(e.getValue());
			if (prev == null || !prev.plusDays(1).equals(d)) {
				if (prev != null) {
					runs.add(run(first, prev, allLiveIn ? house : null));
				}
				first = d;
				house = h;
				allLiveIn = h != null;
			} else if (h == null || !h.equals(house)) {
				allLiveIn = false;
			}
			prev = d;
		}
		if (prev != null) {
			runs.add(run(first, prev, allLiveIn ? house : null));
		}
		return runs;
	}

	private static WorkRun run(LocalDate first, LocalDate last, String house) {
		return new WorkRun(first, last, (int) ChronoUnit.DAYS.between(first, last) + 1, house);
	}

	/**
	 * Days that break 6:1: the 7th and later day of every run, except a full live-in week.
	 * Same count as {@link #sevenDayRuns} for a carer with no live-in week.
	 */
	public static List<LocalDate> sixOneBreachDays(java.util.Collection<ShiftAssignment> shifts) {
		List<LocalDate> out = new ArrayList<>();
		if (longestRun(shifts) < 7) {
			return out;
		}
		for (WorkRun r : workRuns(shifts)) {
			if (!r.liveInWeek()) {
				for (LocalDate d = r.first().plusDays(6); !d.isAfter(r.last()); d = d.plusDays(1)) {
					out.add(d);
				}
			}
		}
		return out;
	}

	public static int sixOneBreaches(java.util.Collection<ShiftAssignment> shifts) {
		int n = 0;
		if (longestRun(shifts) < 7) {
			return 0;
		}
		for (WorkRun r : workRuns(shifts)) {
			if (!r.liveInWeek() && r.days() > 6) {
				n += r.days() - 6;
			}
		}
		return n;
	}

	/**
	 * Days worked within {@code daysOff} days after a full live-in week (the day straight after
	 * is never worked: it would make the run 8 days, a 6:1 breach). {@code daysOff} 0 = off.
	 */
	public static List<LocalDate> liveInRestBreachDays(java.util.Collection<ShiftAssignment> shifts, int daysOff) {
		List<LocalDate> out = new ArrayList<>();
		if (daysOff <= 0 || longestRun(shifts) < LIVE_IN_WEEK_DAYS) {
			return out; // no live-in week without 7 days in a row
		}
		java.util.TreeMap<LocalDate, List<ShiftAssignment>> byDate = byDate(shifts);
		for (WorkRun r : workRuns(byDate)) {
			if (r.liveInWeek()) {
				for (int i = 1; i <= daysOff; i++) {
					if (byDate.containsKey(r.last().plusDays(i))) {
						out.add(r.last().plusDays(i));
					}
				}
			}
		}
		return out;
	}

	public static int liveInRestBreaches(java.util.Collection<ShiftAssignment> shifts, int daysOff) {
		return liveInRestBreachDays(shifts, daysOff).size();
	}

	/**
	 * Most days in a row worked (any shift). Cheap: day numbers in a small sorted array, so the
	 * rules above only build runs and live-in days for a carer who reaches 7.
	 */
	static int longestRun(java.util.Collection<ShiftAssignment> shifts) {
		long[] days = new long[shifts.size()];
		int n = 0;
		for (ShiftAssignment sa : shifts) {
			if (sa != null && sa.getShift() != null && sa.getShift().getShiftStart() != null) {
				days[n++] = sa.getShift().getShiftStart().toEpochDay();
			}
		}
		java.util.Arrays.sort(days, 0, n);
		int best = n == 0 ? 0 : 1, run = 1;
		for (int i = 1; i < n; i++) {
			if (days[i] == days[i - 1]) {
				continue;
			}
			run = days[i] == days[i - 1] + 1 ? run + 1 : 1;
			best = Math.max(best, run);
		}
		return best;
	}

	/**
	 * Some week over the carer's max counting every shift, sleep-ins included, history too. Leaving
	 * a live-in week's nights out only lowers a week, so when this is false nothing is over.
	 */
	private static boolean anyWeekOverCountingAll(Employee emp, java.util.Collection<ShiftAssignment> shifts) {
		long capMins = emp.getMaxHrs().longValue() * 60;
		Map<YearWeek, Long> mins = new java.util.HashMap<>(8);
		for (java.util.Collection<ShiftAssignment> part : List.of(emp.getPriorShifts(), shifts)) {
			for (ShiftAssignment sa : part) {
				if (sa.getShift() != null && sa.getShift().getShiftStart() != null
						&& mins.merge(YearWeek.from(sa.getShift().getShiftStart()), sa.getShift().getDurationInMins(), Long::sum) > capMins) {
					return true;
				}
			}
		}
		return false;
	}

	// ========== ACROSS THE PERIOD START ==========

	/**
	 * Days before a window that a carer's history covers: a live-in week, its days off and the day
	 * before the week (to tell a 7-day run from a longer one). Enough for 6:1 (6 days), minimum
	 * rest and a waking night the night before.
	 */
	public static int historyDays() {
		return LIVE_IN_WEEK_DAYS + Math.max(0, SolverTuning.current().getDaysOffAfterLiveIn()) + 1;
	}

	/** The carer's history followed by {@code shifts}. */
	public static List<ShiftAssignment> withPrior(Employee emp, java.util.Collection<ShiftAssignment> shifts) {
		List<ShiftAssignment> prior = emp == null ? List.of() : emp.getPriorShifts();
		List<ShiftAssignment> all = new ArrayList<>(prior.size() + shifts.size());
		all.addAll(prior);
		all.addAll(shifts);
		return all;
	}

	private static List<LocalDate> windowDaysOnly(Employee emp, List<LocalDate> days) {
		if (emp == null || emp.getPriorShifts().isEmpty() || days.isEmpty()) {
			return days;
		}
		Set<LocalDate> prior = new java.util.HashSet<>();
		for (ShiftAssignment p : emp.getPriorShifts()) {
			prior.add(p.getShift().getShiftStart());
		}
		return days.stream().filter(d -> !prior.contains(d)).toList();
	}

	/**
	 * 6:1 breach days inside the window, counting the carer's history before it: a run that
	 * started at the end of the last period goes on counting. Days in the history itself are
	 * never returned (they can't be changed now).
	 */
	public static List<LocalDate> sixOneBreachDays(Employee emp, java.util.Collection<ShiftAssignment> shifts) {
		return windowDaysOnly(emp, sixOneBreachDays(withPrior(emp, shifts)));
	}

	public static int sixOneBreaches(Employee emp, java.util.Collection<ShiftAssignment> shifts) {
		return sixOneBreachDays(emp, shifts).size();
	}

	/** Days worked inside the window too soon after a live-in week, which may have ended last period. */
	public static List<LocalDate> liveInRestBreachDays(Employee emp, java.util.Collection<ShiftAssignment> shifts,
			int daysOff) {
		return windowDaysOnly(emp, liveInRestBreachDays(withPrior(emp, shifts), daysOff));
	}

	public static int liveInRestBreaches(Employee emp, java.util.Collection<ShiftAssignment> shifts, int daysOff) {
		return liveInRestBreachDays(emp, shifts, daysOff).size();
	}

	/**
	 * Week minutes as scored, with the carer's history in, so a live-in week that started last
	 * period still leaves its sleep-ins out; only weeks with a shift in {@code shifts} are returned.
	 */
	private static Map<YearWeek, Long> weeklyMinutes(Employee emp, java.util.Collection<ShiftAssignment> shifts,
			Set<LocalDate> plannedLiveIn) {
		if (emp == null || emp.getPriorShifts().isEmpty()) {
			return weeklyMinutes(shifts, plannedLiveIn);
		}
		Map<YearWeek, Long> mins = weeklyMinutes(withPrior(emp, shifts), plannedLiveIn);
		Set<YearWeek> weeks = new java.util.HashSet<>();
		for (ShiftAssignment sa : shifts) {
			if (sa.getShift() != null && sa.getShift().getShiftStart() != null) {
				weeks.add(YearWeek.from(sa.getShift().getShiftStart()));
			}
		}
		mins.keySet().retainAll(weeks);
		return mins;
	}

	/**
	 * Minutes per week (Mon-Sun by start date) as "Max weekly hours exceeded" counts them: every
	 * shift, sleep-ins included, except the sleep-ins of a full live-in week, and (pre-solve) of
	 * the {@code plannedLiveIn} dates.
	 */
	private static Map<YearWeek, Long> weeklyMinutes(java.util.Collection<ShiftAssignment> shifts,
			Set<LocalDate> plannedLiveIn) {
		java.util.TreeMap<LocalDate, List<ShiftAssignment>> byDate = byDate(shifts);
		List<WorkRun> exempt = workRuns(byDate).stream().filter(WorkRun::liveInWeek).toList();
		Map<YearWeek, Long> mins = new java.util.HashMap<>();
		byDate.forEach((date, day) -> {
			boolean liveIn = plannedLiveIn.contains(date) || exempt.stream().anyMatch(r -> r.contains(date));
			for (ShiftAssignment sa : day) {
				if (liveIn && sa instanceof FollowerShiftAssignment) {
					continue; // the night of a live-in day
				}
				mins.merge(YearWeek.from(date), sa.getShift().getDurationInMins(), Long::sum);
			}
		});
		return mins;
	}

	/** Minutes over the carer's max hours, summed across weeks; 0 when no max is set. */
	public static long weeklyExcessMinutes(Employee emp, java.util.Collection<ShiftAssignment> shifts) {
		if (emp == null || emp.getMaxHrs() == null) {
			return 0;
		}
		if (!anyWeekOverCountingAll(emp, shifts)) {
			return 0;
		}
		long capMins = emp.getMaxHrs().longValue() * 60;
		return weeklyMinutes(emp, shifts, Set.of()).values().stream().mapToLong(m -> Math.max(0, m - capMins)).sum();
	}

	/** Weeks (their Monday) in which the carer is over their max hours, exactly as scored. */
	public static List<LocalDate> weeksOverMax(Employee emp, java.util.Collection<ShiftAssignment> shifts) {
		if (emp == null || emp.getMaxHrs() == null) {
			return List.of();
		}
		if (!anyWeekOverCountingAll(emp, shifts)) {
			return List.of();
		}
		long capMins = emp.getMaxHrs().longValue() * 60;
		Map<YearWeek, Long> mins = weeklyMinutes(emp, shifts, Set.of());
		java.util.TreeSet<LocalDate> out = new java.util.TreeSet<>();
		for (ShiftAssignment sa : shifts) {
			if (sa.getShift() != null && sa.getShift().getShiftStart() != null
					&& mins.getOrDefault(YearWeek.from(sa.getShift().getShiftStart()), 0L) > capMins) {
				out.add(sa.getShift().getShiftStart().with(DayOfWeek.MONDAY));
			}
		}
		return new ArrayList<>(out);
	}

	/** 6:1 applies to every carer, permanent and zero-hours alike (V039, 2026-11-02). */
	public static boolean sixOneApplies(Employee emp) {
		return emp != null;
	}

	/** Number of 7-consecutive-day windows in the worked dates (0 when every run is 6 days or fewer). */
	public static int sevenDayRuns(java.util.SortedSet<LocalDate> days) {
		int runs = 0, streak = 0;
		LocalDate prev = null;
		for (LocalDate d : days) {
			streak = (prev != null && prev.plusDays(1).equals(d)) ? streak + 1 : 1;
			if (streak >= 7) {
				runs++;
			}
			prev = d;
		}
		return runs;
	}

	/** Hours squared: convex, so two carers on 30h cost less than one on 60h and one on 0h. */
	public static int zeroHoursShareCost(long workedMinutes) {
		double h = workedMinutes / 60.0;
		return (int) Math.round(h * h);
	}

	private static org.optaplanner.core.api.score.stream.tri.TriConstraintStream<Employee, LocalDate, Long> weeklyWorkMinutes(
			ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null && sa.getShift() != null && sa.getShift().getShiftStart() != null)
				.filter(RotaConstraintProvider::countsAsWork)
				.groupBy(ShiftAssignment::getEmployee, sa -> weekStart(sa.getShift().getShiftStart()),
						ConstraintCollectors.sumLong(sa -> sa.getShift().getDurationInMins()));
	}

	private Constraint minWeeklyHoursConstraint(ConstraintFactory factory) {
		return factory.forEachIncludingNullVars(ShiftAssignment.class).filter(sa -> sa.getEmployee() != null)
				.filter(sa -> sa.getEmployee().getMinHrs() != null) // no minimum set = nothing to miss (was an NPE)
				.filter(RotaConstraintProvider::countsAsWork)
				.groupBy(ShiftAssignment::getEmployee, sa -> YearWeek.from(sa.getShift().getShiftStart()),
						ConstraintCollectors.sumLong(sa -> sa.getShift().getDurationInMins()))
				.filter((employee, week, totalMinutes) -> totalMinutes < (employee.getMinHrs().longValue() * 60))
				.penalizeConfigurable((employee, week, totalMinutes) -> {
					long minMinutes = employee.getMinHrs().longValue() * 60;
					return (int) (minMinutes - totalMinutes);
				}).asConstraint("Min weekly hours not met");
	}

	private Constraint preferedWorkingDaysConstraint(ConstraintFactory factory) {
		return factory.forEachIncludingNullVars(ShiftAssignment.class).filter(sa -> {
			Employee emp = sa.getEmployee();
			if (emp == null || emp.getPreferredDays() == null)
				return false;
			DayOfWeek shiftDay = sa.getShift().getShiftStart().getDayOfWeek();
			return emp.getPreferredDays().contains(shiftDay);
		}).rewardConfigurable().asConstraint("Prefer working on preferred days");
	}

	private Constraint preferedShiftTypeConstraint(ConstraintFactory factory) {
		return factory.forEachIncludingNullVars(ShiftAssignment.class).filter(sa -> {
			Employee emp = sa.getEmployee();
			if (emp == null || emp.getPreferredShifts() == null)
				return false;
			ShiftType shiftType = sa.getShift().getShiftTemplate().getShiftType();
			// shiftType is null for a new data-driven type; List.of(...).contains(null) NPEs,
			// and a new type is never in a carer's built-in preferred list anyway.
			return shiftType != null && emp.getPreferredShifts().contains(shiftType);
		}).rewardConfigurable().asConstraint("Prefer working on preferred shift");
	}

	private Constraint prioritizedAllocation(ConstraintFactory factory) {
		return factory.forEachIncludingNullVars(ShiftAssignment.class).filter(sa -> sa.getEmployee() != null)
				.rewardConfigurable(sa -> {
					ShiftType shiftType = sa.getShift().getShiftTemplate().getShiftType();
					int priority = sa.getShift().getShiftTemplate().getPriority();

					// shiftType is null for a new data-driven type (not a built-in enum) —
					// give it the same low default the switch's default branch used.
					int shiftWeight = shiftType == null ? 1 : switch (shiftType) {
					case DAY -> 450;
					case WAKING_NIGHT -> 400;
					case LONG_DAY -> 300;
					case SLEEP_IN -> 0;
					case FLOATING -> 10;
					default -> 1;
					};

					int priorityWeight = switch (priority) {
					case 1 -> 1000;
					case 2 -> 500;
					case 3 -> 250;
					default -> 100;
					};

					return shiftWeight * priorityWeight;
				}).asConstraint("Prioritized allocation");
	}

	/**
	 * Makes a shift type flagged {@code last_resort} on shift_type (e.g. FLOATING) the
	 * least favourable to place a carer on: a soft penalty per assigned last-resort shift,
	 * so the solver fills everything else first and only uses this type when nothing better
	 * is available. Data-driven — flag any type in Manage Shift Types; tune/disable the
	 * weight in Solver Settings. Soft, so it never causes infeasibility.
	 */
	private Constraint lastResortAssignmentPenalty(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null && sa.getShift() != null
						&& sa.getShift().getShiftTemplate() != null
						&& ShiftTypeMeta.lastResort(sa.getShift().getShiftTemplate().getShiftTypeCode()))
				.penalizeConfigurable()
				.asConstraint("Last-resort assignment penalty");
	}

	private Constraint prioritizeHighPriorityLocations(ConstraintFactory factory) {
		return factory.forEachIncludingNullVars(ShiftAssignment.class).filter(sa -> sa.getEmployee() != null)
				.rewardConfigurable(sa -> {
					int priority = sa.getShift().getShiftTemplate().getPriority();

					if (priority < 1) {
						return 0;
					}

					int maxPriority = Math.min(priority, 20);
					return (21 - maxPriority) * 10;
				}).asConstraint("Prioritize high-priority location assignments");
	}

	private Constraint rewardZeroHoursAssignments(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class).filter(sa -> {
			Employee emp = sa.getEmployee();
			return emp != null && emp.getContractType() == ContractType.ZERO_HOURS;
		}).rewardConfigurable().asConstraint("Allow zero-hours employee assignments");
	}

	private Constraint employeeSchedulePatternConstraint(ConstraintFactory factory) {
		return factory.forEachIncludingNullVars(ShiftAssignment.class).filter(sa -> {
			Employee emp = sa.getEmployee();
			if (emp == null) {
				return false;
			}

			String location = sa.getShift().getShiftTemplate().getLocation();
			LocalDate date = sa.getShift().getShiftStart();
			ShiftType shiftType = sa.getShift().getShiftTemplate().getShiftType();

			return !emp.canWorkShift(location, date, shiftType);
		}).penalizeConfigurable().asConstraint("Employee schedule pattern violation");
	}

	// ========== HELPER METHODS ==========

	/**
	 * Data-driven same-day validity: a carer's shifts on one day are allowed unless
	 * two of them overlap in clock time (overnight-aware, via {@link #shiftsOverlap}).
	 * Replaces the old enum matrix ("any two non-FLOATING = invalid"), which had no
	 * concept of new types like SHIFT_LEAD and wrongly flagged non-overlapping combos
	 * (e.g. a 09:00–17:00 lead shift plus a 22:00 waking night). Non-overlapping
	 * combinations are governed by min-rest and the per-day hour caps instead.
	 *
	 * <p>Note: for same-day pairs this now mirrors the "Overlapping shifts" constraint,
	 * so it is effectively subsumed by it and could be retired in a later cleanup.
	 */
	private boolean isAllowedDayAssignments(List<ShiftAssignment> dayAssignments) {
		return ShiftOverlap.allowedSameDay(dayAssignments);
	}

	

	// ✅ FIXED: Only handles NEXT-DAY transitions (skips same-day)
	private boolean areIncompatibleBackToBack(ShiftAssignment sa1, ShiftAssignment sa2) {
		LocalDate date1 = sa1.getShift().getShiftStart();
		LocalDate date2 = sa2.getShift().getShiftStart();

		ShiftType type1 = sa1.getShift().getShiftTemplate().getShiftType();
		ShiftType type2 = sa2.getShift().getShiftTemplate().getShiftType();

		boolean sameDay = date1.equals(date2);
		boolean nextDay = date1.plusDays(1).equals(date2);

		// ✅ CRITICAL FIX: Skip same-day checks - let noInvalidSameDayShifts handle them
		if (sameDay) {
			return false;
		}

		if (!nextDay) {
			return false; // Not close enough
		}

		// ========== NEXT DAY TRANSITION RULES ==========

		// LONG_DAY cannot be followed by active shifts next day
		if (type1 == ShiftType.LONG_DAY) {
			if (type2 == ShiftType.DAY || type2 == ShiftType.WAKING_NIGHT || type2 == ShiftType.FLOATING) {
				return true; // ❌ Forbidden
			}
		}

		// DAY cannot be followed by WAKING_NIGHT next day
		if (type1 == ShiftType.DAY && type2 == ShiftType.WAKING_NIGHT) {
			return true; // ❌ Forbidden
		}

		// WAKING_NIGHT cannot be followed by DAY/LONG_DAY next morning
		if (type1 == ShiftType.WAKING_NIGHT) {
			if (type2 == ShiftType.DAY || type2 == ShiftType.LONG_DAY) {
				return true; // ❌ Forbidden
			}
		}

		// SLEEP_IN ending in morning cannot be followed by active shifts
		if (type1 == ShiftType.SLEEP_IN) {
			if (type2 == ShiftType.DAY || type2 == ShiftType.LONG_DAY || type2 == ShiftType.WAKING_NIGHT) {
				return true; // ❌ Forbidden
			}
		}

		return false; // All other next-day combinations allowed
	}

	private Constraint weekOnWeekOffPattern(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class).filter(sa -> sa.getEmployee() != null).filter(sa -> {
			Employee emp = sa.getEmployee();
			return emp.getWeekOn() != null && emp.getWeekOff() != null;
		}).filter(sa -> {
			Employee emp = sa.getEmployee();
			Integer absoluteWeek = sa.getShift().getAbsoluteWeek();

			if (absoluteWeek == null)
				return false;

			return !emp.shouldBeWorkingInAbsoluteWeek(absoluteWeek);
		}).penalizeConfigurable().asConstraint("Week-on week-off pattern");
	}

	private Constraint minDaysPerLocationPerWeek(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class).filter(sa -> sa.getEmployee() != null)
				.filter(RotaConstraintProvider::countsAsWork)
				.groupBy(ShiftAssignment::getEmployee, sa -> sa.getShift().getShiftTemplate().getLocation(),
						sa -> getWeekNumber(sa.getShift().getShiftStart()),
						ConstraintCollectors.countDistinct(sa -> sa.getShift().getShiftStart()))
				.filter((emp, location, weekNum, dayCount) -> dayCount == 1).penalizeConfigurable()
				.asConstraint("Min 2 days per location per week (SOFT)");
	}

	private Constraint maxDaysPerLocationPerWeek(ConstraintFactory factory) {
		final int maxDays = SolverTuning.current().getMaxDaysPerLocationPerWeek();
		return factory.forEach(ShiftAssignment.class).filter(sa -> sa.getEmployee() != null)
				.filter(RotaConstraintProvider::countsAsWork)
				.groupBy(ShiftAssignment::getEmployee, sa -> sa.getShift().getShiftTemplate().getLocation(),
						sa -> getWeekNumber(sa.getShift().getShiftStart()),
						ConstraintCollectors.countDistinct(sa -> sa.getShift().getShiftStart()))
				.filter((emp, location, weekNum, dayCount) -> dayCount > maxDays)
				.penalizeConfigurable((emp, location, weekNum, dayCount) -> (dayCount - maxDays) * 50)
				.asConstraint("Max days per location per week");
	}

	/**
	 * A carer working one house today and a different one tomorrow. Each flat is its own
	 * house (continuity is about the people supported, not the building). Lead shifts don't
	 * count: leads are pinned across their services by design.
	 */
	private Constraint penalizeDailyLocationSwitches(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class).filter(sa -> sa.getEmployee() != null)
				.filter(RotaConstraintProvider::countsTowardLocationRules)
				.join(ShiftAssignment.class, Joiners.equal(ShiftAssignment::getEmployee),
						Joiners.filtering((sa1, sa2) -> {
							LocalDate date1 = sa1.getShift().getShiftStart();
							LocalDate date2 = sa2.getShift().getShiftStart();
							return date2.equals(date1.plusDays(1));
						}))
				.filter((sa1, sa2) -> countsTowardLocationRules(sa2)
						&& !locationKey(sa1).equals(locationKey(sa2)))
				.penalizeConfigurable().asConstraint("Penalize daily location switches");
	}

	/** House name as the location rules compare it: trimmed, upper case ("Flat B - LC " = "Flat B - LC"). */
	public static String locationKey(ShiftAssignment sa) {
		String loc = sa.getShift().getShiftTemplate().getLocation();
		return loc == null ? "" : loc.trim().toUpperCase();
	}

	/** Worked, non-lead shifts: the ones the house-count and house-switch rules look at. */
	public static boolean countsTowardLocationRules(ShiftAssignment sa) {
		if (!countsAsWork(sa)) {
			return false;
		}
		String code = sa.getShift() == null || sa.getShift().getShiftTemplate() == null ? null
				: sa.getShift().getShiftTemplate().getShiftTypeCode();
		return !"SHIFT_LEAD".equals(code);
	}

	private Constraint rewardConsecutiveDaysAtLocation(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class).filter(sa -> sa.getEmployee() != null)
				.filter(RotaConstraintProvider::countsAsWork)
				.join(ShiftAssignment.class, Joiners.equal(ShiftAssignment::getEmployee),
						Joiners.equal(sa -> sa.getShift().getShiftTemplate().getLocation()),
						Joiners.filtering((sa1, sa2) -> {
							LocalDate date1 = sa1.getShift().getShiftStart();
							LocalDate date2 = sa2.getShift().getShiftStart();
							return date2.equals(date1.plusDays(1));
						}))
				.rewardConfigurable().asConstraint("Reward consecutive days at same location");
	}

	private Constraint limitLocationChangesPerWeek(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class).filter(sa -> sa.getEmployee() != null)
				.filter(RotaConstraintProvider::countsAsWork)
				.groupBy(ShiftAssignment::getEmployee, sa -> getWeekNumber(sa.getShift().getShiftStart()),
						ConstraintCollectors.countDistinct(sa -> sa.getShift().getShiftTemplate().getLocation()))
				.penalizeConfigurable((emp, weekNum, locationCount) -> {
					if (locationCount <= 2) {
						return 0;
					} else if (locationCount == 3) {
						return 50;
					} else {
						return (locationCount - 3) * 100;
					}
				}).asConstraint("Limit locations per employee per week");
	}

	/**
	 * Service-mix target: each carer's coverage shifts in a week should be distributed
	 * across services in the proportions of their {@code preferred_service} weights
	 * (e.g. {@code CLAYDON:50, RIVERDALE:25, GOLDERTON:25} → ~50/25/25% of that week's
	 * shifts). Weights are normalised per carer at runtime (so they needn't sum to 100;
	 * all-equal lists become an even split). The penalty is the number of "misplaced"
	 * shifts per carer-week — the total-variation distance between actual and target
	 * distributions times the week's shift count.
	 *
	 * <p>Replaces the old per-shift "Location preferences (reward only)" reward, which
	 * rewarded each shift at a preferred service and so (a) scaled with shift count and
	 * (b) fought nothing — it just pushed more shifts at preferred places. A proportional
	 * target gives relationship continuity (carers stay at their services week to week)
	 * WITHOUT concentrating hours, so it is orthogonal to the spread/hours rules and
	 * stays active under both solve profiles. Kept soft and below coverage.
	 */
	private Constraint serviceMixTarget(ConstraintFactory factory) {
		return factory.forEach(ShiftAssignment.class)
				.filter(sa -> sa.getEmployee() != null && sa.getShift() != null
						&& sa.getShift().getShiftStart() != null
						&& sa.getShift().getShiftTemplate() != null
						&& sa.getShift().getShiftTemplate().getLocation() != null
						&& sa.getEmployee().hasServicePreferences()
						&& coversLocation(sa))
				.groupBy(ShiftAssignment::getEmployee,
						sa -> weekStart(sa.getShift().getShiftStart()),
						ConstraintCollectors.toList())
				.penalizeConfigurable((emp, week, weekShifts) -> serviceMixDeviation(emp, weekShifts))
				.asConstraint("Service mix target");
	}

	/** True when this shift counts toward a service's coverage (so it shapes the mix). */
	private static boolean coversLocation(ShiftAssignment sa) {
		String code = sa.getShift().getShiftTemplate().getShiftTypeCode();
		return code != null && ShiftTypeMeta.countsAsLocationCoverage(code);
	}

	/** Monday of the shift's week, the grouping key for weekly service shares. */
	private static LocalDate weekStart(LocalDate d) {
		return d.minusDays(d.getDayOfWeek().getValue() - 1);
	}

	/**
	 * Misplaced shifts for one carer-week: 0.5 × Σ|actual_s − target_s| over services,
	 * where target_s = normalisedShare_s × totalShiftsThisWeek. 0 when the week matches
	 * the carer's preferred distribution; grows as shifts land at the wrong services.
	 */
	private static int serviceMixDeviation(Employee emp, List<ShiftAssignment> weekShifts) {
		if (emp == null || weekShifts == null || weekShifts.isEmpty()) {
			return 0;
		}
		Map<String, Integer> weights = emp.getPreferredServiceWeightsMap();
		if (weights == null || weights.isEmpty()) {
			return 0;
		}
		double sumWeights = 0;
		for (int w : weights.values()) {
			sumWeights += Math.max(0, w);
		}
		if (sumWeights <= 0) {
			return 0;
		}
		int total = weekShifts.size();
		Map<String, Integer> actual = new java.util.HashMap<>();
		for (ShiftAssignment sa : weekShifts) {
			actual.merge(sa.getShift().getShiftTemplate().getLocation().trim(), 1, Integer::sum); // weight keys are trimmed
		}
		Set<String> services = new HashSet<>(actual.keySet());
		services.addAll(weights.keySet());
		double deviation = 0;
		for (String s : services) {
			double target = (Math.max(0, weights.getOrDefault(s, 0)) / sumWeights) * total;
			deviation += Math.abs(actual.getOrDefault(s, 0) - target);
		}
		return (int) Math.round(deviation / 2.0);
	}

	/**
	 * Keeps each carer to a small set of houses over the solve (solver_tuning
	 * maxLocationsPerPeriod; a 4-week period for a normal rota). Each flat is its own house;
	 * lead shifts don't count. Pins and carry-overs that would break it are skipped/released
	 * before the solve (SolverTrigger).
	 */
	private Constraint maxLocationsPerEmployeePerPeriod(ConstraintFactory factory) {
		final int maxLocations = SolverTuning.current().getMaxLocationsPerPeriod();
		return factory.forEach(ShiftAssignment.class).filter(sa -> sa.getEmployee() != null)
				.filter(RotaConstraintProvider::countsTowardLocationRules)
				.groupBy(ShiftAssignment::getEmployee,
						ConstraintCollectors.countDistinct(RotaConstraintProvider::locationKey))
				.filter((emp, locationCount) -> locationCount > maxLocations)
				.penalizeConfigurable((emp, locationCount) -> locationCount - maxLocations)
				.asConstraint("Max locations per period");
	}

	private record YearWeek(int year, int week) {
		public static YearWeek from(LocalDate date) {
			WeekFields wf = WeekFields.ISO;
			return new YearWeek(date.get(wf.weekBasedYear()), date.get(wf.weekOfWeekBasedYear()));
		}
	}

	private int getWeekNumber(LocalDate date) {
		return date.get(WeekFields.ISO.weekOfWeekBasedYear());
	}

	private int calculateMaxConsecutiveWeeks(List<YearWeek> weeksList) {
		if (weeksList == null || weeksList.isEmpty()) {
			return 0;
		}

		List<YearWeek> sortedWeeks = weeksList.stream().distinct()
				.sorted(Comparator.comparingInt(YearWeek::year).thenComparingInt(YearWeek::week)).toList();

		if (sortedWeeks.size() == 1) {
			return 1;
		}

		int maxConsecutive = 1;
		int currentStreak = 1;

		for (int i = 1; i < sortedWeeks.size(); i++) {
			YearWeek prev = sortedWeeks.get(i - 1);
			YearWeek curr = sortedWeeks.get(i);

			if (areConsecutiveWeeks(prev, curr)) {
				currentStreak++;
				maxConsecutive = Math.max(maxConsecutive, currentStreak);
			} else {
				currentStreak = 1;
			}
		}

		return maxConsecutive;
	}

	private boolean areConsecutiveWeeks(YearWeek week1, YearWeek week2) {
		if (week1.year() == week2.year()) {
			return week2.week() == week1.week() + 1;
		}

		if (week2.year() == week1.year() + 1) {
			return week1.week() >= 52 && week2.week() == 1;
		}

		return false;
	}

	private boolean hasInsufficientWeeksOff(Employee employee, List<YearWeek> weeksList) {
		if (weeksList == null || weeksList.size() < employee.getWeekOn()) {
			return false;
		}

		List<YearWeek> sortedWeeks = weeksList.stream().distinct()
				.sorted(Comparator.comparingInt(YearWeek::year).thenComparingInt(YearWeek::week)).toList();

		int currentStreak = 1;

		for (int i = 1; i < sortedWeeks.size(); i++) {
			YearWeek prev = sortedWeeks.get(i - 1);
			YearWeek curr = sortedWeeks.get(i);

			if (areConsecutiveWeeks(prev, curr)) {
				currentStreak++;
			} else {
				if (currentStreak >= employee.getWeekOn()) {
					int gapWeeks = weeksBetween(prev, curr) - 1;
					if (gapWeeks < employee.getWeekOff()) {
						return true;
					}
				}
				currentStreak = 1;
			}
		}

		return false;
	}

	private int weeksBetween(YearWeek w1, YearWeek w2) {
		if (w1.year() == w2.year()) {
			return w2.week() - w1.week();
		}

		int weeksInYear1 = 52;
		return (weeksInYear1 - w1.week()) + w2.week();
	}
}