package com.midco.rota.service;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.midco.rota.dto.CarerWorkPattern;
import com.midco.rota.dto.CarerWorkPattern.Line;

/**
 * The Work Patterns screen: a region's carers with their pattern lines, and saving one carer's.
 * Saving sends the carer's whole pattern. Lines left as they were keep their history; the rest
 * are recorded as set by ops. Solves read confirmed lines when they start, so a change takes
 * effect on the next solve. Rule breaks throw IllegalArgumentException with a message for the user.
 */
@Service
public class WorkPatternEditService {

	private static final Set<String> STRENGTHS = Set.of("NEVER", "AVOID", "USUAL");
	/** Every cycle length on offer divides into this many weeks. */
	private static final int WEEKS = 4;

	private final JdbcTemplate jdbc;

	public WorkPatternEditService(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	public List<CarerWorkPattern> list(String region) {
		Map<Integer, List<Line>> lines = new HashMap<>();
		jdbc.query("select w.* from carer_work_pattern w join employee e on e.id = w.employee_id "
				+ "where e.active and e.preferred_region = ? and w.status <> 'DISMISSED' order by w.id",
				rs -> { lines.computeIfAbsent(rs.getInt("employee_id"), k -> new ArrayList<>()).add(line(rs)); }, region);
		return jdbc.query("select id, btrim(first_name || ' ' || coalesce(last_name, '')) carer, contract_type, restricted_days, "
				+ "restricted_shifts from employee where active and preferred_region = ? order by carer, id",
				(rs, i) -> new CarerWorkPattern(rs.getInt("id"), rs.getString("carer"), rs.getString("contract_type"),
						split(rs.getString("restricted_days")), split(rs.getString("restricted_shifts")),
						lines.getOrDefault(rs.getInt("id"), List.of())), region);
	}

	/** Houses in use in the region, to choose from. */
	public List<String> houses(String region) {
		return jdbc.queryForList("select distinct btrim(location) h from shift_templates where active and region = ? "
				+ "and btrim(coalesce(location, '')) <> '' order by h", String.class, region);
	}

	/**
	 * Replaces a carer's pattern. {@code knownIds} are the lines the screen loaded: if they differ
	 * from what is stored, someone else has changed the pattern and nothing is saved.
	 */
	@Transactional
	public List<Line> save(int employeeId, List<Long> knownIds, List<Line> wanted, String user) {
		if (jdbc.queryForList("select id from employee where id = ? for update", Integer.class, employeeId).isEmpty()) {
			throw new IllegalArgumentException("Carer not found");
		}
		Map<Long, Line> stored = stored(employeeId).stream().collect(Collectors.toMap(Line::id, l -> l));
		if (!stored.keySet().equals(new HashSet<>(knownIds == null ? List.of() : knownIds))) {
			throw new IllegalArgumentException("Someone else has changed this pattern. Refresh and try again");
		}
		List<Line> lines = (wanted == null ? List.<Line>of() : wanted).stream().map(WorkPatternEditService::tidy).toList();
		check(lines);

		Set<Long> kept = new HashSet<>();
		List<Line> added = new ArrayList<>();
		for (Line l : lines) {
			Line before = l.id() == null ? null : stored.get(l.id());
			if (before == null || !samePattern(before, l) || !kept.add(l.id())) {
				added.add(l);
			} else if ("SUGGESTED".equals(before.status()) && !"SUGGESTED".equals(l.status())) {
				jdbc.update("update carer_work_pattern set status = 'CONFIRMED', updated_by = ?, updated_at = now() where id = ?",
						user, l.id());
			}
		}
		checkNames(added);
		for (Line gone : stored.values()) {
			if (kept.contains(gone.id())) {
				continue;
			}
			if ("SUGGESTED".equals(gone.status())) { // remembered, so it isn't suggested again
				jdbc.update("update carer_work_pattern set status = 'DISMISSED', updated_by = ?, updated_at = now() where id = ?",
						user, gone.id());
			} else {
				jdbc.update("delete from carer_work_pattern where id = ?", gone.id());
			}
		}
		for (Line l : added) {
			jdbc.update("insert into carer_work_pattern (employee_id, strength, day_of_week, cycle_weeks, week_of_cycle, location, "
					+ "shift_type, source, status, note, valid_from, valid_to, updated_by, updated_at) "
					+ "values (?, ?, ?, ?, ?, ?, ?, 'OPS', 'CONFIRMED', ?, ?, ?, ?, now())",
					employeeId, l.strength(), l.day(), l.cycleWeeks(), l.weekOfCycle(), l.location(), l.shiftType(), l.note(),
					l.validFrom() == null ? null : Date.valueOf(l.validFrom()), l.validTo() == null ? null : Date.valueOf(l.validTo()), user);
		}
		return stored(employeeId);
	}

	private List<Line> stored(int employeeId) {
		return jdbc.query("select * from carer_work_pattern where employee_id = ? and status <> 'DISMISSED' order by id", (rs, i) -> line(rs), employeeId);
	}

	/** Refuses lines that make no sense or contradict each other, before anything is changed. */
	static void check(List<Line> lines) {
		Set<List<Object>> seen = new HashSet<>();
		Map<String, String> days = new HashMap<>(); // week and day -> what the whole day is set to
		for (Line l : lines) {
			if (l.strength() == null || !STRENGTHS.contains(l.strength())) {
				throw new IllegalArgumentException("Choose usual, avoid or never");
			}
			if (l.day() != null && Arrays.stream(DayOfWeek.values()).noneMatch(d -> d.name().equals(l.day()))) {
				throw new IllegalArgumentException("Unknown day: " + l.day());
			}
			if ((l.cycleWeeks() != 1 && l.cycleWeeks() != 2 && l.cycleWeeks() != 4) || l.weekOfCycle() < 1
					|| l.weekOfCycle() > l.cycleWeeks()) {
				throw new IllegalArgumentException("A rota repeats every 1, 2 or 4 weeks");
			}
			if (l.day() == null && l.location() == null && l.shiftType() == null) {
				throw new IllegalArgumentException("Choose a day, a house or a shift type for each rule");
			}
			if ("USUAL".equals(l.strength()) && (l.day() == null || l.shiftType() != null)) {
				throw new IllegalArgumentException("Usual needs a day, and can't be for one shift type");
			}
			if (l.validFrom() != null && l.validTo() != null && l.validTo().isBefore(l.validFrom())) {
				throw new IllegalArgumentException("A rule can't end before it starts");
			}
			if (l.note() != null && l.note().length() > 500) {
				throw new IllegalArgumentException("Keep notes under 500 characters");
			}
			if (!seen.add(content(l))) {
				throw new IllegalArgumentException("The same rule is there twice");
			}
			if (l.day() != null && l.location() == null && l.shiftType() == null && l.validFrom() == null && l.validTo() == null) {
				for (int week = l.weekOfCycle(); week <= WEEKS; week += l.cycleWeeks()) {
					String before = days.putIfAbsent(week + l.day(), l.strength());
					if (before != null && !before.equals(l.strength())) {
						throw new IllegalArgumentException(l.day().charAt(0) + l.day().substring(1).toLowerCase()
								+ " is set to both " + before.toLowerCase() + " and " + l.strength().toLowerCase());
					}
				}
			}
		}
	}

	/** A misspelt house or shift type would never match a shift, so the rule would silently do nothing. */
	private void checkNames(List<Line> added) {
		Set<String> houses = added.stream().map(Line::location).filter(Objects::nonNull).collect(Collectors.toCollection(TreeSet::new));
		for (String house : houses) {
			if (jdbc.queryForList("select 1 from shift_templates where upper(btrim(location)) = upper(?) limit 1", Integer.class, house).isEmpty()) {
				throw new IllegalArgumentException("No such house: " + house);
			}
		}
		Set<String> types = added.stream().map(Line::shiftType).filter(Objects::nonNull).collect(Collectors.toCollection(TreeSet::new));
		for (String type : types) {
			if (jdbc.queryForList("select 1 from shift_type where code = ?", Integer.class, type).isEmpty()) {
				throw new IllegalArgumentException("No such shift type: " + type);
			}
		}
	}

	private static Line tidy(Line l) {
		return new Line(l.id(), blank(l.strength()), blank(l.day()), l.cycleWeeks(), l.weekOfCycle(), blank(l.location()),
				blank(l.shiftType()), l.status(), l.source(), blank(l.note()), l.validFrom(), l.validTo(), null, null);
	}

	private static String blank(String s) {
		return s == null || s.isBlank() ? null : s.trim();
	}

	/** What a line says, whoever set it and whatever its note. */
	static List<Object> content(Line l) {
		return Arrays.asList(l.strength(), l.day(), l.cycleWeeks(), l.weekOfCycle(),
				l.location() == null ? null : l.location().trim().toUpperCase(), l.shiftType(), l.validFrom(), l.validTo());
	}

	private static boolean samePattern(Line a, Line b) {
		return content(a).equals(content(b)) && Objects.equals(blank(a.note()), blank(b.note()));
	}

	private static List<String> split(String csv) {
		return csv == null ? List.of() : Arrays.stream(csv.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
	}

	static Line line(ResultSet rs) throws SQLException {
		return new Line(rs.getLong("id"), rs.getString("strength"), rs.getString("day_of_week"), rs.getInt("cycle_weeks"),
				rs.getInt("week_of_cycle"), rs.getString("location"), rs.getString("shift_type"), rs.getString("status"),
				rs.getString("source"), rs.getString("note"), rs.getObject("valid_from", LocalDate.class),
				rs.getObject("valid_to", LocalDate.class), rs.getString("updated_by"), rs.getObject("updated_at", LocalDateTime.class));
	}
}
