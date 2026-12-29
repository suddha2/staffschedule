package com.midco.rota.service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.IntStream;

import com.midco.rota.dto.CarerWorkPattern.Line;
import com.midco.rota.integration.PpShift;
import com.midco.rota.integration.PpShift.Kind;

/**
 * Works out work pattern suggestions from {@value #WEEKS} weeks of People Planner shifts. What a
 * carer does is judged on the last {@value #RECENT} weeks; the earlier ones show whether it is new,
 * and are needed to spot two- and four-week rotas. A pattern is only suggested when there is less
 * than a 1 in 100 chance of it being luck. No database here, so it can be tested on its own.
 */
public final class WorkPatternFinder {

	static final int WEEKS = 24;
	private static final int RECENT = 12;
	/** Weeks worked, or shifts at a house, needed before anything is suggested. */
	private static final int ENOUGH = 8;
	private static final double LUCK = 0.01;
	/** Enough random shuffles to place a chance near {@link #LUCK} reliably. */
	private static final int SHUFFLES = 4000;
	/** Pay periods, and so rota weeks, count from here (V051). */
	private static final LocalDate FIRST_WEEK = LocalDate.of(2025, 3, 31);
	private static final DateTimeFormatter SHORT = DateTimeFormatter.ofPattern("d MMM", Locale.UK);

	private static final Set<Kind> DAYTIME = EnumSet.of(Kind.DAY, Kind.FLOATING);
	private static final Set<Kind> NIGHT = EnumSet.of(Kind.WAKING_NIGHT);

	public record Carer(int id, String ppId, Set<String> barredDays, Set<String> barredShiftTypes) {
	}

	/** An app house and the shift types it uses. */
	public record House(String location, Set<String> shiftTypes) {
	}

	private record Days(int weeks, int[] worked, List<Integer> never, List<Integer> regular, double regularShare) {
	}

	private record Rota(int cycle, List<List<Integer>> days) {
	}

	/** What a carer did at one app house, added up over the People Planner houses it stands for. */
	private static final class AtHouse {
		private int shifts;
		private final Set<Kind> done = EnumSet.noneOf(Kind.class);
		private boolean noNights;
		private boolean noDays;
		private final Set<Integer> usualDays = new TreeSet<>();
	}

	private final LocalDate start;
	private final Map<Integer, List<House>> houses;
	private final Map<String, List<PpShift>> byCarer = new HashMap<>();
	private final Map<Integer, Map<Kind, Integer>> offered = new HashMap<>();
	private final String period;

	/**
	 * @param shifts every carer's shifts, not just the region's: a house's mix comes from all of them
	 * @param houses People Planner house id to the app houses it stands for
	 * @param dataTo the Sunday the shifts run to
	 */
	public WorkPatternFinder(Collection<PpShift> shifts, Map<Integer, List<House>> houses, LocalDate dataTo) {
		this.houses = houses;
		this.start = dataTo.plusDays(1).minusWeeks(WEEKS);
		this.period = SHORT.format(start.plusWeeks(RECENT)) + " to " + SHORT.format(dataTo);
		// A floating shift on a day with a day shift at the same house is part of the same day's work.
		Set<PpShift> all = new HashSet<>(shifts);
		for (PpShift s : shifts) {
			int week = week(s);
			if (week < 0 || week >= WEEKS || (s.kind() == Kind.FLOATING
					&& all.contains(new PpShift(s.employeeId(), s.locationId(), s.date(), Kind.DAY)))) {
				continue;
			}
			byCarer.computeIfAbsent(s.employeeId(), k -> new ArrayList<>()).add(s);
			if (week >= WEEKS - RECENT) {
				offered.computeIfAbsent(s.locationId(), k -> new EnumMap<>(Kind.class)).merge(s.kind(), 1, Integer::sum);
			}
		}
	}

	private int week(PpShift s) {
		return Math.floorDiv((int) ChronoUnit.DAYS.between(start, s.date()), 7);
	}

	private static int day(PpShift s) {
		return s.date().getDayOfWeek().getValue() - 1;
	}

