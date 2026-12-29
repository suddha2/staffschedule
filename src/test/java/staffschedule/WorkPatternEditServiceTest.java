package staffschedule;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import com.midco.rota.dto.CarerWorkPattern.Line;
import com.midco.rota.service.WorkPatternEditService;

/** Saving a carer's work pattern: what is refused, and what a confirm changes. */
class WorkPatternEditServiceTest {

	private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
	private final WorkPatternEditService svc = new WorkPatternEditService(jdbc);

	private static Line line(Long id, String strength, String day, int cycle, int week, String house, String type, String status) {
		return new Line(id, strength, day, cycle, week, house, type, status, "PP", null, null, null, null, null);
	}

	private static Line day(String strength, String day) {
		return line(null, strength, day, 1, 1, null, null, "CONFIRMED");
	}

	@BeforeEach
	void aCarerWithOneSuggestion() {
		when(jdbc.queryForList(contains("from employee"), eq(Integer.class), any(Object[].class))).thenReturn(List.of(7));
		when(jdbc.queryForList(contains("shift_templates"), eq(Integer.class), any(Object[].class))).thenReturn(List.of(1));
		when(jdbc.queryForList(contains("from shift_type "), eq(Integer.class), any(Object[].class))).thenReturn(List.of(1));
		when(jdbc.query(contains("carer_work_pattern"), org.mockito.ArgumentMatchers.<RowMapper<Line>>any(), anyInt()))
				.thenReturn(List.of(line(5L, "AVOID", "MONDAY", 1, 1, null, null, "SUGGESTED")));
	}

	private void assertRefused(String message, Line... lines) {
		assertRefused(message, List.of(5L), lines);
	}

	private void assertRefused(String message, List<Long> knownIds, Line... lines) {
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> svc.save(7, knownIds, List.of(lines), "ops"));
		assertTrue(e.getMessage().contains(message), e.getMessage());
		verify(jdbc, never()).update(anyString(), any(Object[].class));
	}

	@Test
	void linesThatMakeNoSenseAreRefused() {
		assertRefused("usual, avoid or never", day("SOMETIMES", "MONDAY"));
		assertRefused("Unknown day", day("AVOID", "FUNDAY"));
		assertRefused("1, 2 or 4 weeks", line(null, "USUAL", "MONDAY", 3, 1, null, null, "CONFIRMED"));
		assertRefused("1, 2 or 4 weeks", line(null, "USUAL", "MONDAY", 2, 3, null, null, "CONFIRMED"));
		assertRefused("Choose a day, a house", line(null, "NEVER", null, 1, 1, " ", null, "CONFIRMED"));
		assertRefused("Usual needs a day", line(null, "USUAL", null, 1, 1, "GLEBE", null, "CONFIRMED"));
		assertRefused("there twice", day("AVOID", "MONDAY"), day("AVOID", "MONDAY"));
	}

	@Test
	void aDayCannotBeBothUsualAndAvoidedInTheSameWeek() {
		assertRefused("Monday is set to both", day("NEVER", "MONDAY"),
				line(null, "USUAL", "MONDAY", 2, 2, null, null, "CONFIRMED"));
	}

	@Test
	void weekOneAndWeekTwoCanDiffer() {
		svc.save(7, List.of(5L), List.of(line(null, "USUAL", "MONDAY", 2, 1, null, null, "CONFIRMED"),
				line(null, "AVOID", "MONDAY", 2, 2, null, null, "CONFIRMED")), "ops");
		verify(jdbc, times(2)).update(contains("insert into carer_work_pattern"), any(Object[].class));
	}

	@Test
	void someoneElsesChangeIsNotOverwritten() {
		assertRefused("Someone else has changed", List.of(), day("AVOID", "MONDAY"));
		assertRefused("Someone else has changed", List.of(5L, 6L), day("AVOID", "MONDAY"));
	}

	@Test
	void anUnknownHouseIsRefused() {
		when(jdbc.queryForList(contains("shift_templates"), eq(Integer.class), any(Object[].class))).thenReturn(List.of());
		assertRefused("No such house: GLEEB", line(null, "AVOID", null, 1, 1, "GLEEB", "WAKING_NIGHT", "CONFIRMED"));
	}

	@Test
	void confirmingASuggestionKeepsTheLine() {
		svc.save(7, List.of(5L), List.of(line(5L, "AVOID", "MONDAY", 1, 1, null, null, "CONFIRMED")), "ops");
		verify(jdbc).update(contains("status = 'CONFIRMED'"), eq("ops"), eq(5L));
		verify(jdbc, never()).update(contains("delete"), any(Object[].class));
		verify(jdbc, never()).update(contains("insert"), any(Object[].class));
	}

	@Test
	void aSuggestionLeftAloneStaysASuggestion() {
		svc.save(7, List.of(5L), List.of(line(5L, "AVOID", "MONDAY", 1, 1, null, null, "SUGGESTED")), "ops");
		verify(jdbc, never()).update(anyString(), any(Object[].class));
	}

	@Test
	void changingASuggestionReplacesItAsConfirmed() {
		svc.save(7, List.of(5L), List.of(line(5L, "NEVER", "MONDAY", 1, 1, null, null, "SUGGESTED")), "ops");
		verify(jdbc).update(contains("status = 'DISMISSED'"), eq("ops"), eq(5L));
		verify(jdbc).update(contains("'OPS', 'CONFIRMED'"), any(Object[].class));
	}

	@Test
	void aDismissedSuggestionIsRememberedButAConfirmedLineIsDeleted() {
		svc.save(7, List.of(5L), List.of(), "ops");
		verify(jdbc).update(contains("status = 'DISMISSED'"), eq("ops"), eq(5L));
		verify(jdbc, never()).update(contains("delete"), any(Object[].class));

		when(jdbc.query(contains("carer_work_pattern"), org.mockito.ArgumentMatchers.<RowMapper<Line>>any(), anyInt()))
				.thenReturn(List.of(line(6L, "AVOID", "MONDAY", 1, 1, null, null, "CONFIRMED")));
		svc.save(7, List.of(6L), List.of(), "ops");
		verify(jdbc).update(contains("delete from carer_work_pattern"), eq(6L));
	}
}
