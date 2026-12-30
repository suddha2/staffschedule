package com.midco.rota.model;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

public class WeekStatsDTO {
	public int weekNumber;
	public LocalDate start;
	public LocalDate end;
	/** Work shifts only: coverage is worked out from these. */
	public List<ShiftTypeStatsDTO> shiftStats = new ArrayList<>();
	/** Shifts that don't count as work, e.g. sleep-ins. Kept apart so they never count towards coverage. */
	public List<ShiftTypeStatsDTO> nonWorkStats = new ArrayList<>();

}