	/** The lines to suggest for a carer; none if nothing stands out. */
	public List<Line> suggest(Carer carer) {
		List<PpShift> shifts = byCarer.getOrDefault(carer.ppId(), List.of()).stream()
				.sorted(Comparator.comparing(PpShift::date).thenComparing(PpShift::locationId).thenComparing(PpShift::kind)).toList();
		List<PpShift> recent = shifts.stream().filter(s -> week(s) >= WEEKS - RECENT).toList();
		if (recent.isEmpty()) {
			return List.of();
		}
		Random random = new Random(carer.ppId().hashCode()); // the same shifts always give the same suggestions
		Map<List<Object>, Line> lines = new LinkedHashMap<>();
		days(carer, shifts, recent, random, lines);
		houses(carer, recent, random, lines);
		return List.copyOf(lines.values());
	}

	// ---- days of the week

	private void days(Carer carer, List<PpShift> shifts, List<PpShift> recent, Random random, Map<List<Object>, Line> lines) {
		boolean[][] worked = new boolean[WEEKS][7];
		shifts.forEach(s -> worked[week(s)][day(s)] = true);
		Days now = stats(worked, WEEKS - RECENT, WEEKS);
		if (now.weeks() < ENOUGH) {
			return;
		}
		Rota rota = rota(worked, random);
		boolean sameDays = !now.regular().isEmpty() && now.regularShare() >= 0.85;
		String since = since(now, stats(worked, 0, WEEKS - RECENT));
		String what = rota != null ? (rota.cycle() == 2 ? "Two-week rota." : "Four-week rota.")
				: sameDays ? "Same days every week." : "No shifts on the days marked avoid.";
		String note = "People Planner, " + period + ": worked " + now.weeks() + " weeks. " + what + since;

		if (rota != null) {
			for (int d = 0; d < 7; d++) {
				int day = d;
				List<Integer> on = IntStream.range(0, rota.cycle()).filter(w -> rota.days().get(w).contains(day)).boxed().toList();
				if (on.size() == rota.cycle()) {
					add(lines, "USUAL", d, 1, 1, null, null, note);
				} else {
					on.forEach(w -> add(lines, "USUAL", day, rota.cycle(), w + 1, null, null, note));
				}
			}
		} else if (sameDays) {
			now.regular().forEach(d -> add(lines, "USUAL", d, 1, 1, null, null, note));
		}
		boolean lead = 2 * recent.stream().filter(s -> s.kind() == Kind.SHIFT_LEAD).count() >= recent.size();
		if (!lead) {
			now.never().stream().filter(d -> !carer.barredDays().contains(DayOfWeek.of(d + 1).name()))
					.forEach(d -> add(lines, "AVOID", d, 1, 1, null, null, note));
		}
	}

	/** Days never worked and days nearly always worked, in the weeks with any work. */
	private static Days stats(boolean[][] worked, int from, int to) {
		int[] count = new int[7];
		int weeks = 0;
		int total = 0;
		double never = 1; // chance of missing a given day every week, if days were picked at random
		double[] times = { 1 }; // chance of working a given day 0, 1, 2... times
		for (int w = from; w < to; w++) {
			int days = 0;
			for (int d = 0; d < 7; d++) {
				if (worked[w][d]) {
					days++;
					count[d]++;
				}
			}
			if (days == 0) {
				continue;
			}
			weeks++;
			total += days;
			double p = days / 7.0;
			never *= 1 - p;
			double[] next = new double[times.length + 1];
			for (int i = 0; i < times.length; i++) {
				next[i] += times[i] * (1 - p);
				next[i + 1] += times[i] * p;
			}
			times = next;
		}
		List<Integer> neverDays = new ArrayList<>();
		List<Integer> regular = new ArrayList<>();
		int onRegular = 0;
		if (weeks >= ENOUGH) {
			for (int d = 0; d < 7; d++) {
				if (count[d] == 0 && never < LUCK) {
					neverDays.add(d);
				}
				if (count[d] >= 0.85 * weeks && Arrays.stream(times, count[d], times.length).sum() < LUCK) {
					regular.add(d);
					onRegular += count[d];
				}
			}
		}
		return new Days(weeks, count, neverDays, regular, total == 0 ? 0 : (double) onRegular / total);
	}

