package staffschedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

import com.midco.rota.dto.CarerWorkPattern.Line;
import com.midco.rota.integration.PpShift;
import com.midco.rota.integration.PpShift.Kind;
import com.midco.rota.service.WorkPatternFinder;
import com.midco.rota.service.WorkPatternFinder.Carer;
import com.midco.rota.service.WorkPatternFinder.House;

/** What is suggested from 24 weeks of People Planner shifts, Mon 22 Jun to Sun 6 Dec 2026. */
class WorkPatternFinderTest {

	private static final LocalDate END = LocalDate.of(2026, 12, 6);
	private static final LocalDate START = LocalDate.of(2026, 6, 22);
	private static final Map<Integer, List<House>> HOUSES = Map.of(
			1, List.of(new House("GLEBE", Set.of("LONG_DAY", "WAKING_NIGHT", "SLEEP_IN"))),
			2, List.of(new House("AUDLEY", Set.of("DAY", "LONG_DAY", "FLOATING", "WAKING_NIGHT"))));

	private final List<PpShift> shifts = new ArrayList<>();

	/** Works these days (0 = Monday) in week {@code w} of the 24. */
	private void work(String carer, int house, Kind kind, int w, int... days) {
		for (int d : days) {
			shifts.add(new PpShift(carer, house, START.plusWeeks(w).plusDays(d), kind));
		}
	}

	private Set<String> suggest(Carer carer) {
		Set<String> out = new TreeSet<>();
		for (Line l : new WorkPatternFinder(shifts, HOUSES, END).suggest(carer)) {
			assertEquals("SUGGESTED", l.status());
			assertEquals("PP", l.source());
			out.add(l.strength() + " " + l.day() + " " + l.weekOfCycle() + "/" + l.cycleWeeks() + " " + l.location() + " " + l.shiftType());
		}
		return out;
	}

	private static Carer carer(Set<String> barredDays, Set<String> barredTypes) {
		return new Carer(1, "502", barredDays, barredTypes);
	}

	private static final Carer CARER = carer(Set.of(), Set.of());

	@Test
	void theSameDaysEveryWeek() {
		for (int w = 0; w < 24; w++) {
			work("502", 1, Kind.DAY, w, 0, 1, 2);
		}
		assertEquals(Set.of("USUAL MONDAY 1/1 null null", "USUAL TUESDAY 1/1 null null", "USUAL WEDNESDAY 1/1 null null",
				"AVOID THURSDAY 1/1 null null", "AVOID FRIDAY 1/1 null null", "AVOID SATURDAY 1/1 null null",
				"AVOID SUNDAY 1/1 null null"), suggest(CARER));
		Line line = new WorkPatternFinder(shifts, HOUSES, END).suggest(CARER).get(0);
		assertEquals("People Planner, 14 Sept to 6 Dec: worked 12 weeks. Same days every week. The same since 22 Jun.".replace("Sept", "Sep"),
				line.note().replace("Sept", "Sep"));
	}

	@Test
	void aTwoWeekRotaCountsWeeksFromTheFirstPayPeriod() {
		for (int w = 0; w < 24; w++) { // 22 Jun 2026 is 64 weeks after 31 Mar 2025, so week 1 of 2
			work("502", 1, Kind.DAY, w, w % 2 == 0 ? new int[] { 0, 1, 4 } : new int[] { 0, 2, 5 });
		}
		assertEquals(Set.of("USUAL MONDAY 1/1 null null", "USUAL TUESDAY 1/2 null null", "USUAL FRIDAY 1/2 null null",
				"USUAL WEDNESDAY 2/2 null null", "USUAL SATURDAY 2/2 null null", "AVOID THURSDAY 1/1 null null",
				"AVOID SUNDAY 1/1 null null"), suggest(CARER));
	}

	@Test
	void aFourWeekRotaCanHaveAWeekOff() {
		int[][] days = { { 0, 1 }, { 2, 3 }, { 4, 5 }, {} };
		for (int w = 0; w < 24; w++) {
			work("502", 1, Kind.DAY, w, days[w % 4]);
		}
		Set<String> found = suggest(CARER);
		assertTrue(found.containsAll(Set.of("USUAL MONDAY 1/4 null null", "USUAL THURSDAY 2/4 null null", "USUAL SATURDAY 3/4 null null")), found.toString());
		assertTrue(found.stream().noneMatch(l -> l.contains(" 4/4 ")), found.toString());
	}

	@Test
	void changingDaysOrTooFewWeeksSuggestNothing() {
		for (int w = 0; w < 24; w++) {
			work("502", 1, Kind.DAY, w, w % 7, (w * 3 + 2) % 7);
		}
		assertEquals(Set.of(), suggest(CARER));
		shifts.clear();
		for (int w = 17; w < 24; w++) {
			work("502", 1, Kind.DAY, w, 0, 1, 2);
		}
		assertEquals(Set.of(), suggest(CARER));
	}

	@Test
	void daysAndShiftTypesAlreadyBarredAreNotRepeated() {
		for (int w = 0; w < 24; w++) {
			work("502", 1, Kind.DAY, w, 0, 1, 2, 3, 4);
			work("9", 1, Kind.WAKING_NIGHT, w, 0, 1, 2, 3, 4, 5, 6);
		}
		Set<String> found = suggest(carer(Set.of("SATURDAY"), Set.of()));
		assertTrue(found.contains("AVOID SUNDAY 1/1 null null") && found.contains("AVOID null 1/1 GLEBE WAKING_NIGHT"), found.toString());
		assertTrue(found.stream().noneMatch(l -> l.contains("SATURDAY")), found.toString());
		found = suggest(carer(Set.of("SATURDAY", "SUNDAY"), Set.of("WAKING_NIGHT")));
		assertTrue(found.stream().noneMatch(l -> l.startsWith("AVOID")), found.toString());
	}

	@Test
	void aLeadsFreeDaysAreNotAvoided() {
		for (int w = 0; w < 24; w++) {
			work("502", 1, Kind.SHIFT_LEAD, w, 0, 1, 2, 3, 4);
		}
		assertTrue(suggest(CARER).stream().allMatch(l -> l.startsWith("USUAL")));
	}

	@Test
	void dayShiftsNeverDoneAtAHouseOnlyCoverTheTypesItUses() {
		for (int w = 0; w < 24; w++) {
			work("502", 1, Kind.WAKING_NIGHT, w, w % 7, (w * 3 + 2) % 7);
			work("9", 1, Kind.DAY, w, 0, 1, 2, 3, 4, 5, 6);
		}
		assertEquals(Set.of("AVOID null 1/1 GLEBE LONG_DAY"), suggest(CARER));
	}

	@Test
	void aHouseWorkedMostlyOnOneDay() {
		for (int w = 0; w < 24; w++) {
			work("502", 2, Kind.DAY, w, 0);
			work("502", 1, Kind.DAY, w, 1 + w % 6, 1 + (w * 5 + 3) % 6);
		}
		Set<String> found = suggest(CARER);
		assertTrue(found.contains("USUAL MONDAY 1/1 AUDLEY null"), found.toString());
	}

	@Test
	void theSameShiftsGiveTheSameSuggestions() {
		for (int w = 0; w < 24; w++) {
			work("502", 1 + w % 2, Kind.DAY, w, w % 2 == 0 ? new int[] { 0, 1 } : new int[] { 3, 4 });
		}
		assertEquals(suggest(CARER), suggest(CARER));
	}
}
