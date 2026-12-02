package com.midco.rota.service;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.midco.rota.dto.BulkUpdateRequest.TemplateFieldUpdates;
import com.midco.rota.model.ShiftTemplate;
import com.midco.rota.opt.ShiftTypeMeta;

/**
 * Bulk edit of shift templates: one house + shift type across the days of the week.
 *
 * <p>A split shift is two (or more) templates of the same type at the same house on the same
 * day with different times (e.g. Golders Rise floats 12:00-20:00 and 16:00-20:00). Bulk edit
 * works on one part at a time, picked by its start and end time, so each day shows once and a
 * time change can never overwrite both parts with the same times.
 *
 * <p>House and shift type can be changed too, for every day at once (Barnet feedback 2026-12).
 */
public final class TemplateBulkEdit {

	private TemplateBulkEdit() {
	}

	/** Active templates of the cohort, narrowed to one part of a split when its times are given. */
	public static List<ShiftTemplate> cohort(List<ShiftTemplate> all, LocalTime partStart, LocalTime partEnd) {
		List<ShiftTemplate> out = new ArrayList<>();
		for (ShiftTemplate t : all) {
			if (!t.isActive()) {
				continue; // operationally dead; a bulk edit must not revive or rewrite them
			}
			if (partStart != null && !partStart.equals(t.getStartTime())) {
				continue;
			}
			if (partEnd != null && !partEnd.equals(t.getEndTime())) {
				continue;
			}
			out.add(t);
		}
		return out;
	}

	/** Distinct start-end windows in the cohort, e.g. "12:00-20:00", "16:00-20:00". */
	public static Set<String> timeWindows(List<ShiftTemplate> cohort) {
		Set<String> windows = new LinkedHashSet<>();
		for (ShiftTemplate t : cohort) {
			windows.add(t.getStartTime() + "-" + t.getEndTime());
		}
		return windows;
	}

	/**
	 * Why this bulk edit can't go ahead, before anything is changed; empty when it can.
	 * Refuses a time change across a cohort that has more than one time window (a split shift
	 * edited without picking a part), and an unknown shift type.
	 */
	public static List<String> problems(List<ShiftTemplate> cohort, TemplateFieldUpdates u) {
		List<String> out = new ArrayList<>();
		if (u == null) {
			return out;
		}
		Set<String> windows = timeWindows(cohort);
		boolean timeChange = cohort.stream().anyMatch(t ->
				(u.getStartTime() != null && !u.getStartTime().equals(t.getStartTime()))
						|| (u.getEndTime() != null && !u.getEndTime().equals(t.getEndTime())));
		if (windows.size() > 1 && timeChange) {
			out.add("These days have more than one shift of this type at different times (a split shift: "
					+ String.join(", ", windows) + "). Edit one part at a time, so both parts don't end up "
					+ "with the same times.");
		}
		String newType = blankToNull(u.getShiftType());
		List<String> known = ShiftTypeMeta.activeCodes(); // empty until shift types are loaded
		if (newType != null && !known.isEmpty() && !known.contains(newType)) {
			out.add("Unknown or inactive shift type '" + newType + "'.");
		}
		return out;
	}

	/** Applies every non-null field of {@code u} to each template. */
	public static void apply(List<ShiftTemplate> cohort, TemplateFieldUpdates u) {
		String newLocation = blankToNull(u.getLocation());
		String newType = blankToNull(u.getShiftType());
		for (ShiftTemplate template : cohort) {
			if (newLocation != null)           template.setLocation(newLocation);
			if (newType != null)               template.setShiftTypeCode(newType);
			if (u.getStartTime() != null)      template.setStartTime(u.getStartTime());
			if (u.getEndTime() != null)        template.setEndTime(u.getEndTime());
			if (u.getBreakMinutes() != null)   template.setBreakMinutes(u.getBreakMinutes());
			if (u.getRequiredGender() != null) template.setRequiredGender(u.getRequiredGender());
			if (u.getRequiredSkills() != null) template.setRequiredSkills(u.getRequiredSkills());
			if (u.getEmpCount() != null)       template.setEmpCount(u.getEmpCount());
			if (u.getPriority() != null)       template.setPriority(u.getPriority());
			if (u.getActive() != null)         template.setActive(u.getActive());
			if (newType != null && !ShiftTypeMeta.isFollower(newType)) {
				template.setPairingMode(null); // staffing choice only applies to follower types
			}
		}
	}

	private static String blankToNull(String s) {
		return s == null || s.isBlank() ? null : s.trim();
	}
}
