package com.midco.rota.dto;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.util.List;

import com.midco.rota.util.Gender;

/**
 * Body of {@code PUT /api/shift-templates/bulk-update}.
 *
 * <p>Shape mirrors what the FE sends — a flat selector
 * ({@code location}, {@code shiftType}, {@code region}) identifying the cohort
 * of templates to update, plus a nested {@code updates} object holding the
 * field values to propagate across them.
 *
 * <p>The previous implementation took {@code @RequestBody ShiftTemplate} directly,
 * which caused Jackson to silently drop the nested {@code updates} field. Every
 * field on the loaded templates was then overwritten with the primitive
 * default (false for {@code active}, 0 for {@code empCount}/{@code priority},
 * null for everything else) — quietly deactivating and corrupting the cohort.
 * This DTO makes the contract explicit so a mismatched body fails noisily
 * rather than silently.
 *
 * <p>{@code location} and {@code shiftType} on the selector are the <b>existing</b>
 * house and type of the templates being updated; {@code startTime}/{@code endTime},
 * when given, narrow it to one part of a split shift. A new house or type goes in
 * {@code updates.location} / {@code updates.shiftType} and applies to every day.
 * Shift type is a plain code so data-driven types (e.g. SHIFT_LEAD) work too.
 */
public class BulkUpdateRequest {

	private String location;
	private String shiftType;
	private String region;
	/** Optional: the part of a split shift being edited, by its current start and end. */
	private LocalTime startTime;
	private LocalTime endTime;
	private TemplateFieldUpdates updates;

	public BulkUpdateRequest() {
	}

	public String getLocation() {
		return location;
	}

	public void setLocation(String location) {
		this.location = location;
	}

	public String getShiftType() {
		return shiftType;
	}

	public void setShiftType(String shiftType) {
		this.shiftType = shiftType;
	}

	public LocalTime getStartTime() {
		return startTime;
	}

	public void setStartTime(LocalTime startTime) {
		this.startTime = startTime;
	}

	public LocalTime getEndTime() {
		return endTime;
	}

	public void setEndTime(LocalTime endTime) {
		this.endTime = endTime;
	}

	public String getRegion() {
		return region;
	}

	public void setRegion(String region) {
		this.region = region;
	}

	public TemplateFieldUpdates getUpdates() {
		return updates;
	}

	public void setUpdates(TemplateFieldUpdates updates) {
		this.updates = updates;
	}

	/**
	 * The mutable fields the bulk update is allowed to change. A {@code null}
	 * value means "do not touch this field" — only non-null values get applied
	 * to the matched templates. {@code Boolean} (not primitive) for {@code
	 * active} so a missing value doesn't silently deactivate the cohort.
	 */
	public static class TemplateFieldUpdates {
		private LocalTime startTime;
		private LocalTime endTime;
		/** Unpaid break in minutes (V045); total hours are worked out from the times and break. */
		private Integer breakMinutes;
		private Gender requiredGender;
		private List<String> requiredSkills;
		private Integer empCount;
		private Integer priority;
		private Boolean active;
		/** New house for every day of the cohort; null = keep. */
		private String location;
		/** New shift type code for every day of the cohort; null = keep. */
		private String shiftType;

		public String getLocation() {
			return location;
		}

		public void setLocation(String location) {
			this.location = location;
		}

		public String getShiftType() {
			return shiftType;
		}

		public void setShiftType(String shiftType) {
			this.shiftType = shiftType;
		}

		public LocalTime getStartTime() {
			return startTime;
		}

		public void setStartTime(LocalTime startTime) {
			this.startTime = startTime;
		}

		public LocalTime getEndTime() {
			return endTime;
		}

		public void setEndTime(LocalTime endTime) {
			this.endTime = endTime;
		}

		public Integer getBreakMinutes() {
			return breakMinutes;
		}

		public void setBreakMinutes(Integer breakMinutes) {
			this.breakMinutes = breakMinutes;
		}

		public Gender getRequiredGender() {
			return requiredGender;
		}

		public void setRequiredGender(Gender requiredGender) {
			this.requiredGender = requiredGender;
		}

		public List<String> getRequiredSkills() {
			return requiredSkills;
		}

		public void setRequiredSkills(List<String> requiredSkills) {
			this.requiredSkills = requiredSkills;
		}

		public Integer getEmpCount() {
			return empCount;
		}

		public void setEmpCount(Integer empCount) {
			this.empCount = empCount;
		}

		public Integer getPriority() {
			return priority;
		}

		public void setPriority(Integer priority) {
			this.priority = priority;
		}

		public Boolean getActive() {
			return active;
		}

		public void setActive(Boolean active) {
			this.active = active;
		}
	}
}
