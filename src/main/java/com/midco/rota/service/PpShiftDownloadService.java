package com.midco.rota.service;

import java.sql.Date;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.midco.rota.integration.PpShift;
import com.midco.rota.integration.PpShiftFeed;

/**
 * Keeps a copy of the last weeks of People Planner shifts (pp_shift, V052) for
 * {@link WorkPatternSuggestionService}. The download takes about an hour, so it runs at night on
 * its own thread. If it fails, the copy from the last good one stays.
 */
@Service
public class PpShiftDownloadService {

	/** {@code dataTo} is the last day of the last full week, or null before the first download. */
	public record Status(boolean enabled, boolean downloading, LocalDate dataTo, LocalDateTime downloadedAt, String problem) {
	}

	private static final Logger logger = LoggerFactory.getLogger(PpShiftDownloadService.class);
	/** The data can be some weeks old, so start further back than the weeks needed. */
	private static final int WEEKS_READ = WorkPatternFinder.WEEKS + 12;

	private final PpShiftFeed feed;
	private final JdbcTemplate jdbc;
	private final TransactionTemplate tx;
	private final AtomicBoolean downloading = new AtomicBoolean();

	public PpShiftDownloadService(PpShiftFeed feed, JdbcTemplate jdbc, TransactionTemplate tx) {
		this.feed = feed;
		this.jdbc = jdbc;
		this.tx = tx;
	}

	@Scheduled(cron = "${peopleplanner.shifts-cron:0 0 1 * * *}")
	public void nightly() {
		start();
	}

	/** The first time, don't wait for the night. */
	@EventListener(ApplicationReadyEvent.class)
	public void onStart() {
		if (feed.isEnabled() && status().dataTo() == null) {
			start();
		}
	}

	private void start() {
		if (feed.isEnabled()) {
			// Not on the scheduler's own thread, which also starts the solves.
			Thread.ofPlatform().name("pp-shift-download").daemon(true).start(this::download);
		}
	}

	public Status status() {
		return jdbc.queryForObject("select data_to, downloaded_at, problem from pp_shift_download where id = 1",
				(rs, i) -> new Status(feed.isEnabled(), downloading.get(), rs.getObject("data_to", LocalDate.class),
						rs.getObject("downloaded_at", LocalDateTime.class), rs.getString("problem")));
	}

	void download() {
		if (!downloading.compareAndSet(false, true)) {
			return;
		}
		try {
			logger.info("People Planner shifts: download started");
			LocalDate today = LocalDate.now();
			store(feed.download(today.minusWeeks(WEEKS_READ), today));
		} catch (Exception e) {
			logger.warn("People Planner shifts: download failed, keeping the last copy", e);
			String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
			jdbc.update("update pp_shift_download set tried_at = now(), problem = ? where id = 1",
					why.substring(0, Math.min(500, why.length())));
		} finally {
			downloading.set(false);
		}
	}

	/** Swaps in the new copy, all or nothing. */
	void store(PpShiftFeed.Result data) {
		if (data.updatedTo() == null) {
			throw new IllegalStateException("The People Planner file has no shifts in it");
		}
		LocalDate to = data.updatedTo().toLocalDate().with(TemporalAdjusters.previous(DayOfWeek.SUNDAY));
		LocalDate from = to.minusWeeks(WorkPatternFinder.WEEKS).plusDays(1);
		List<PpShift> shifts = data.shifts().stream().filter(s -> !s.date().isBefore(from) && !s.date().isAfter(to)).toList();
		if (shifts.stream().noneMatch(s -> s.date().isAfter(to.minusWeeks(1)))) {
			throw new IllegalStateException("The People Planner file has no shifts for the week to " + to);
		}
		tx.executeWithoutResult(t -> {
			jdbc.update("delete from pp_shift");
			jdbc.batchUpdate("insert into pp_shift (pp_employee_id, pp_location_id, shift_date, kind) values (?, ?, ?, ?)",
					shifts, 1000, (ps, s) -> {
						ps.setString(1, s.employeeId());
						ps.setInt(2, s.locationId());
						ps.setDate(3, Date.valueOf(s.date()));
						ps.setString(4, s.kind().name());
					});
			jdbc.update("update pp_shift_download set data_to = ?, downloaded_at = now(), tried_at = now(), problem = null where id = 1",
					Date.valueOf(to));
		});
		logger.info("People Planner shifts: {} stored, {} to {}", shifts.size(), from, to);
	}
}
