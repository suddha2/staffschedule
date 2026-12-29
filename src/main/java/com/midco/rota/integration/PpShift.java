package com.midco.rota.integration;

import java.time.LocalDate;

/** One carer's work at one People Planner house on one day, of one kind (pp_shift, V052). */
public record PpShift(String employeeId, int locationId, LocalDate date, Kind kind) {

	public enum Kind {
		DAY, FLOATING, WAKING_NIGHT, SLEEP_IN, SHIFT_LEAD, SENIOR_CARER
	}
}
