package com.midco.rota.dto;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * A carer on the Work Patterns screen: their pattern lines, and what their employee record
 * already bars, which the solver treats as a firm rule whatever the pattern says.
 */
public record CarerWorkPattern(int employeeId, String carer, String contractType, List<String> barredDays,
		List<String> barredShiftTypes, List<Line> lines) {

	/** One carer_work_pattern row (V051). A null id is a line added on the screen. */
	public record Line(Long id, String strength, String day, int cycleWeeks, int weekOfCycle, String location,
			String shiftType, String status, String source, String note, LocalDate validFrom, LocalDate validTo,
			String updatedBy, LocalDateTime updatedAt) {
	}
}
