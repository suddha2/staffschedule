package staffschedule;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.sql.Date;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import com.midco.rota.integration.PpShift;
import com.midco.rota.integration.PpShift.Kind;
import com.midco.rota.integration.PpShiftFeed;
import com.midco.rota.service.PpShiftDownloadService;

/** The nightly copy of People Planner shifts: what is kept, and that a failure keeps the old copy. */
class PpShiftDownloadServiceTest {

	private static final LocalDate SUNDAY = LocalDate.of(2026, 12, 6);

	private final PpShiftFeed feed = mock(PpShiftFeed.class);
	private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
	private final TransactionTemplate tx = mock(TransactionTemplate.class);
	private final PpShiftDownloadService svc = new PpShiftDownloadService(feed, jdbc, tx);

	@BeforeEach
	void setUp() {
		when(feed.isEnabled()).thenReturn(true);
		doAnswer(i -> {
			i.<Consumer<Object>>getArgument(0).accept(null);
			return null;
		}).when(tx).executeWithoutResult(any());
	}

	private static PpShift on(LocalDate date) {
		return new PpShift("502", 8, date, Kind.DAY);
	}

	@Test
	@SuppressWarnings("unchecked")
	void keepsTwentyFourFullWeeksUpToTheLastSunday() throws IOException {
		PpShift first = on(LocalDate.of(2026, 6, 22));
		PpShift last = on(SUNDAY);
		when(feed.download(any(), any())).thenReturn(new PpShiftFeed.Result(LocalDateTime.of(2026, 12, 9, 22, 3),
				List.of(on(first.date().minusDays(1)), first, last, on(SUNDAY.plusDays(1)))));
		svc.nightly();
		verify(jdbc, timeout(5000)).update(contains("problem = null"), eq(Date.valueOf(SUNDAY)));
		ArgumentCaptor<Collection<PpShift>> stored = ArgumentCaptor.forClass(Collection.class);
		verify(jdbc).batchUpdate(contains("insert into pp_shift"), stored.capture(), anyInt(), any());
		assertTrue(List.of(first, last).equals(List.copyOf(stored.getValue())), stored.getValue().toString());
	}

	@Test
	void aFailedOrEmptyDownloadKeepsTheOldCopy() throws IOException {
		when(feed.download(any(), any())).thenThrow(new IOException("cut short"))
				.thenReturn(new PpShiftFeed.Result(SUNDAY.plusDays(1).atTime(9, 0), List.of(on(SUNDAY.minusWeeks(5)))));
		svc.nightly();
		verify(jdbc, timeout(5000)).update(contains("problem = ?"), eq("cut short"));
		// the first try has to finish before the next can start
		for (int i = 0; i < 50 && org.mockito.Mockito.mockingDetails(jdbc).getInvocations().size() < 2; i++) {
			svc.nightly();
			try {
				Thread.sleep(50);
			} catch (InterruptedException e) {
				throw new IllegalStateException(e);
			}
		}
		verify(jdbc, timeout(5000)).update(contains("problem = ?"), contains("no shifts for the week"));
		verify(jdbc, never()).update(eq("delete from pp_shift"));
	}

	@Test
	void doesNothingWithoutAnAddressAndKey() throws IOException {
		when(feed.isEnabled()).thenReturn(false);
		svc.nightly();
		svc.onStart();
		verify(feed, never()).download(any(), any());
		verify(jdbc, never()).update(anyString(), any(Object[].class));
		assertFalse(feed.isEnabled());
	}
}
