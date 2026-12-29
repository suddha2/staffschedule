package staffschedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.Test;

import com.midco.rota.integration.PeoplePlannerProperties;
import com.midco.rota.integration.PpShift;
import com.midco.rota.integration.PpShift.Kind;
import com.midco.rota.integration.PpShiftFeed;

/** Reading the People Planner shifts file, and fetching it. */
class PpShiftFeedTest {

	private static final String HEADER = "\"ServiceDutyID\",\"ServiceLocationID\",\"PlannedDate\",\"ActualEmployeeID\","
			+ "\"ActualServiceTypeUniqueNumber\",\"ServiceDutyComment\",\"ServiceDutyCancellationTypeUniqueNumber\",\"ServiceDutyLastUpdatedDateTime\"\r\n";
	private static final LocalDate FROM = LocalDate.of(2026, 9, 14);
	private static final LocalDate TO = LocalDate.of(2026, 12, 6);

	private static String row(String date, String carer, String type, String comment, String cancelled) {
		return "\"1\",\"8\",\"" + date + "\",\"" + carer + "\",\"" + type + "\",\"" + comment + "\",\"" + cancelled + "\",\"07-12-2026 22:03:17\"\r\n";
	}

	private static byte[] gzip(String s) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
			gz.write(s.getBytes(StandardCharsets.UTF_8));
		}
		return out.toByteArray();
	}

	private static PpShiftFeed.Result read(byte[] body) throws IOException {
		return PpShiftFeed.read(new ByteArrayInputStream(body), FROM, TO);
	}

	@Test
	void keepsRecentStaffedShiftsOnceEach() throws IOException {
		String csv = HEADER + row("14-09-2026", "502", "72", "", "") + row("14-09-2026", "502", "72", "second half of the day", "0")
				+ row("15-09-2026", "502", "73", "", "") + row("16-09-2026", "", "72", "nobody on it", "")
				+ row("17-09-2026", "502", "72", "cancelled", "4") + row("18-09-2026", "502", "12", "care call", "")
				+ row("13-09-2026", "502", "72", "too early", "") + row("07-12-2026", "502", "72", "too late", "");
		PpShiftFeed.Result r = read(gzip(csv));
		assertEquals(List.of(new PpShift("502", 8, FROM, Kind.DAY), new PpShift("502", 8, LocalDate.of(2026, 9, 15), Kind.WAKING_NIGHT)), r.shifts());
		assertEquals(LocalDateTime.of(2026, 12, 7, 22, 3, 17), r.updatedTo());
	}

	@Test
	void commentsCanHoldCommasQuotesAndLineBreaks() throws IOException {
		String csv = HEADER + row("14-09-2026", "502", "72", "late, said \"\"traffic\"\"\r\nrang in,,", "") + row("15-09-2026", "7", "78", "", "");
		assertEquals(Set.of("502", "7"), Set.copyOf(read(csv.getBytes(StandardCharsets.UTF_8)).shifts().stream().map(PpShift::employeeId).toList()));
	}

	@Test
	void aFileCutShortOrOfTheWrongKindIsRefused() throws IOException {
		byte[] whole = gzip(HEADER + row("14-09-2026", "502", "72", "", ""));
		assertThrows(EOFException.class, () -> read(Arrays.copyOf(whole, whole.length - 12)));
		assertThrows(IllegalStateException.class, () -> read("{\"message\":\"not ready\"}".getBytes(StandardCharsets.UTF_8)));
	}

	@Test
	void sendsTheKeyAndFollowsTheRedirect() throws IOException {
		byte[] body = gzip(HEADER + row("14-09-2026", "502", "72", "", ""));
		ServerSocket server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
		Thread.ofPlatform().daemon(true).start(() -> serve(server, body));
		try {
			PeoplePlannerProperties props = new PeoplePlannerProperties();
			props.setShiftsUrl("http://127.0.0.1:" + server.getLocalPort() + "/ds/shifts");
			assertTrue(!new PpShiftFeed(props).isEnabled());
			props.setShiftsKey("the-key");
			assertTrue(new PpShiftFeed(props).isEnabled());
			assertEquals(1, new PpShiftFeed(props).download(FROM, TO).shifts().size());
			props.setShiftsKey("wrong");
			assertThrows(IOException.class, () -> new PpShiftFeed(props).download(FROM, TO));
		} finally {
			server.close();
		}
	}

	/** Asks for the key, then redirects to the file, as People Planner does. */
	private static void serve(ServerSocket server, byte[] body) {
		while (!server.isClosed()) {
			try (Socket socket = server.accept()) {
				BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
				String path = in.readLine();
				boolean key = false;
				for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) {
					key |= line.equals("Authorization: the-key");
				}
				boolean data = path.contains("/data?code=1");
				String head = data ? "200 OK\r\nContent-Length: " + body.length
						: key ? "301 Moved\r\nLocation: /data?code=1\r\nContent-Length: 0" : "401 No\r\nContent-Length: 0";
				socket.getOutputStream().write(("HTTP/1.1 " + head + "\r\nConnection: close\r\n\r\n").getBytes());
				if (data) {
					socket.getOutputStream().write(body);
				}
			} catch (IOException e) {
				return;
			}
		}
	}
}