	private String since(Days now, Days before) {
		if ((now.never().isEmpty() && now.regular().isEmpty()) || before.weeks() < ENOUGH) {
			return "";
		}
		boolean same = now.never().isEmpty() ? now.regular().stream().allMatch(d -> before.worked()[d] >= 0.7 * before.weeks())
				: now.never().stream().allMatch(d -> before.worked()[d] <= 0.1 * before.weeks());
		return same ? " The same since " + SHORT.format(start) + "." : " Different before " + SHORT.format(start.plusWeeks(RECENT)) + ".";
	}

	/** A two- or four-week rota: weeks that far apart match clearly better than other weeks do. */
	private Rota rota(boolean[][] worked, Random random) {
		List<Integer> weeks = IntStream.range(0, WEEKS).filter(w -> any(worked[w])).boxed().toList();
		if (weeks.size() < 14) {
			return null;
		}
		double[] match = new double[5]; // by weeks apart, 1 to 4
		for (int gap = 1; gap <= 4; gap++) {
			match[gap] = match(worked, gap);
			if (match[gap] < 0) {
				return null;
			}
		}
		int cycle = 0;
		if (match[2] - Math.max(match[1], match[3]) >= 0.12) {
			cycle = 2;
		}
		if (match[4] - Math.max(match[1], Math.max(match[2], match[3])) >= 0.12) {
			cycle = 4;
		}
		if (cycle == 4 && !beatsShuffled(worked, weeks, 4, match[4], random)) {
			cycle = match[2] - Math.max(match[1], match[3]) >= 0.12 ? 2 : 0;
		}
		if (cycle == 0 || (cycle == 2 && !beatsShuffled(worked, weeks, 2, match[2], random))) {
			return null;
		}
		int before = (int) ChronoUnit.WEEKS.between(FIRST_WEEK, start);
		List<List<Integer>> days = new ArrayList<>();
		for (int q = 0; q < cycle; q++) {
			int[] count = new int[7];
			int n = 0;
			for (int w = cycle == 2 ? WEEKS - RECENT : 0; w < WEEKS; w++) {
				if (Math.floorMod(before + w, cycle) != q || (cycle == 2 && !any(worked[w]))) {
					continue; // a week with no work can be a week off in a four-week rota, so it counts there
				}
				n++;
				for (int d = 0; d < 7; d++) {
					count[d] += worked[w][d] ? 1 : 0;
				}
			}
			double needed = 0.65 * n;
			days.add(IntStream.range(0, 7).filter(d -> count[d] > 0 && count[d] >= needed).boxed().toList());
		}
		return new HashSet<>(days).size() == 1 ? null : new Rota(cycle, days);
	}

	private static boolean any(boolean[] week) {
		for (boolean day : week) {
			if (day) {
				return true;
			}
		}
		return false;
	}

	/** Share of days that are the same in weeks {@code gap} apart; -1 with too few such weeks. */
	private static double match(boolean[][] worked, int gap) {
		int same = 0;
		int n = 0;
		for (int w = 0; w + gap < WEEKS; w++) {
			if (any(worked[w]) && any(worked[w + gap])) {
				for (int d = 0; d < 7; d++) {
					n++;
					same += worked[w][d] == worked[w + gap][d] ? 1 : 0;
				}
			}
		}
		return n >= 56 ? (double) same / n : -1;
	}

	private static boolean beatsShuffled(boolean[][] worked, List<Integer> weeks, int gap, double found, Random random) {
		int asGood = 0;
		for (int r = 0; r < SHUFFLES; r++) {
			List<Integer> order = new ArrayList<>(weeks);
			Collections.shuffle(order, random);
			boolean[][] mixed = worked.clone();
			for (int i = 0; i < order.size(); i++) {
				mixed[weeks.get(i)] = worked[order.get(i)];
			}
			asGood += match(mixed, gap) >= found ? 1 : 0;
		}
		return (asGood + 1.0) / (SHUFFLES + 1) < LUCK;
	}

	// ---- houses

