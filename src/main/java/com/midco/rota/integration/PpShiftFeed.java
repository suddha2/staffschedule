package com.midco.rota.integration;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;

import org.springframework.stereotype.Component;

import com.midco.rota.integration.PpShift.Kind;

/**
 * Reads the People Planner shifts stream: a gzipped CSV of every duty ever planned (over 2 million
 * rows, 200+ columns, no filtering, about an hour to arrive). Rows are read as they come and only
 * recent staffed shifts are kept.
 */
@Component
public class PpShiftFeed {

	/** {@code updatedTo} is when People Planner last changed any row: how fresh the data is. */
	public record Result(LocalDateTime updatedTo, List<PpShift> shifts) {
	}

	private static final int CONNECT_TIMEOUT = (int) Duration.ofSeconds(30).toMillis();
	/** Longest silence before giving up. The stream can take minutes to start. */
	private static final int READ_TIMEOUT = (int) Duration.ofMinutes(10).toMillis();

	private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd-MM-yyyy HH:mm:ss");
	private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd-MM-yyyy");

	private static final String[] COLUMNS = { "ServiceLocationID", "PlannedDate", "ActualEmployeeID",
			"ActualServiceTypeUniqueNumber", "ServiceDutyCancellationTypeUniqueNumber", "ServiceDutyLastUpdatedDateTime" };

	/** People Planner's service types. Care calls, home support, training, shadowing, on call and ad hoc are left out. */
	private static final Map<String, Kind> KINDS = Map.ofEntries(
			Map.entry("70", Kind.DAY), Map.entry("72", Kind.DAY), Map.entry("105", Kind.DAY), Map.entry("108", Kind.DAY),
			Map.entry("74", Kind.FLOATING), Map.entry("107", Kind.FLOATING), Map.entry("111", Kind.FLOATING),
			Map.entry("73", Kind.WAKING_NIGHT), Map.entry("106", Kind.WAKING_NIGHT), Map.entry("109", Kind.WAKING_NIGHT),
			Map.entry("69", Kind.SLEEP_IN), Map.entry("78", Kind.SLEEP_IN), Map.entry("102", Kind.SLEEP_IN),
			Map.entry("71", Kind.SHIFT_LEAD), Map.entry("104", Kind.SHIFT_LEAD),
			Map.entry("110", Kind.SENIOR_CARER));

	private final PeoplePlannerProperties props;

	public PpShiftFeed(PeoplePlannerProperties props) {
		this.props = props;
	}

	public boolean isEnabled() {
		return filled(props.getShiftsUrl()) && filled(props.getShiftsKey());
	}

	/** Downloads the stream, keeping shifts from {@code from} to {@code to}. Fails if it is cut short. */
	public Result download(LocalDate from, LocalDate to) throws IOException {
		HttpURLConnection http = (HttpURLConnection) URI.create(props.getShiftsUrl().trim()).toURL().openConnection();
		http.setConnectTimeout(CONNECT_TIMEOUT);
		http.setReadTimeout(READ_TIMEOUT);
		http.setRequestProperty("Authorization", props.getShiftsKey().trim());
		try {
			// Redirects to the data itself, which the connection follows.
			int status = http.getResponseCode();
			if (status != HttpURLConnection.HTTP_OK) {
				throw new IOException("People Planner answered with status " + status);
			}
			try (InputStream body = http.getInputStream()) {
				return read(body, from, to);
			}
		} finally {
			http.disconnect();
		}
	}

	/** Reads the CSV, gzipped or plain. */
	public static Result read(InputStream body, LocalDate from, LocalDate to) throws IOException {
		BufferedInputStream in = new BufferedInputStream(body, 1 << 16);
		in.mark(2);
		boolean gzip = in.read() == 0x1f && in.read() == 0x8b;
		in.reset();
		Collector rows = new Collector(from, to);
		try (Reader csv = new BufferedReader(new InputStreamReader(gzip ? new GZIPInputStream(in, 1 << 16) : in,
				StandardCharsets.UTF_8), 1 << 16)) {
			forEachRow(csv, rows);
		}
		return rows.result();
	}

	/** Splits CSV into rows. Quoted values can hold commas, line breaks and doubled quotes. */
	static void forEachRow(Reader csv, Consumer<List<String>> row) throws IOException {
		List<String> cells = new ArrayList<>();
		StringBuilder cell = new StringBuilder();
		boolean quoted = false;
		boolean closing = false; // the last character was a quote inside a quoted value
		for (int c; (c = csv.read()) != -1;) {
			if (quoted && !closing) {
				if (c == '"') {
					closing = true;
				} else {
					cell.append((char) c);
				}
				continue;
			}
			if (closing) {
				closing = false;
				if (c == '"') {
					cell.append('"');
					continue;
				}
				quoted = false;
			}
			if (c == '"') {
				quoted = true;
			} else if (c == ',') {
				cells.add(cell.toString());
				cell.setLength(0);
			} else if (c == '\n') {
				cells.add(cell.toString());
				cell.setLength(0);
				row.accept(cells);
				cells.clear();
			} else if (c != '\r') {
				cell.append((char) c);
			}
		}
		if (cell.length() > 0 || !cells.isEmpty()) {
			cells.add(cell.toString());
			row.accept(cells);
		}
	}

	private static boolean filled(String s) {
		return s != null && !s.isBlank();
	}

	/** Keeps the shifts wanted, once each: the file repeats duties and splits long days into parts. */
	private static final class Collector implements Consumer<List<String>> {

		private final LocalDate from;
		private final LocalDate to;
		private final Set<PpShift> shifts = new LinkedHashSet<>();
		private int[] at;
		private int width;
		private LocalDateTime updatedTo;

		private Collector(LocalDate from, LocalDate to) {
			this.from = from;
			this.to = to;
		}

		@Override
		public void accept(List<String> row) {
			if (at == null) {
				List<String> header = row.stream().map(h -> h.replace("\uFEFF", "").trim()).toList();
				at = Arrays.stream(COLUMNS).mapToInt(header::indexOf).toArray();
				if (Arrays.stream(at).anyMatch(i -> i < 0)) {
					throw new IllegalStateException("The People Planner answer is not the shifts file");
				}
				width = header.size();
				return;
			}
			if (row.size() < width) {
				return; // blank line
			}
			String updated = row.get(at[5]).trim();
			if (!updated.isEmpty()) {
				LocalDateTime time = LocalDateTime.parse(updated, TIME);
				if ((updatedTo == null || time.isAfter(updatedTo)) && time.isBefore(LocalDateTime.now().plusDays(1))) {
					updatedTo = time;
				}
			}
			String day = row.get(at[1]).trim();
			String employee = row.get(at[2]).trim();
			Kind kind = KINDS.get(row.get(at[3]).trim());
			String cancelled = row.get(at[4]).trim();
			if (kind == null || employee.isEmpty() || day.isEmpty() || !(cancelled.isEmpty() || cancelled.equals("0"))) {
				return;
			}
			LocalDate date = LocalDate.parse(day.substring(0, 10), DATE);
			if (!date.isBefore(from) && !date.isAfter(to)) {
				shifts.add(new PpShift(employee, Integer.parseInt(row.get(at[0]).trim()), date, kind));
			}
		}

		private Result result() {
			return new Result(updatedTo, List.copyOf(shifts));
		}
	}
}
