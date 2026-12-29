package com.midco.rota.service;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.midco.rota.model.Employee;
import com.midco.rota.model.Rota;
import com.midco.rota.model.Shift;
import com.midco.rota.model.ShiftAssignment;
import com.midco.rota.model.ShiftAssignmentFactory;
import com.midco.rota.repository.EmployeeAvailabilityRepository;
import com.midco.rota.repository.EmployeeRepository;
import com.midco.rota.repository.RotaRepository;
import com.midco.rota.util.AvailabilityCalendar;
import com.midco.rota.util.IdealShiftCount;

/**
 * Transactional DB boundary for live solver sessions (P2). Kept as its own bean
 * so {@code @Transactional} is honoured (a self-invoked transactional method on
 * {@link LiveSolverSessionService} would be bypassed by the proxy).
 */
@Service
public class LiveRotaPersistenceService {

	private static final Logger logger = LoggerFactory.getLogger(LiveRotaPersistenceService.class);

	private final RotaRepository rotaRepository;
	private final EmployeeRepository employeeRepository;
	private final EmployeeAvailabilityRepository employeeAvailabilityRepository;
	private final PriorShiftHistoryService priorShiftHistoryService;
	private final WorkPatternService workPatternService;

	public LiveRotaPersistenceService(RotaRepository rotaRepository, EmployeeRepository employeeRepository,
			EmployeeAvailabilityRepository employeeAvailabilityRepository,
			PriorShiftHistoryService priorShiftHistoryService, WorkPatternService workPatternService) {
		this.rotaRepository = rotaRepository;
		this.employeeRepository = employeeRepository;
		this.employeeAvailabilityRepository = employeeAvailabilityRepository;
		this.priorShiftHistoryService = priorShiftHistoryService;
		this.workPatternService = workPatternService;
	}

	/**
	 * Load a rota with the object graph the solver needs (assignments, their
	 * shift/template, and the employee value range) fully initialised, so the
	 * detached instance can be handed to a solver running off-transaction.
	 */
	@Transactional(readOnly = true)
	public Rota loadFullRota(Long rotaId) {
		Rota rota = rotaRepository.findById(rotaId)
				.orElseThrow(() -> new IllegalArgumentException("Rota not found: " + rotaId));

		// Force-initialise lazy graph before the transaction closes.
		rota.getEmployeeList().size();

		// Transient @ProblemFactCollectionProperty fields are only populated by the
		// Rota(employeeList, shiftAssignmentList) constructor; a JPA load uses the
		// no-arg constructor and leaves idealShiftCountList null, which OptaPlanner
		// rejects ("factCollectionProperty ... should never return null"). Rebuild
		// it exactly as the constructor does.
		if (rota.getIdealShiftCountList() == null) {
			int ideal = rota.getEmployeeList().isEmpty() ? 0
					: rota.getShiftAssignmentList().size() / rota.getEmployeeList().size();
			rota.setIdealShiftCountList(List.of(new IdealShiftCount(ideal)));
		}

		for (ShiftAssignment sa : rota.getShiftAssignmentList()) {
			if (sa.getShift() != null && sa.getShift().getShiftTemplate() != null) {
				sa.getShift().getShiftTemplate().getShiftType();
			}
			if (sa.getEmployee() != null) {
				sa.getEmployee().getId();
			}
			// @PlanningId (transient) is null after a JPA load — the no-arg
			// constructor never sets it. Anchor it to the stable DB id so
			// OptaPlanner has a valid planning id and live ProblemChanges can
			// target a slot by its DB id.
			if (sa.getPlanningId() == null && sa.getId() != null) {
				sa.setPlanningId(String.valueOf(sa.getId()));
			}
		}
		hydrateLeave(rota);
		// Link LONG_DAY → SLEEP_IN so the shadow-variable listener mirrors employees.
		ShiftAssignmentFactory.linkFollowerPairs(rota.getShiftAssignmentList());
		return rota;
	}

