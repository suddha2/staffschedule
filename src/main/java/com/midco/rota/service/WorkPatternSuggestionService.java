package com.midco.rota.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.midco.rota.dto.CarerWorkPattern.Line;
import com.midco.rota.integration.PpShift;
import com.midco.rota.service.WorkPatternFinder.Carer;
import com.midco.rota.service.WorkPatternFinder.House;

/**
 * "Suggest from People Planner" on the Work Patterns screen: works out a region's patterns from the
 * stored shifts and leaves them waiting for someone to confirm. Suggestions still waiting are
 * replaced. Carers with a confirmed pattern, and suggestions someone dismissed, are left alone.
 */
@Service
public class WorkPatternSuggestionService {

	/** Carers given suggestions, those left alone because they have a confirmed pattern, and the last day of data. */
	public record Outcome(int suggested, int alreadyConfirmed, LocalDate dataTo) {
	}

	private static final Logger logger = LoggerFactory.getLogger(WorkPatternSuggestionService.class);

	private final JdbcTemplate jdbc;
	private final PpShiftDownloadService downloads;

	public WorkPatternSuggestionService(JdbcTemplate jdbc, PpShiftDownloadService downloads) {
		this.jdbc = jdbc;
		this.downloads = downloads;
	}

	@Transactional
	public Outcome suggest(String region) {
		LocalDate dataTo = downloads.status().dataTo();
		if (dataTo == null) {
			throw new IllegalArgumentException("People Planner shifts haven't been downloaded yet");
		}
		// Locked in order, so a carer being saved on the screen, or a second click, waits its turn.
		List<Carer> carers = jdbc.query("select id, pp_employee_id, restricted_days, restricted_shifts from employee "
				+ "where active and preferred_region = ? order by id for update",
				(rs, i) -> new Carer(rs.getInt("id"), rs.getString("pp_employee_id") == null ? "" : rs.getString("pp_employee_id").trim(),
						names(rs.getString("restricted_days")), names(rs.getString("restricted_shifts"))), region);
		if (carers.isEmpty()) {
			throw new IllegalArgumentException("No active carers in " + region);
		}
		Set<Integer> confirmed = new HashSet<>();
		Map<Integer, Set<List<Object>>> dismissed = new HashMap<>();
		jdbc.query("select w.* from carer_work_pattern w join employee e on e.id = w.employee_id "
				+ "where e.active and e.preferred_region = ? and w.status <> 'SUGGESTED'", rs -> {
					if ("CONFIRMED".equals(rs.getString("status"))) {
						confirmed.add(rs.getInt("employee_id"));
					} else {
						dismissed.computeIfAbsent(rs.getInt("employee_id"), k -> new HashSet<>())
								.add(WorkPatternEditService.content(WorkPatternEditService.line(rs)));
					}
				}, region);

		WorkPatternFinder finder = new WorkPatternFinder(shifts(), houses(), dataTo);
		List<Object[]> rows = new ArrayList<>();
		int suggested = 0;
		for (Carer carer : carers) {
			if (confirmed.contains(carer.id())) {
				continue;
			}
			jdbc.update("delete from carer_work_pattern where employee_id = ? and status = 'SUGGESTED'", carer.id());
			List<Line> lines = finder.suggest(carer).stream()
					.filter(l -> !dismissed.getOrDefault(carer.id(), Set.of()).contains(WorkPatternEditService.content(l))).toList();
			lines.forEach(l -> rows.add(new Object[] { carer.id(), l.strength(), l.day(), l.cycleWeeks(), l.weekOfCycle(),
					l.location(), l.shiftType(), l.note() }));
			suggested += lines.isEmpty() ? 0 : 1;
		}
		jdbc.batchUpdate("insert into carer_work_pattern (employee_id, strength, day_of_week, cycle_weeks, week_of_cycle, location, "
				+ "shift_type, source, status, note) values (?, ?, ?, ?, ?, ?, ?, 'PP', 'SUGGESTED', ?)", rows);
		logger.info("Work patterns: {} lines suggested for {} of {} carers in {}, from shifts to {}", rows.size(), suggested,
				carers.size(), region, dataTo);
		return new Outcome(suggested, confirmed.size(), dataTo);
	}

	private List<PpShift> shifts() {
		return jdbc.query("select * from pp_shift", (rs, i) -> new PpShift(rs.getString("pp_employee_id"), rs.getInt("pp_location_id"),
				rs.getObject("shift_date", LocalDate.class), PpShift.Kind.valueOf(rs.getString("kind"))));
	}

	/** The app houses in use, by the People Planner house they are. */
	private Map<Integer, List<House>> houses() {
		Map<String, String> name = new HashMap<>();
		Map<String, Set<String>> types = new HashMap<>();
		jdbc.query("select distinct btrim(location) house, shift_type from shift_templates where active and location is not null order by house", rs -> {
			String key = rs.getString("house").toUpperCase(Locale.ROOT);
			name.putIfAbsent(key, rs.getString("house"));
			types.computeIfAbsent(key, k -> new TreeSet<>()).add(rs.getString("shift_type"));
		});
		Map<Integer, List<House>> houses = new HashMap<>();
		jdbc.query("select pp_location_id, btrim(location) house from pp_house order by pp_location_id, house", rs -> {
			String key = rs.getString("house").toUpperCase(Locale.ROOT);
			if (name.containsKey(key)) {
				houses.computeIfAbsent(rs.getInt("pp_location_id"), k -> new ArrayList<>()).add(new House(name.get(key), types.get(key)));
			}
		});
		return houses;
	}

	private static Set<String> names(String csv) {
		return csv == null ? Set.of() : Arrays.stream(csv.split(",")).map(s -> s.trim().toUpperCase(Locale.ROOT))
				.filter(s -> !s.isEmpty()).collect(Collectors.toSet());
	}
}
