package com.midco.rota.opt;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.function.Predicate;

import com.midco.rota.model.Employee;
import com.midco.rota.model.FollowerShiftAssignment;
import com.midco.rota.model.ShiftAssignment;
import com.midco.rota.model.ShiftTemplate;

/**
 * One line of a carer's work pattern (carer_work_pattern, V051): a day, house and/or shift type
 * they never work, avoid, or usually work, in every week or in one week of a 2- or 4-week rota.
 * A null day, location or shift type means any. Loaded onto the carer before a solve by
 * {@link com.midco.rota.service.WorkPatternService}.
 *
 * <p>The static methods are the four rules. A shift counts under one of them at most, the
 * strongest, so a carer's pattern can't add up to more than an unfilled shift.
 */
public record WorkPattern(Strength strength, DayOfWeek day, int cycleWeeks, int weekOfCycle, String location,
		String shiftType, LocalDate validFrom, LocalDate validTo) {

	public enum Strength { NEVER, AVOID, USUAL }

	private static final String LEAD_TYPE = "SHIFT_LEAD";

	/** Confirmed: the carer can't work this shift. */
	public static boolean never(Employee carer, ShiftAssignment sa) {
		return any(carer, sa, Strength.NEVER);
	}

	/** Not confirmed: the carer doesn't normally work this day, or this type at this house. */
	public static boolean avoided(Employee carer, ShiftAssignment sa) {
		return any(carer, sa, Strength.AVOID) && !never(carer, sa);
	}

	/** The carer has a list of usual days for this week of their rota, and this isn't one. */
	public static boolean offUsualDays(Employee carer, ShiftAssignment sa) {
		if (!judged(carer, sa)) {
			return false;
		}
		LocalDate date = sa.getShift().getShiftStart();
		Predicate<WorkPattern> usualDay = p -> p.strength == Strength.USUAL && p.location == null && p.inForce(date);
		return carer.getWorkPatterns().stream().anyMatch(usualDay)
				&& carer.getWorkPatterns().stream().filter(usualDay).noneMatch(p -> p.onDate(date))
				&& !avoided(carer, sa) && !never(carer, sa);
	}

	/** On this day the carer is normally at a given house, and this shift is somewhere else. */
	public static boolean awayFromUsualHouse(Employee carer, ShiftAssignment sa) {
		if (!judged(carer, sa)) {
			return false;
		}
		LocalDate date = sa.getShift().getShiftStart();
		String here = key(sa.getShift().getShiftTemplate().getLocation());
		List<WorkPattern> houses = carer.getWorkPatterns().stream()
				.filter(p -> p.strength == Strength.USUAL && p.location != null && p.onDate(date)).toList();
		return !houses.isEmpty() && houses.stream().noneMatch(p -> key(p.location).equals(here))
				&& !avoided(carer, sa) && !never(carer, sa) && !offUsualDays(carer, sa);
	}

	/** Usual-day and usual-house rules look at care shifts the carer is placed on, once each. */
	private static boolean judged(Employee carer, ShiftAssignment sa) {
		return hasPatterns(carer, sa) && !(sa instanceof FollowerShiftAssignment)
				&& !isLead(sa.getShift().getShiftTemplate());
	}

	private static boolean hasPatterns(Employee carer, ShiftAssignment sa) {
		return carer != null && !carer.getWorkPatterns().isEmpty() && sa.getShift() != null
				&& sa.getShift().getShiftStart() != null && sa.getShift().getShiftTemplate() != null;
	}

	private static boolean any(Employee carer, ShiftAssignment sa, Strength strength) {
		if (!hasPatterns(carer, sa)) {
			return false;
		}
		for (WorkPattern p : carer.getWorkPatterns()) {
			if (p.strength == strength && p.covers(sa)) {
				return true;
			}
		}
		return false;
	}

	private boolean covers(ShiftAssignment sa) {
		ShiftTemplate t = sa.getShift().getShiftTemplate();
		String type = t.getShiftTypeCode();
		boolean named = shiftType != null && shiftType.equalsIgnoreCase(type);
		if (shiftType != null && !named) {
			return false;
		}
		// Lead shifts, and a sleep-in that mirrors its long day, only count when named: a "not on
		// Mondays" row is about care shifts, and the long day already carries the pair's penalty.
		if (!named && (isLead(t) || sa instanceof FollowerShiftAssignment)) {
			return false;
		}
		return (location == null || key(location).equals(key(t.getLocation()))) && onDate(sa.getShift().getShiftStart());
	}

	/** Valid on the date and, for a rota of several weeks, this is the pattern's week. */
	private boolean onDate(LocalDate date) {
		return inForce(date) && (day == null || day == date.getDayOfWeek())
				&& weekOfCycle(date, cycleWeeks) == weekOfCycle;
	}

	private boolean inForce(LocalDate date) {
		return (validFrom == null || !date.isBefore(validFrom)) && (validTo == null || !date.isAfter(validTo));
	}

	/** 1..cycleWeeks, counted in whole weeks from the first Monday of the first pay period. */
	public static int weekOfCycle(LocalDate date, int cycleWeeks) {
		long weeks = Math.floorDiv(ChronoUnit.DAYS.between(RotaConstraintProvider.PERIOD_ANCHOR, date), 7L);
		return (int) Math.floorMod(weeks, (long) Math.max(1, cycleWeeks)) + 1;
	}

	private static boolean isLead(ShiftTemplate t) {
		return LEAD_TYPE.equalsIgnoreCase(t.getShiftTypeCode()) || RotaConstraintProvider.isLeadShift(t);
	}

	private static String key(String location) {
		return location == null ? "" : location.trim().toUpperCase();
	}

	/** True when this posting goes against none of the carer's work patterns (always true for a carer without any). */
	static boolean fits(Employee employee, ShiftAssignment sa) {
		return !never(employee, sa) && !avoided(employee, sa) && !offUsualDays(employee, sa)
				&& !awayFromUsualHouse(employee, sa);
	}
}