	/**
	 * Booked leave is transient on the employee, so a JPA load comes back without it and a live
	 * session would not enforce it (HARD). People Planner house history is deliberately not
	 * loaded: it is never an input to solving.
	 */
	private void hydrateLeave(Rota rota) {
		List<Employee> employees = rota.getEmployeeList();
		List<java.time.LocalDate> dates = rota.getShiftAssignmentList().stream().map(ShiftAssignment::getShift)
				.filter(Objects::nonNull).map(Shift::getShiftStart).filter(Objects::nonNull).toList();
		if (!employees.isEmpty() && !dates.isEmpty()) {
			java.time.LocalDate start = java.util.Collections.min(dates);
			java.time.LocalDate end = java.util.Collections.max(dates);
			Map<Integer, Set<java.time.LocalDate>> unavailable = AvailabilityCalendar.build(
					employeeAvailabilityRepository.findOverlapping(employees.stream().map(Employee::getId).toList(), start, end),
					start, end);
			for (Employee e : employees) {
				e.setUnavailableDates(unavailable.get(e.getId()));
			}
			// What each carer worked just before the rota, so the rules see across its start.
			priorShiftHistoryService.attach(employees, start);
			workPatternService.apply(employees, start, end);
		}
	}

	/**
	 * Persist the employee assignments from a live best solution back onto the
	 * managed rota rows, matching by ShiftAssignment id. Only changed slots are
	 * touched. Returns the number of assignments whose employee changed.
	 *
	 * <p>Mutates managed entities inside the transaction so JPA optimistic
	 * locking (@Version) and dirty-checking apply normally.
	 */
	@Transactional
	public int applySnapshot(Long rotaId, Rota best) {
		Rota managed = rotaRepository.findById(rotaId)
				.orElseThrow(() -> new IllegalArgumentException("Rota not found: " + rotaId));

		// Sync value-range membership (rota_employee join) with the live solution:
		// employees added/removed during the session. Assignment employees are
		// synced below; this keeps the join consistent so a later live reload sees
		// the right value range (and doesn't reference an out-of-range employee).
		Set<Integer> bestEmpIds = best.getEmployeeList().stream()
				.map(Employee::getId).filter(Objects::nonNull).collect(Collectors.toSet());
		int empAdded = 0;
		for (Integer eid : bestEmpIds) {
			boolean present = managed.getEmployeeList().stream().anyMatch(e -> eid.equals(e.getId()));
			if (!present) {
				Employee e = employeeRepository.findById(eid).orElse(null);
				if (e != null) {
					managed.getEmployeeList().add(e);
					empAdded++;
				}
			}
		}
		long empRemoved = managed.getEmployeeList().stream()
				.filter(e -> e.getId() != null && !bestEmpIds.contains(e.getId())).count();
		managed.getEmployeeList().removeIf(e -> e.getId() != null && !bestEmpIds.contains(e.getId()));

		Map<Long, ShiftAssignment> bestById = best.getShiftAssignmentList().stream()
				.filter(sa -> sa.getId() != null)
				.collect(Collectors.toMap(ShiftAssignment::getId, sa -> sa, (a, b) -> a));

		int changed = 0;
		for (ShiftAssignment m : managed.getShiftAssignmentList()) {
			ShiftAssignment b = bestById.get(m.getId());
			if (b == null) {
				continue;
			}
			Integer newEmpId = b.getEmployee() == null ? null : b.getEmployee().getId();
			Integer curEmpId = m.getEmployee() == null ? null : m.getEmployee().getId();
			if (!Objects.equals(newEmpId, curEmpId)) {
				Employee newEmp = newEmpId == null ? null : employeeRepository.findById(newEmpId).orElse(null);
				m.setEmployee(newEmp);
				changed++;
			}
		}
		logger.info("applySnapshot rota {}: {} assignment change(s), value-range +{}/-{} employee(s)",
				rotaId, changed, empAdded, empRemoved);
		return changed; // flushed on commit
	}
}
