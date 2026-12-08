package com.midco.rota.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.midco.rota.model.Employee;
import com.midco.rota.model.FollowerShiftAssignment;
import com.midco.rota.model.Shift;
import com.midco.rota.model.ShiftAssignment;
import com.midco.rota.model.ShiftAssignmentFactory;
import com.midco.rota.model.ShiftTemplate;
import com.midco.rota.model.WorkShiftAssignment;
import com.midco.rota.opt.RotaConstraintProvider;
import com.midco.rota.repository.ShiftAssignmentRepository;
import com.midco.rota.repository.ShiftTemplateRepository;

/**
 * The days just before a solve or a saved rota: what each carer worked at the end of the last
 * period, from the current rotas of every region, so the rules that look across days (6:1, days
 * off after a live-in week, minimum rest, nothing straight after a waking night) hold across the
 * period boundary. The shifts are read-only and never part of the rota: they are put on the
 * carer ({@link Employee#setPriorShifts}).
 */
@Service
public class PriorShiftHistoryService {

	private static final Logger logger = LoggerFactory.getLogger(PriorShiftHistoryService.class);

	private final ShiftAssignmentRepository shiftAssignmentRepository;
	private final ShiftTemplateRepository shiftTemplateRepository;

	public PriorShiftHistoryService(ShiftAssignmentRepository shiftAssignmentRepository,
			ShiftTemplateRepository shiftTemplateRepository) {
		this.shiftAssignmentRepository = shiftAssignmentRepository;
		this.shiftTemplateRepository = shiftTemplateRepository;
	}

	/**
	 * Put each carer's last {@link RotaConstraintProvider#historyDays()} days before
	 * {@code windowStart} on them. Carers with nothing get an empty list. A failed lookup is
	 * logged and leaves everyone empty: the solve goes on, just blind to the boundary as before.
	 *
	 * @return number of earlier shifts found
	 */
	public int attach(Collection<Employee> carers, LocalDate windowStart) {
		if (carers == null || carers.isEmpty() || windowStart == null) {
			return 0;
		}
		carers.forEach(e -> e.setPriorShifts(List.of()));
		Map<Integer, Employee> byId = new HashMap<>();
		for (Employee e : carers) {
			if (e != null && e.getId() != null) {
				byId.put(e.getId(), e);
			}
		}
		if (byId.isEmpty()) {
			return 0;
		}
		LocalDate from = windowStart.minusDays(RotaConstraintProvider.historyDays());
		LocalDate to = windowStart.minusDays(1);
		List<Object[]> rows;
		try {
			rows = shiftAssignmentRepository.findRecentWorkForCarers(byId.keySet(), windowStart, from, to);
		} catch (Exception ex) {
			logger.warn("Previous-period history lookup failed ({}..{}); rules won't see across the period start. Cause: {}",
					from, to, ex.toString());
			return 0;
		}
		Map<Integer, List<ShiftAssignment>> history = build(rows, byId);
		history.forEach((id, shifts) -> byId.get(id).setPriorShifts(shifts));
		int n = history.values().stream().mapToInt(List::size).sum();
		logger.info("Previous-period history: {} shift(s) for {} of {} carers, {}..{}", n, history.size(), byId.size(),
				from, to);
		return n;
	}

	/** Rows (employee id, template id, date, assignment type) into linked, read-only assignments per carer. */
	Map<Integer, List<ShiftAssignment>> build(List<Object[]> rows, Map<Integer, Employee> carers) {
		Set<Integer> templateIds = new HashSet<>();
		for (Object[] r : rows) {
			if (r[1] != null) {
				templateIds.add(((Number) r[1]).intValue());
			}
		}
		Map<Integer, ShiftTemplate> templates = new HashMap<>();
		if (!templateIds.isEmpty()) {
			shiftTemplateRepository.findAllById(templateIds).forEach(t -> templates.put(t.getId(), t));
		}
		Map<Integer, List<ShiftAssignment>> byCarer = new HashMap<>();
		for (Object[] r : rows) {
			Employee carer = r[0] == null ? null : carers.get(((Number) r[0]).intValue());
			ShiftTemplate t = r[1] == null ? null : templates.get(((Number) r[1]).intValue());
			LocalDate date = toDate(r[2]);
			if (carer == null || t == null || date == null || t.getStartTime() == null || t.getEndTime() == null) {
				continue;
			}
			Shift shift = new Shift(date, t, null);
			String type = r[3] == null ? null : r[3].toString();
			ShiftAssignment sa = "FOLLOWER".equalsIgnoreCase(type) ? new FollowerShiftAssignment(shift)
					: "WORK".equalsIgnoreCase(type) ? new WorkShiftAssignment(shift)
					: ShiftAssignmentFactory.create(shift);
			sa.setEmployee(carer);
			byCarer.computeIfAbsent(carer.getId(), k -> new ArrayList<>()).add(sa);
		}
		byCarer.values().forEach(ShiftAssignmentFactory::linkFollowerPairs);
		return byCarer;
	}

	private static LocalDate toDate(Object o) {
		if (o instanceof LocalDate d) {
			return d;
		}
		if (o instanceof java.sql.Date d) {
			return d.toLocalDate();
		}
		if (o instanceof java.util.Date d) {
			return new java.sql.Date(d.getTime()).toLocalDate();
		}
		return null;
	}
}
