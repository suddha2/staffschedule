package com.midco.rota.service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.midco.rota.model.Employee;
import com.midco.rota.opt.WorkPattern;

/**
 * Puts each carer's work pattern (carer_work_pattern, V051) on them before a solve or a score
 * explanation. Only confirmed rows count; suggestions wait on the Work Patterns screen
 * ({@link WorkPatternEditService}). With the table empty or missing nobody has a pattern and the rules do nothing.
 */
@Service
public class WorkPatternService {

	private static final Logger logger = LoggerFactory.getLogger(WorkPatternService.class);

	private final JdbcTemplate jdbc;

	public WorkPatternService(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** Load the patterns in force at any time from {@code start} to {@code end}. */
	public void apply(Collection<Employee> employees, LocalDate start, LocalDate end) {
		employees.forEach(e -> e.setWorkPatterns(List.of()));
		Map<Integer, List<WorkPattern>> byEmployee = new HashMap<>();
		try {
			// Checked first: a failed query would abort the caller's transaction.
			if (jdbc.queryForObject("SELECT to_regclass('carer_work_pattern')::text", String.class) == null) {
				logger.warn("carer_work_pattern is missing (V051 not applied); work-pattern rules are off");
				return;
			}
			jdbc.query("SELECT employee_id, strength, day_of_week, cycle_weeks, week_of_cycle, location, shift_type, valid_from, valid_to"
					+ " FROM carer_work_pattern WHERE status = 'CONFIRMED' AND (valid_from IS NULL OR valid_from <= ?) AND (valid_to IS NULL OR valid_to >= ?)",
					rs -> {
						String day = rs.getString("day_of_week");
						byEmployee.computeIfAbsent(rs.getInt("employee_id"), k -> new ArrayList<>())
								.add(new WorkPattern(WorkPattern.Strength.valueOf(rs.getString("strength")),
										day == null ? null : DayOfWeek.valueOf(day), rs.getInt("cycle_weeks"),
										rs.getInt("week_of_cycle"), rs.getString("location"), rs.getString("shift_type"),
										rs.getObject("valid_from", LocalDate.class), rs.getObject("valid_to", LocalDate.class)));
					}, end, start);
		} catch (Exception e) {
			logger.warn("Work patterns unavailable; work-pattern rules are off. Cause: {}", e.toString());
			return;
		}
		int carers = 0;
		for (Employee e : employees) {
			List<WorkPattern> patterns = byEmployee.get(e.getId());
			if (patterns != null) {
				e.setWorkPatterns(patterns);
				carers++;
			}
		}
		logger.info("Work patterns: {} of {} carers have one", carers, employees.size());
	}
}