	private void houses(Carer carer, List<PpShift> recent, Random random, Map<List<Object>, Line> lines) {
		Map<Integer, List<PpShift>> byLocation = new TreeMap<>();
		recent.forEach(s -> byLocation.computeIfAbsent(s.locationId(), k -> new ArrayList<>()).add(s));
		Map<String, AtHouse> atHouses = new LinkedHashMap<>();
		Map<String, House> known = new HashMap<>();
		byLocation.forEach((location, there) -> {
			Set<Integer> usualDays = byLocation.size() > 1 ? usualDays(location, recent, random) : Set.of();
			for (House house : there.size() < 4 ? List.<House>of() : houses.getOrDefault(location, List.of())) {
				known.put(house.location(), house);
				AtHouse a = atHouses.computeIfAbsent(house.location(), k -> new AtHouse());
				a.shifts += there.size();
				there.forEach(s -> a.done.add(s.kind()));
				a.noNights |= neverDone(location, there, NIGHT);
				a.noDays |= neverDone(location, there, DAYTIME);
				a.usualDays.addAll(usualDays);
			}
		});
		atHouses.forEach((name, a) -> {
			String note = "People Planner, " + period + ": " + a.shifts + " shifts there, none of them ";
			if (a.noNights && Collections.disjoint(a.done, NIGHT)) {
				avoidTypes(carer, known.get(name), List.of("WAKING_NIGHT"), note + "waking nights.", lines);
			}
			if (a.noDays && Collections.disjoint(a.done, DAYTIME)) {
				avoidTypes(carer, known.get(name), List.of("DAY", "LONG_DAY", "FLOATING"), note + "day shifts.", lines);
			}
			a.usualDays.forEach(d -> add(lines, "USUAL", d, 1, 1, name, null, "Works at the house shown mostly on that day."));
		});
	}

	/** The house runs these shifts, but the carer has never done one in enough shifts there. */
	private boolean neverDone(int location, List<PpShift> there, Set<Kind> kinds) {
		if (there.size() < ENOUGH || there.stream().anyMatch(s -> kinds.contains(s.kind()))) {
			return false;
		}
		Map<Kind, Integer> mix = offered.get(location);
		double share = kinds.stream().mapToInt(k -> mix.getOrDefault(k, 0)).sum()
				/ (double) mix.values().stream().mapToInt(Integer::intValue).sum();
		return share >= 0.05 && Math.pow(1 - share, there.size()) < LUCK;
	}

	private static void avoidTypes(Carer carer, House house, List<String> types, String note, Map<List<Object>, Line> lines) {
		types.stream().filter(t -> house.shiftTypes().contains(t) && !carer.barredShiftTypes().contains(t))
				.forEach(t -> add(lines, "AVOID", null, 1, 1, house.location(), t, note));
	}

	/** The one or two days the carer is mostly at this house, if their days there differ from their other days. */
	private static Set<Integer> usualDays(int location, List<PpShift> recent, Random random) {
		record Visit(LocalDate date, int location) {
		}
		List<Visit> visits = recent.stream().map(s -> new Visit(s.date(), s.locationId())).distinct().toList();
		List<Integer> all = new ArrayList<>(visits.stream().map(v -> v.date().getDayOfWeek().getValue() - 1).toList());
		List<Integer> here = visits.stream().filter(v -> v.location() == location).map(v -> v.date().getDayOfWeek().getValue() - 1).toList();
		if (here.size() < ENOUGH || here.size() >= 0.9 * all.size()) {
			return Set.of();
		}
		double found = topTwo(here);
		if (found < 0.8) {
			return Set.of();
		}
		int asGood = 0;
		for (int r = 0; r < SHUFFLES; r++) {
			Collections.shuffle(all, random);
			asGood += topTwo(all.subList(0, here.size())) >= found ? 1 : 0;
		}
		if ((asGood + 1.0) / (SHUFFLES + 1) >= LUCK) {
			return Set.of();
		}
		Set<Integer> days = new TreeSet<>();
		IntStream.range(0, 7).filter(d -> Collections.frequency(here, d) >= 0.2 * here.size()).forEach(days::add);
		return days;
	}

	private static double topTwo(List<Integer> days) {
		int[] count = new int[7];
		days.forEach(d -> count[d]++);
		Arrays.sort(count);
		return (double) (count[6] + count[5]) / days.size();
	}

	private static void add(Map<List<Object>, Line> lines, String strength, Integer day, int cycle, int week, String location,
			String shiftType, String note) {
		String dayName = day == null ? null : DayOfWeek.of(day + 1).name();
		lines.putIfAbsent(Arrays.asList(strength, dayName, cycle, week, location, shiftType),
				new Line(null, strength, dayName, cycle, week, location, shiftType, "SUGGESTED", "PP", note, null, null, null, null));
	}
}
