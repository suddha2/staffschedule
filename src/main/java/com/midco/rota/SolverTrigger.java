package com.midco.rota;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import org.optaplanner.core.api.solver.SolverStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.midco.rota.model.DeferredSolveRequest;
import com.midco.rota.model.Employee;
import com.midco.rota.model.PinnedTemplateAssignment;
import com.midco.rota.model.Rota;
import com.midco.rota.model.Shift;
import com.midco.rota.model.ShiftAssignment;
import com.midco.rota.model.ShiftAssignmentFactory;
import com.midco.rota.model.ShiftTemplate;
import com.midco.rota.repository.DeferredSolveRequestRepository;
import com.midco.rota.repository.EmployeeAvailabilityRepository;
import com.midco.rota.repository.EmployeeRepository;
import com.midco.rota.repository.PinnedTemplateAssignmentRepository;
import com.midco.rota.repository.ShiftTemplateRepository;
import com.midco.rota.service.PeriodService;
import com.midco.rota.service.ContinuitySeedService;
import com.midco.rota.service.SolverConfigService;
import com.midco.rota.service.SolverService;
import com.midco.rota.util.AvailabilityCalendar;
import com.midco.rota.util.ShiftType;
import com.midco.rota.util.SolveWindow;

@Component

public class SolverTrigger {

	private static final Logger logger = LoggerFactory.getLogger(SolverTrigger.class);

	/** Added to a skipped-pin reason when only the carer's last rota (history) makes it break. */
	private static final String LAST_ROTA = ", counting the end of the previous rota";

	private final SolverService solverService;
	private final DeferredSolveRequestRepository deferredSolveRequestRepository;
	private final EmployeeRepository employeeRepository;
	private final ShiftTemplateRepository shiftTemplateRepository;
	private final PeriodService periodService;
	private final PinnedTemplateAssignmentRepository pinnedTemplateAssignmentRepository;
	private final SolverConfigService solverConfigService;
	private final EmployeeAvailabilityRepository employeeAvailabilityRepository;
	private final ContinuitySeedService continuitySeedService;
	private final com.midco.rota.service.PriorShiftHistoryService priorShiftHistoryService;
	private final com.midco.rota.service.WorkPatternService workPatternService;

	public SolverTrigger(SolverService solverService, DeferredSolveRequestRepository deferredSolveRequestRepository,
			EmployeeRepository employeeRepository, ShiftTemplateRepository shiftTemplateRepository,
			PeriodService periodService, PinnedTemplateAssignmentRepository pinnedTemplateAssignmentRepository,
			SolverConfigService solverConfigService,
			EmployeeAvailabilityRepository employeeAvailabilityRepository,
			ContinuitySeedService continuitySeedService,
			com.midco.rota.service.PriorShiftHistoryService priorShiftHistoryService,
			com.midco.rota.service.WorkPatternService workPatternService) {
		this.solverService = solverService;
		this.deferredSolveRequestRepository = deferredSolveRequestRepository;
		this.employeeRepository = employeeRepository;
		this.shiftTemplateRepository = shiftTemplateRepository;
		this.periodService = periodService;
		this.pinnedTemplateAssignmentRepository = pinnedTemplateAssignmentRepository;
		this.solverConfigService = solverConfigService;
		this.employeeAvailabilityRepository = employeeAvailabilityRepository;
		this.continuitySeedService = continuitySeedService;
		this.priorShiftHistoryService = priorShiftHistoryService;
		this.workPatternService = workPatternService;
	}

	// Serialises solve scheduling. Without it, two near-simultaneous enqueues
	// could both pass the getSolverStatus guard for the same (oldest) request
	// and call SolverManager.solve twice with the same problemId, which throws.
	private final java.util.concurrent.locks.ReentrantLock triggerLock = new java.util.concurrent.locks.ReentrantLock();

	/**
	 * Fallback / backlog drain. Runs every 2 minutes and picks up anything the
	 * immediate {@link #triggerSolverAsync()} kick missed — e.g. a request
	 * enqueued while another was still solving, an async failure, or requests
	 * left pending across a restart.
	 */
	@Scheduled(cron = "0 */2 * * * *") // Every 2 Mins
	public void triggerSolver() {
		processNextPendingRequest();
	}

	/**
	 * Immediate kick, invoked right after a request is enqueued so a solve
	 * starts without waiting for the ≤2-minute cron tick. Runs off the HTTP
	 * request thread via the shared security-aware async executor; the cron
	 * above remains the safety net.
	 */
	@org.springframework.scheduling.annotation.Async("applicationTaskExecutor")
	public void triggerSolverAsync() {
		processNextPendingRequest();
	}

	private void processNextPendingRequest() {
		// If a scheduling pass is already running, skip: the in-flight pass (or
		// the next cron tick) will handle whatever is still pending.
		if (!triggerLock.tryLock()) {
			logger.info("Solve scheduling already in progress; skipping this trigger");
			return;
		}
		try {
			deferredSolveRequestRepository.findFirstByCompletedFalse().ifPresentOrElse(deferredSolveRequest -> {
			if (solverService.getSolverStatus(deferredSolveRequest.getId()) != SolverStatus.NOT_SOLVING) {
				logger.info("Solving in progress for request {}", deferredSolveRequest.getId());
				return;
			}

			// Fail-fast: a region with zero employees crashes the Rota
			// constructor with ArithmeticException (/ by zero) and would
			// otherwise keep the request stuck on completed=false, so the
			// scheduler picks it up on every 2-minute tick and loops
			// forever. Close it with an explanatory summary instead.
			List<Employee> employees = employeeRepository.findByPreferredRegion(deferredSolveRequest.getRegion());
			if (employees.isEmpty()) {
				// scheduleSummary is structured (Map<String,Map<String,Integer>>) and
				// can't carry a free-text reason; we log the explanation instead and
				// rely on completed=true + a null summary to mark this as
				// "closed without producing a rota".
				logger.warn("Refusing to solve request {} ({}): no employees with preferred_region='{}'. " +
						"Marking the request as completed without producing a rota.",
						deferredSolveRequest.getId(),
						deferredSolveRequest.getRegion(),
						deferredSolveRequest.getRegion());
				deferredSolveRequest.setCompleted(true);
				deferredSolveRequest.setCompletedAt(LocalDateTime.now());
				deferredSolveRequestRepository.save(deferredSolveRequest);
				return;
			}

			Rota problem = loadData(deferredSolveRequest);
			problem.setPlanningId(deferredSolveRequest.getId());
			logger.info("triggerSolver=== ");
			solverService.solveAsync(problem, deferredSolveRequest.getId(), deferredSolveRequest);
		}, () -> {
				logger.info("No solver request available to process");
			});
		} finally {
			triggerLock.unlock();
		}
	}

	public Rota loadData(DeferredSolveRequest deferredSolveRequest) {
		logger.info(deferredSolveRequest.toString());
		// Query all employees
		List<Employee> employees = employeeRepository.findByPreferredRegion(deferredSolveRequest.getRegion());
		List<ShiftTemplate> shiftTemplates = shiftTemplateRepository.findAllByRegion(deferredSolveRequest.getRegion());
		List<ShiftAssignment> shiftAssignments = new ArrayList<>();

		// Ad-hoc ranges are expanded to whole weeks so the weekly constraints see
		// complete weeks. A Monday-aligned pay period snaps to itself, so normal
		// period solves are unchanged.
		SolveWindow window = SolveWindow.snapToWholeWeeks(
				deferredSolveRequest.getStartDate(), deferredSolveRequest.getEndDate());
		if (!window.isWholeWeeks() || !window.start().equals(deferredSolveRequest.getStartDate())
				|| !window.end().equals(deferredSolveRequest.getEndDate())) {
			logger.info("Solve window snapped to whole weeks: {}..{} -> {}..{}",
					deferredSolveRequest.getStartDate(), deferredSolveRequest.getEndDate(),
					window.start(), window.end());
		}

		shiftAssignments = this.generateShiftInstances(window.start(), window.end(), shiftTemplates);

		// Decide supervisor-only leads first, so template pinning can refuse to pin them
		// onto care shifts (a stray standing pin must not break the supervisor rule).
		markSupervisors(shiftAssignments, employees);
		// Leave before pinning, so a pin onto booked leave is skipped rather than locked in.
		// People Planner house history is NOT loaded: it is for tuning weights and checking
		// solutions, never an input to the solve. Where a carer works comes from their
		// services (preferred_service), which new staff get from day one.
		applyAvailability(employees, window);
		// What each carer worked just before the window (last rotas, every region), so 6:1, days off
		// after a live-in week, minimum rest and the waking-night rule hold across the period start.
		priorShiftHistoryService.attach(employees, window.start());
		// Days, houses and shift types each carer never, rarely or usually works. Before pinning, so
		// pins and carry-overs that break a NEVER line are skipped.
		workPatternService.apply(employees, window.start(), window.end());
		// Link LONG_DAY → SLEEP_IN so the shadow-variable listener mirrors employees. Pairing is
		// structural (house, date, type), so it's done first: pin checks look at the sleep-in too.
		ShiftAssignmentFactory.linkFollowerPairs(shiftAssignments);

		com.midco.rota.opt.SolveProfile profile =
				com.midco.rota.opt.SolveProfile.fromString(deferredSolveRequest.getProfile());

		// Weights and hard/soft severity come from constraint_setting and are read
		// per solve, so a rule can be retuned or demoted without a restart. The
		// numeric thresholds in SolverTuning are read when the constraint streams
		// are first built, so a change there needs a restart to take effect.
		// Built before pinning: pins and carry-overs are checked against the house cap.
		com.midco.rota.opt.RotaConstraintConfiguration configuration =
				solverConfigService.buildConstraintConfiguration(profile);
		int locationCap = locationCap(configuration);
		long restMins = hardMinRestMinutes(configuration);
		boolean weeklyCap = hardWeeklyCap(configuration);
		int liveInDaysOff = hardLiveInDaysOff(configuration);

		List<com.midco.rota.model.SkippedPin> skippedPins = applyTemplateBasedPinning(shiftAssignments, employees,
				locationCap, restMins, weeklyCap, liveInDaysOff);
		Rota problem = new Rota(employees, shiftAssignments);
		problem.setSkippedPins(skippedPins); // saved with the solved rota for planners to review
		problem.setConstraintConfiguration(configuration);

		// Continuity: seed each slot from who held it last published period, so the
		// solver carries the roster forward. Runs after the availability map so a
		// seed carer on leave is skipped, and after pinning so hard pins win. FRESH skips it:
		// no carry-over, so the rota is built from scratch around the standing pins.
		int seeded = 0;
		if (profile.carriesOver()) {
			seeded = continuitySeedService.seedFromPriorPeriod(shiftAssignments, employees,
					deferredSolveRequest.getRegion(), window.start(), window.end());
		} else {
			logger.info("Solve profile {}: no carry-over from the last period", profile);
		}

		// Variation (V047): a share of non-permanent carers' carry-overs changes hands each period.
		// Before the CONTINUITY lock, so the picked shifts are neither locked nor pulled back.
		int rotatePct = com.midco.rota.opt.SolverTuning.current().getRotateCarryOverPct();
		if (seeded > 0 && rotatePct > 0) {
			int rotated = ContinuitySeedService.releaseForRotation(shiftAssignments, rotatePct);
			seeded -= rotated;
			logger.info("Variation: {} carried-over shift(s) released to change hands ({}% of non-permanent carers' carry-overs)",
					rotated, rotatePct);
		}

		// CONTINUITY profile: lock the seeded prior-period assignments FOR THIS SOLVE so
		// the roster repeats instead of being re-optimised away (soft weights alone can't
		// hold it). The lock is transient (@Transient seedLocked) — it is never persisted,
		// so the saved rota carries no pins and stays fully editable. The solver only fills
		// the gaps and places the unseeded/new slots around the locked roster. SPREAD leaves
		// the seed as a warm start the solver is free to improve.
		if (profile == com.midco.rota.opt.SolveProfile.CONTINUITY && seeded > 0) {
			int locked = 0;
			for (ShiftAssignment sa : shiftAssignments) {
				if (sa.getSeededEmployeeId() != null && !sa.isPinned()) {
					sa.setSeedLocked(true);
					locked++;
				}
			}
			// The carried-forward roster can contain same-carer time overlaps in the new
			// period (e.g. a new/changed template). Two locked overlapping slots are
			// unfixable (hard-infeasible), so unlock the later one of each overlapping
			// pair — the solver then reassigns just those while the rest stays put.
			Map<Integer, List<ShiftAssignment>> lockedByEmp = new HashMap<>();
			for (ShiftAssignment sa : shiftAssignments) {
				if (sa.isSeedLocked() && sa.getEmployee() != null) {
					lockedByEmp.computeIfAbsent(sa.getEmployee().getId(), k -> new ArrayList<>()).add(sa);
				}
			}
			int unlocked = 0;
			for (List<ShiftAssignment> list : lockedByEmp.values()) {
				list.sort(java.util.Comparator.comparing(com.midco.rota.opt.ShiftOverlap::startOf,
						java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())));
				for (int i = 0; i < list.size(); i++) {
					if (!list.get(i).isSeedLocked()) {
						continue;
					}
					for (int j = i + 1; j < list.size(); j++) {
						if (list.get(j).isSeedLocked()
								&& (com.midco.rota.opt.ShiftOverlap.overlaps(list.get(i), list.get(j))
										|| com.midco.rota.opt.RotaConstraintProvider.restClash(list.get(i), list.get(j)))) {
							list.get(j).setSeedLocked(false); // free the later overlapping slot
							unlocked++;
						}
					}
				}
			}
			// Minimum rest: walk each carer's still-locked seeds in start order and unlock one that
			// sits too close after the previous kept one (it can't be moved, so it would stay broken).
			int unlockedRest = 0;
			for (List<ShiftAssignment> list : lockedByEmp.values()) {
				List<ShiftAssignment> keptLocked = new ArrayList<>();
				for (ShiftAssignment sa : list) {
					if (!sa.isSeedLocked()) {
						continue;
					}
					if (com.midco.rota.opt.RotaConstraintProvider.shortRestNextTo(keptLocked, sa, restMins)) {
						sa.setSeedLocked(false);
						unlockedRest++;
					} else {
						keptLocked.add(sa);
					}
				}
			}
			unlocked += unlockedRest;
			logger.info("CONTINUITY: locked {} seeded assignments for this solve ({} unlocked to resolve seed overlaps, {} of them for minimum rest; not persisted)",
					locked - unlocked, unlocked, unlockedRest);
		}

		// Lead shifts are not left to the solver: pin each one to the lead who holds the
		// required SHIFT_LEAD skill AND has that service in their preferred services.
		// Runs after continuity seeding so it overrides any seeded non-lead carer.
		pinLeadShifts(shiftAssignments, employees, restMins, weeklyCap);
		// Don't hand the solver a warm start that already breaks the supervisor rule:
		// continuity seeding puts leads back on last period's care slots.
		releaseSupervisorsFromCare(shiftAssignments);
		releaseSeedsClashingWithFixed(shiftAssignments, locationCap, restMins, weeklyCap, liveInDaysOff);
		// Pins and carry-overs go in one day at a time, so a live-in week only counts as one at its
		// 7th day (its sleep-ins then drop out of the weekly hours). Whatever is still over the
		// carer's max now that everything fixed is in is released, latest first (V049).
		if (weeklyCap) {
			releaseOverWeeklyMax(shiftAssignments, skippedPins);
		}

		// Seed each follower from a leader that already carries an employee before the solve
		// (a template pin, or a CONTINUITY seed-lock). FollowerEmployeeVariableListener only
		// mirrors on a leader-employee CHANGE during solving, so a follower paired to a fixed
		// (pinned/locked) leader would otherwise never be populated — the SLEEP_IN would be
		// neither scored (its hours/overlap invisible) nor filled in the saved rota. This sets
		// the initial shadow value; the listener keeps it in sync for leaders the solver moves.
		int followerSeeded = 0;
		for (ShiftAssignment sa : shiftAssignments) {
			if (sa instanceof com.midco.rota.model.WorkShiftAssignment work) {
				com.midco.rota.model.FollowerShiftAssignment follower = work.getPairedFollower();
				if (follower != null && work.getEmployee() != null && follower.getEmployee() == null) {
					follower.setEmployee(work.getEmployee());
					followerSeeded++;
				}
			}
		}
		if (followerSeeded > 0) {
			logger.info("Seeded {} follower assignments (e.g. SLEEP_IN) from their pinned/locked leader", followerSeeded);
		}

		return problem;
	}

	/**
	 * Build each employee's unavailable-date map from booked leave / unavailability over the
	 * solve window, so the "Employee unavailable (leave)" hard constraint is an O(1) lookup.
	 * Source: daily People Planner sync (PP_API) plus manual entry.
	 */
	private void applyAvailability(List<Employee> employees, SolveWindow window) {
		if (employees.isEmpty()) {
			return;
		}
		List<Integer> empIds = employees.stream().map(Employee::getId).toList();
		Map<Integer, java.util.Set<java.time.LocalDate>> unavailable = AvailabilityCalendar.build(
				employeeAvailabilityRepository.findOverlapping(empIds, window.start(), window.end()),
				window.start(), window.end());
		for (Employee e : employees) {
			e.setUnavailableDates(unavailable.get(e.getId()));
		}
	}

	private static final String LEAD_SKILL = "SHIFT_LEAD";

	/**
	 * Supervisor-only scope for this solve: active {@value #LEAD_SKILL} holders whose preferred
	 * services include a service that has lead shifts in this batch. They take lead shifts
	 * only (enforced by "Shift lead on care shift", and template pinning won't pin them onto
	 * care shifts). Leads whose services have no lead shifts here keep working care as normal.
	 */
	private void markSupervisors(List<ShiftAssignment> assignments, List<Employee> employees) {
		employees.forEach(e -> e.setSupervisor(false));
		Set<String> leadShiftLocations = new HashSet<>();
		for (ShiftAssignment sa : assignments) {
			if (requiresSkill(sa, LEAD_SKILL)) {
				leadShiftLocations.add(sa.getShift().getShiftTemplate().getLocation());
			}
		}
		if (leadShiftLocations.isEmpty()) {
			return;
		}
		int supervisors = 0;
		for (Employee e : employees) {
			if (e.isActive() && hasSkill(e, LEAD_SKILL)
					&& leadShiftLocations.stream().anyMatch(loc -> e.getServiceWeightage(loc) > 0)) {
				e.setSupervisor(true);
				supervisors++;
			}
		}
		logger.info("Supervisor-only leads (no care shifts this solve): {}", supervisors);
	}

	/**
	 * Pre-solve: pin every lead shift (a template requiring {@value #LEAD_SKILL}) to a
	 * lead who holds that skill AND lists the shift's service in their preferred
	 * services. Highest service weight wins; leads on leave that day, or already holding
	 * a hard-pinned / lead shift that overlaps, are skipped. Uses the transient seed-lock
	 * (honoured by the pinning filter, never persisted) so the saved rota stays editable.
	 * Any seeded, non-hard-pinned shift of the chosen lead that overlaps is released back
	 * to the solver. Slots with no eligible lead are left for the solver (the HARD
	 * "Missing required skill" rule then keeps non-leads off them).
	 */
	private void pinLeadShifts(List<ShiftAssignment> assignments, List<Employee> employees, long restMins,
			boolean weeklyCap) {
		List<Employee> leads = employees.stream()
				.filter(Employee::isActive)
				.filter(e -> hasSkill(e, LEAD_SKILL))
				.toList();
		if (leads.isEmpty()) {
			return;
		}

		Map<Integer, List<ShiftAssignment>> byEmp = new HashMap<>();
		for (ShiftAssignment sa : assignments) {
			if (sa.getEmployee() != null) {
				byEmp.computeIfAbsent(sa.getEmployee().getId(), k -> new ArrayList<>()).add(sa);
			}
		}

		List<ShiftAssignment> leadSlots = assignments.stream()
				.filter(sa -> sa instanceof com.midco.rota.model.WorkShiftAssignment)
				.filter(sa -> sa.getShift() != null && sa.getShift().getShiftTemplate() != null
						&& sa.getShift().getShiftStart() != null)
				.filter(sa -> !isHardPinned(sa))
				.filter(sa -> requiresSkill(sa, LEAD_SKILL))
				.sorted(java.util.Comparator
						.comparing((ShiftAssignment sa) -> sa.getShift().getShiftStart())
						.thenComparing(sa -> sa.getShift().getShiftTemplate().getLocation()))
				.toList();

		int pinned = 0, noLead = 0;
		for (ShiftAssignment slot : leadSlots) {
			String location = slot.getShift().getShiftTemplate().getLocation();
			LocalDate date = slot.getShift().getShiftStart();

			Employee best = null;
			int bestWeight = 0;
			for (Employee lead : leads) {
				int weight = lead.getServiceWeightage(location);
				if (weight <= bestWeight) {
					continue; // not matched to this service, or a better-weighted lead already found
				}
				if (lead.isUnavailableOn(date)) {
					continue;
				}
				if (com.midco.rota.opt.RotaConstraintProvider.restrictionBroken(lead, slot) != null) {
					continue; // restrictions are HARD: a locked lead slot must not break one
				}
				List<ShiftAssignment> leadFixed = byEmp.getOrDefault(lead.getId(), List.of()).stream()
						.filter(o -> o != slot && (isHardPinned(o) || isLeadLock(o))).toList();
				List<ShiftAssignment> leadNear = com.midco.rota.opt.RotaConstraintProvider.withPrior(lead, leadFixed); // + last rota
				boolean clash = leadNear.stream()
						.anyMatch(o -> com.midco.rota.opt.ShiftOverlap.overlaps(o, slot)
								|| com.midco.rota.opt.RotaConstraintProvider.restClash(o, slot))
						|| com.midco.rota.opt.RotaConstraintProvider.shortRestNextTo(leadNear, slot, restMins);
				if (clash) {
					continue;
				}
				if (weeklyCap && com.midco.rota.opt.RotaConstraintProvider.overWeeklyMax(lead,
						withFollowers(leadFixed), withFollowers(List.of(slot)))) {
					continue; // would take the lead over their max hours that week
				}
				best = lead;
				bestWeight = weight;
			}
			if (best == null) {
				noLead++;
				continue;
			}

			// Detach the slot from whoever was seeded on it.
			Employee previous = slot.getEmployee();
			if (previous != null) {
				List<ShiftAssignment> prevList = byEmp.get(previous.getId());
				if (prevList != null) {
					prevList.remove(slot);
				}
			}
			// Release the lead's other seeded (not hard-pinned) shifts that overlap this one.
			List<ShiftAssignment> leadList = byEmp.computeIfAbsent(best.getId(), k -> new ArrayList<>());
			for (ShiftAssignment other : new ArrayList<>(leadList)) {
				if (other != slot && !isHardPinned(other) && !isLeadLock(other)
						&& (com.midco.rota.opt.ShiftOverlap.overlaps(other, slot)
								|| com.midco.rota.opt.RotaConstraintProvider.restClash(other, slot)
								|| com.midco.rota.opt.RotaConstraintProvider.shortRestPair(other, slot, restMins))) {
					other.setSeedLocked(false);
					other.setEmployee(null);
					leadList.remove(other);
				}
			}

			slot.setEmployee(best);
			slot.setSeedLocked(true);
			leadList.add(slot);
			pinned++;
		}
		logger.info("Lead shifts: pinned {} of {} to service-matched SHIFT_LEAD staff ({} with no eligible lead, left to the solver)",
				pinned, leadSlots.size(), noLead);
	}

	/**
	 * Clear supervisor leads off every non-lead slot they were seeded onto (continuity warm
	 * start), unless it's a hard template pin. Leaves the slot for the solver; the HARD
	 * "Shift lead on care shift" rule keeps them from being put back. Followers whose leader
	 * is released are cleared too, so the follower seed doesn't mirror a stale supervisor.
	 */
	private void releaseSupervisorsFromCare(List<ShiftAssignment> assignments) {
		int released = 0;
		for (ShiftAssignment sa : assignments) {
			Employee e = sa.getEmployee();
			if (e == null || !e.isSupervisor() || requiresSkill(sa, LEAD_SKILL) || isHardPinned(sa)) {
				continue;
			}
			sa.setSeedLocked(false);
			sa.setEmployee(null);
			released++;
		}
		if (released > 0) {
			logger.info("Released {} seeded care shift(s) from supervisor leads before solving", released);
		}
	}

	/**
	 * Continuity seeds are a warm start laid down without looking at pins, so a carer can be
	 * seeded onto a slot that overlaps their pinned shift (or a sleep-in mirroring a seeded long
	 * day can overlap it). The solver rarely untangles these within the time limit (and can't
	 * at all when CONTINUITY has seed-locked them), so release them up front: per carer, keep
	 * the fixed shifts (template pins, lead locks, and their followers),
	 * then keep seeds in start order unless they — or their follower — overlap something kept.
	 */
	private void releaseSeedsClashingWithFixed(List<ShiftAssignment> assignments, int locationCap, long restMins,
			boolean weeklyCap, int daysOffAfterLiveIn) {
		Map<Integer, List<ShiftAssignment>> byEmp = new HashMap<>();
		for (ShiftAssignment sa : assignments) {
			if (sa instanceof com.midco.rota.model.WorkShiftAssignment && sa.getEmployee() != null) {
				byEmp.computeIfAbsent(sa.getEmployee().getId(), k -> new ArrayList<>()).add(sa);
			}
		}
		int released = 0;
		int releasedSixOne = 0;
		int releasedLocations = 0;
		int releasedHours = 0;
		for (List<ShiftAssignment> list : byEmp.values()) {
			List<ShiftAssignment> kept = new ArrayList<>();
			List<ShiftAssignment> seeds = new ArrayList<>();
			// Live-in weeks this carer is pinned or carried over for (V049), for the hours check.
			Set<LocalDate> plannedLiveIn = com.midco.rota.opt.RotaConstraintProvider.plannedLiveInWeekDates(list);
			for (ShiftAssignment sa : list) {
				// Only template pins and lead locks are fixed; a CONTINUITY seed-lock is still a
				// seed and must give way, or a locked seed + a pin is an unfixable overlap.
				if (isHardPinned(sa) || isLeadLock(sa)) {
					kept.add(sa);
					addFollower(kept, sa);
				} else {
					seeds.add(sa);
				}
			}
			seeds.sort(java.util.Comparator.comparing(com.midco.rota.opt.ShiftOverlap::startOf,
					java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())));
			for (ShiftAssignment seed : seeds) {
				List<ShiftAssignment> candidate = new ArrayList<>();
				candidate.add(seed);
				addFollower(candidate, seed);
				// Kept shifts plus the carer's last shifts of the previous rota (history).
				List<ShiftAssignment> near = com.midco.rota.opt.RotaConstraintProvider.withPrior(seed.getEmployee(), kept);
				boolean clash = candidate.stream().anyMatch(c -> near.stream()
						.anyMatch(k -> com.midco.rota.opt.ShiftOverlap.overlaps(k, c)
								|| com.midco.rota.opt.RotaConstraintProvider.restClash(k, c)))
						|| com.midco.rota.opt.RotaConstraintProvider.shortRestNextTo(near, seed, restMins);
				// Compliance 6:1: a carried-over shift must not give the carer a 7th day in a row on
				// top of their pins and earlier carry-overs. Under CONTINUITY it would be locked and
				// unfixable; under SPREAD the solver would spend the solve undoing it.
				// A full live-in week is allowed, followed by its days off (V049).
				boolean sixOne = false;
				if (!clash && seed.getShift() != null && seed.getShift().getShiftStart() != null
						&& com.midco.rota.opt.RotaConstraintProvider.sixOneApplies(seed.getEmployee())) {
					List<ShiftAssignment> proposed = new ArrayList<>(kept);
					proposed.addAll(candidate);
					sixOne = com.midco.rota.opt.RotaConstraintProvider.sixOneBreaches(seed.getEmployee(), proposed) > 0
							|| com.midco.rota.opt.RotaConstraintProvider.liveInRestBreaches(seed.getEmployee(), proposed, daysOffAfterLiveIn) > 0;
				}
				// House cap: a carry-over must not take the carer to one house more than allowed.
				boolean tooManyHouses = !clash && !sixOne && wouldExceedLocationCap(kept, seed, locationCap);
				// Weekly max hours (sleep-ins count): a carry-over must not take the carer over.
				boolean overHours = !clash && !sixOne && !tooManyHouses && weeklyCap
						&& com.midco.rota.opt.RotaConstraintProvider.overWeeklyMax(seed.getEmployee(), kept, candidate,
								plannedLiveIn);
				if (clash || sixOne || tooManyHouses || overHours) {
					seed.setSeedLocked(false);
					seed.setEmployee(null);
					candidate.stream().skip(1).forEach(f -> f.setEmployee(null)); // its follower, if any
					if (clash) {
						released++;
					} else if (sixOne) {
						releasedSixOne++;
					} else if (tooManyHouses) {
						releasedLocations++;
					} else {
						releasedHours++;
					}
				} else {
					kept.addAll(candidate);
				}
			}
		}
		if (released > 0) {
			logger.info("Released {} seeded shift(s) that overlapped a pinned/locked or earlier seeded shift", released);
		}
		if (releasedSixOne > 0) {
			logger.info("Released {} seeded shift(s) that would have been a 7th consecutive day (6:1)", releasedSixOne);
		}
		if (releasedLocations > 0) {
			logger.info("Released {} seeded shift(s) that would have taken the carer past {} houses this period",
					releasedLocations, locationCap);
		}
		if (releasedHours > 0) {
			logger.info("Released {} seeded shift(s) that would have taken the carer over their weekly max hours",
					releasedHours);
		}
	}

	/**
	 * Houses allowed per carer this solve when "Max locations per period" is on (solver_tuning
	 * maxLocationsPerPeriod), else 0 = no cap.
	 */
	/**
	 * Minimum rest in minutes that pins, carry-overs and lead locks must respect: only when
	 * "Minimum rest between shifts" is on and HARD (a soft rule the solver may pay), else 0.
	 */
	private static long hardMinRestMinutes(com.midco.rota.opt.RotaConstraintConfiguration configuration) {
		org.optaplanner.core.api.score.buildin.hardsoftlong.HardSoftLongScore weight = configuration.getMinRestBetweenShifts();
		if (weight == null || weight.hardScore() == 0) {
			return 0;
		}
		return com.midco.rota.opt.RotaConstraintProvider.minRestMinutes();
	}

	/**
	 * True when "Max weekly hours exceeded" is on and HARD: pins, carry-overs and lead locks must
	 * then keep each carer within their max hours a week (sleep-ins count). As a soft rule the
	 * solver may pay it, so the pre-solve checks stand down.
	 */
	private static boolean hardWeeklyCap(com.midco.rota.opt.RotaConstraintConfiguration configuration) {
		org.optaplanner.core.api.score.buildin.hardsoftlong.HardSoftLongScore weight = configuration.getMaxWeeklyHoursExceeded();
		return weight != null && weight.hardScore() != 0;
	}

	/**
	 * Days off needed after a full live-in week, for pins and carry-overs: solver_tuning
	 * daysOffAfterLiveIn when "Days off after a live-in week" is on and HARD, else 0 (V049).
	 */
	private static int hardLiveInDaysOff(com.midco.rota.opt.RotaConstraintConfiguration configuration) {
		org.optaplanner.core.api.score.buildin.hardsoftlong.HardSoftLongScore weight = configuration.getDaysOffAfterLiveInWeek();
		if (weight == null || weight.hardScore() == 0) {
			return 0;
		}
		return com.midco.rota.opt.SolverTuning.current().getDaysOffAfterLiveIn();
	}

	/**
	 * Last pre-solve step for "Max weekly hours exceeded" (HARD): per carer, while a week is over
	 * their max as the solver scores it, free the latest pre-set shift in that week (a carry-over
	 * before a pin; lead locks stay) and its sleep-in. Pins freed here are listed as skipped.
	 * Catches a live-in week whose pins didn't all go in, so its sleep-ins count after all.
	 */
	private static void releaseOverWeeklyMax(List<ShiftAssignment> assignments,
			List<com.midco.rota.model.SkippedPin> skippedPins) {
		Map<Integer, List<ShiftAssignment>> byEmp = new HashMap<>();
		for (ShiftAssignment sa : assignments) {
			if (sa instanceof com.midco.rota.model.WorkShiftAssignment && sa.getEmployee() != null) {
				byEmp.computeIfAbsent(sa.getEmployee().getId(), k -> new ArrayList<>()).add(sa);
			}
		}
		int released = 0;
		for (List<ShiftAssignment> list : byEmp.values()) {
			Employee emp = list.get(0).getEmployee();
			while (true) {
				List<java.time.LocalDate> overWeeks = com.midco.rota.opt.RotaConstraintProvider.weeksOverMax(emp,
						withFollowers(list));
				if (overWeeks.isEmpty()) {
					break;
				}
				ShiftAssignment victim = list.stream()
						.filter(sa -> !isLeadLock(sa) && sa.getShift() != null && sa.getShift().getShiftStart() != null
								&& overWeeks.contains(sa.getShift().getShiftStart().with(java.time.DayOfWeek.MONDAY)))
						.max(java.util.Comparator.comparing((ShiftAssignment sa) -> !sa.isPinned())
								.thenComparing(sa -> sa.getShift().getShiftStart()))
						.orElse(null);
				if (victim == null) {
					break; // only lead locks left in that week
				}
				if (victim.isPinned()) {
					var t = victim.getShift().getShiftTemplate();
					skippedPins.add(new com.midco.rota.model.SkippedPin(victim.getShift().getShiftStart(), t.getLocation(),
							t.getShiftTypeCode(), t.getId() == null ? null : t.getId().longValue(), null,
							emp.getId() == null ? null : emp.getId().longValue(), emp.getName(),
							"Would take the carer over their max " + emp.getMaxHrs().stripTrailingZeros().toPlainString()
									+ " hours that week (sleep-ins count unless it is a full live-in week)"));
				}
				victim.setPinned(false);
				victim.setSeedLocked(false);
				victim.setEmployee(null);
				if (victim instanceof com.midco.rota.model.WorkShiftAssignment w && w.getPairedFollower() != null) {
					w.getPairedFollower().setEmployee(null);
				}
				list.remove(victim);
				released++;
			}
		}
		if (released > 0) {
			logger.info("Released {} pinned/carried-over shift(s) still over the carer's weekly max hours", released);
		}
	}

	/** The shifts plus each one's paired sleep-in, if it has one. */
	private static List<ShiftAssignment> withFollowers(java.util.Collection<ShiftAssignment> shifts) {
		List<ShiftAssignment> out = new ArrayList<>();
		for (ShiftAssignment sa : shifts) {
			out.add(sa);
			addFollower(out, sa);
		}
		return out;
	}

	private static int locationCap(com.midco.rota.opt.RotaConstraintConfiguration configuration) {
		org.optaplanner.core.api.score.buildin.hardsoftlong.HardSoftLongScore weight = configuration.getMaxLocationsPerPeriod();
		if (weight == null || weight.equals(org.optaplanner.core.api.score.buildin.hardsoftlong.HardSoftLongScore.ZERO)) {
			return 0;
		}
		return com.midco.rota.opt.SolverTuning.current().getMaxLocationsPerPeriod();
	}

	/**
	 * The {@code cap} houses to keep pins at for a carer pinned at more: highest service weight
	 * (preferred_service) first, then most pins, then name (so the choice is stable run to run).
	 * Keys are {@link com.midco.rota.opt.RotaConstraintProvider#locationKey} (upper case).
	 */
	public static Set<String> highestWeightHouses(Employee emp, Map<String, Integer> pinsByHouse, int cap) {
		Map<String, Integer> weightByKey = new HashMap<>();
		emp.getPreferredServiceWeightsMap().forEach((loc, w) -> weightByKey.merge(loc.trim().toUpperCase(), w, Math::max));
		return pinsByHouse.keySet().stream()
				.sorted(java.util.Comparator.comparingInt((String h) -> weightByKey.getOrDefault(h, 0)).reversed()
						.thenComparing(h -> pinsByHouse.get(h), java.util.Comparator.reverseOrder())
						.thenComparing(java.util.Comparator.naturalOrder()))
				.limit(cap)
				.collect(java.util.stream.Collectors.toSet());
	}

	/** True when {@code next} is at a house the carer doesn't already have in {@code held} and they're at the cap. */
	public static boolean wouldExceedLocationCap(List<ShiftAssignment> held, ShiftAssignment next, int locationCap) {
		if (locationCap <= 0 || !com.midco.rota.opt.RotaConstraintProvider.countsTowardLocationRules(next)) {
			return false;
		}
		Set<String> houses = new HashSet<>();
		for (ShiftAssignment sa : held) {
			if (sa.getShift() != null && sa.getShift().getShiftTemplate() != null
					&& com.midco.rota.opt.RotaConstraintProvider.countsTowardLocationRules(sa)) {
				houses.add(com.midco.rota.opt.RotaConstraintProvider.locationKey(sa));
			}
		}
		return !houses.contains(com.midco.rota.opt.RotaConstraintProvider.locationKey(next)) && houses.size() >= locationCap;
	}

	private static void addFollower(List<ShiftAssignment> into, ShiftAssignment sa) {
		if (sa instanceof com.midco.rota.model.WorkShiftAssignment work && work.getPairedFollower() != null) {
			into.add(work.getPairedFollower());
		}
	}

	/** A persisted template pin (as opposed to the transient seed-lock). */
	private static boolean isHardPinned(ShiftAssignment sa) {
		return sa.isSolverPinned() && !sa.isSeedLocked();
	}

	/** A seed-locked lead shift placed by {@link #pinLeadShifts}. */
	private static boolean isLeadLock(ShiftAssignment sa) {
		return sa.isSeedLocked() && requiresSkill(sa, LEAD_SKILL);
	}

	private static boolean hasSkill(Employee e, String skill) {
		List<String> skills = e.getSkills();
		if (skills == null) {
			return false;
		}
		for (String s : skills) {
			if (s != null && s.trim().equalsIgnoreCase(skill)) {
				return true;
			}
		}
		return false;
	}

	private static boolean requiresSkill(ShiftAssignment sa, String skill) {
		if (sa.getShift() == null || sa.getShift().getShiftTemplate() == null) {
			return false;
		}
		List<String> required = sa.getShift().getShiftTemplate().getRequiredSkills();
		if (required == null) {
			return false;
		}
		for (String r : required) {
			if (r != null && r.trim().equalsIgnoreCase(skill)) {
				return true;
			}
		}
		return false;
	}

	private List<ShiftAssignment> generateShiftInstances(LocalDate startDate, LocalDate endDate,
			List<ShiftTemplate> templates) {

		List<ShiftAssignment> assignments = new ArrayList<>();
		List<Shift> instances = new ArrayList<>();

		// Create shift instance for the date range
		AtomicLong id = new AtomicLong(1L);
		for (ShiftTemplate template : templates) {
			LocalDate current = startDate;
			while (!current.isAfter(endDate)) {
				if (current.getDayOfWeek().equals(template.getDayOfWeek())) {
					instances.add(new Shift(current, template, periodService.getAbsoluteWeekNumber(current)));

				}
				current = current.plusDays(1);

			}
		}

		// One assignment per head (emp_count, e.g. 2:1 support). Sleep-ins with no long day
		// left to mirror become standalone shifts with their own carer.
		assignments.addAll(ShiftAssignmentFactory.createAll(instances));
		return assignments;

	}

	/**
	 * Apply pins from pinned_template_assignment table.
	 *
	 * <p>Pins are looked up by {@code (shift_template_id, week_of_period)} — see
	 * PinnedTemplateAssignment for why this is week-specific rather than flat.
	 * The period anchor (week 1's Monday) is the earliest shift date in the
	 * batch being solved; week numbers are derived per shift by integer division
	 * of (days since periodStart) by 7.
	 */
	private List<com.midco.rota.model.SkippedPin> applyTemplateBasedPinning(List<ShiftAssignment> shiftAssignments,
			List<Employee> employees, int locationCap, long restMins, boolean weeklyCap, int daysOffAfterLiveIn) {
		List<com.midco.rota.model.SkippedPin> skipped = new ArrayList<>();
		int skippedShortRest = 0;
		int skippedLocations = 0;
		int pinnedCount = 0;
		int skippedInactive = 0;
		int skippedConflict = 0;
		int skippedSupervisor = 0;
		int skippedIneligible = 0;
		int skippedOnLeave = 0;
		int skippedRest = 0;
		int skippedSixOne = 0;
		int skippedOverlap = 0;
		int skippedHours = 0;

		logger.info("Starting template-based pinning for {} assignments", shiftAssignments.size());

		// Determine the period anchor for this solve batch. Periods are
		// Mon-aligned 28-day blocks in this dataset, so the earliest shift date
		// is week 1's Monday.
		LocalDate periodStart = shiftAssignments.stream()
				.map(ShiftAssignment::getShift)
				.filter(Objects::nonNull)
				.map(Shift::getShiftStart)
				.filter(Objects::nonNull)
				.min(LocalDate::compareTo)
				.orElse(null);

		if (periodStart == null) {
			logger.warn("No dated shifts in batch - skipping template-based pinning");
			return skipped;
		}
		logger.info("Period anchor for pinning: {} (week 1 Monday)", periodStart);

		// Load all pins
		List<PinnedTemplateAssignment> allPins = pinnedTemplateAssignmentRepository.findAll();
		logger.info("Loaded {} pinned template assignments across ALL regions; only those matching this batch's "
				+ "templates are applied (see 'Successfully pinned' below)", allPins.size());

		// Build employee lookup map
		Map<Integer, Employee> employeeMap = new HashMap<>();
		for (Employee emp : employees) {
			employeeMap.put(emp.getId(), emp);
		}

		// Group pins by (templateId, weekOfPeriod) for direct lookup. Pins
		// missing weekOfPeriod (legacy rows before the migration) default to
		// week 1, which is a safe fallback that preserves the old "apply on
		// every occurrence" intent only for the week 1 occurrence — admins
		// will need to resave each period once to populate proper week pins.
		Map<String, List<PinnedTemplateAssignment>> pinsByTemplateAndWeek = new HashMap<>();
		for (PinnedTemplateAssignment pin : allPins) {
			Short week = pin.getWeekOfPeriod() != null ? pin.getWeekOfPeriod() : (short) 1;
			String key = pin.getShiftTemplateId() + ":" + week;
			pinsByTemplateAndWeek.computeIfAbsent(key, k -> new ArrayList<>()).add(pin);
		}

		// House cap: a carer pinned at more houses than allowed keeps the pins at their highest-
		// weight services, not whichever houses happen to come first by date.
		Map<Integer, Set<String>> housesToKeep = new HashMap<>();
		if (locationCap > 0) {
			Map<Integer, Map<String, Integer>> pinsByHouse = new HashMap<>();
			for (ShiftAssignment sa : shiftAssignments) {
				Shift s = sa.getShift();
				if (s == null || s.getShiftTemplate() == null || s.getShiftStart() == null
						|| !com.midco.rota.opt.RotaConstraintProvider.countsTowardLocationRules(sa)) {
					continue;
				}
				List<PinnedTemplateAssignment> pins = pinsByTemplateAndWeek
						.get(s.getShiftTemplate().getId().longValue() + ":" + weekOfPeriod(periodStart, s.getShiftStart()));
				if (pins == null) {
					continue;
				}
				for (PinnedTemplateAssignment pin : pins) {
					pinsByHouse.computeIfAbsent(pin.getEmployeeId().intValue(), k -> new HashMap<>())
							.merge(com.midco.rota.opt.RotaConstraintProvider.locationKey(sa), 1, Integer::sum);
				}
			}
			pinsByHouse.forEach((empId, houses) -> {
				Employee emp = employeeMap.get(empId);
				if (emp != null && houses.size() > locationCap) {
					housesToKeep.put(empId, highestWeightHouses(emp, houses, locationCap));
				}
			});
		}

		// Live-in weeks the pins set up (V049): from the first day of such a week its sleep-ins are
		// left out of the weekly max hours check (Check 6), as they will be once the week is in.
		Map<Integer, List<ShiftAssignment>> pinnedLeaders = new HashMap<>();
		for (ShiftAssignment sa : shiftAssignments) {
			if (sa instanceof com.midco.rota.model.WorkShiftAssignment w && w.getPairedFollower() != null
					&& sa.getShift() != null && sa.getShift().getShiftTemplate() != null && sa.getShift().getShiftStart() != null) {
				List<PinnedTemplateAssignment> pins = pinsByTemplateAndWeek.get(sa.getShift().getShiftTemplate().getId().longValue()
						+ ":" + weekOfPeriod(periodStart, sa.getShift().getShiftStart()));
				if (pins != null) {
					for (PinnedTemplateAssignment pin : pins) {
						pinnedLeaders.computeIfAbsent(pin.getEmployeeId().intValue(), k -> new ArrayList<>()).add(sa);
					}
				}
			}
		}
		Map<Integer, Set<LocalDate>> plannedLiveIn = new HashMap<>();
		pinnedLeaders.forEach((id, leaders) -> plannedLiveIn.put(id,
				com.midco.rota.opt.RotaConstraintProvider.plannedLiveInWeekDates(leaders)));

		// Track assignments per employee per day (for conflict detection)
		Map<String, Set<String>> employeeDayAssignments = new HashMap<>(); // shift-type codes
		Map<Integer, List<ShiftAssignment>> pinnedByEmployee = new HashMap<>();

		// The long days of a pinned live-in week go first: the carer's other pins next to the week
		// (a weekend at another house just before it, a shift in the days off after it) are the
		// ones left for the solver, not the end of the live-in week.
		Set<ShiftAssignment> liveInWeekPins = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		pinnedLeaders.forEach((id, leaders) -> {
			Set<LocalDate> week = plannedLiveIn.getOrDefault(id, Set.of());
			for (ShiftAssignment sa : leaders) {
				if (week.contains(sa.getShift().getShiftStart())) {
					liveInWeekPins.add(sa);
				}
			}
		});

		// Then in date order, so when a run of pins would break 6:1 it is the 7th
		// consecutive day that gets left for the solver, not an arbitrary earlier one.
		List<ShiftAssignment> inDateOrder = new ArrayList<>(shiftAssignments);
		inDateOrder.sort(java.util.Comparator.comparing((ShiftAssignment sa) -> !liveInWeekPins.contains(sa))
				.thenComparing(sa -> sa.getShift() == null || sa.getShift().getShiftStart() == null ? java.time.LocalDate.MIN
						: sa.getShift().getShiftStart()));
		for (ShiftAssignment assignment : inDateOrder) {
			Shift shift = assignment.getShift();
			if (shift == null || shift.getShiftTemplate() == null || shift.getShiftStart() == null) {
				continue;
			}
			Long templateId = shift.getShiftTemplate().getId().longValue();
			Short shiftWeek = weekOfPeriod(periodStart, shift.getShiftStart());
			String lookupKey = templateId + ":" + shiftWeek;

			// Check if this template/week combination has any pins
			List<PinnedTemplateAssignment> pinsForTemplate = pinsByTemplateAndWeek.get(lookupKey);
			if (pinsForTemplate == null || pinsForTemplate.isEmpty()) {
				continue; // No pins for this (template, week)
			}

			// Try each pinned employee for this template/week
			boolean assigned = false;
			for (PinnedTemplateAssignment pin : pinsForTemplate) {
				Integer empId = pin.getEmployeeId().intValue();
				Employee employee = employeeMap.get(empId);

				// Check 1: Employee exists and is active
				if (employee == null || !employee.isActive()) {
					skippedInactive++;
					skipped.add(skippedPin(shift, pin, employee, employee == null ? "Carer has left or isn't in this region's pool" : "Carer has left (inactive)"));
					continue;
				}

				// Check 1b: a supervisor lead is never pinned onto a care shift (lead shifts only).
				if (employee.isSupervisor() && !requiresSkill(assignment, LEAD_SKILL)) {
					skippedSupervisor++;
					skipped.add(skippedPin(shift, pin, employee, "Shift lead pinned onto a care shift (leads take lead shifts only)"));
					logger.warn("Skipping pin: supervisor lead {} onto care shift {} {} {} (lead shifts only)",
							employee.getName(), shift.getShiftTemplate().getLocation(),
							shift.getShiftStart(), shift.getShiftTemplate().getShiftTypeCode());
					continue;
				}

				// Check 1c: a pin must not break a hard eligibility rule (gender, required skill,
				// restricted day / shift type / service, never worked at the house). Such pins are
				// stale exceptions; skipping leaves the slot for an eligible carer instead of
				// starting the solve with a hard violation it can never fix.
				String ineligible = com.midco.rota.service.ContinuitySeedService.hardEligibilityReason(employee, assignment);
				if (ineligible != null) {
					skippedIneligible++;
					skipped.add(skippedPin(shift, pin, employee, ineligible));
					logger.warn("Skipping pin: {} onto {} {} {}: {} - review this pin",
							employee.getName(), shift.getShiftTemplate().getLocation(), shift.getShiftStart(),
							shift.getShiftTemplate().getShiftTypeCode(), ineligible);
					continue;
				}

				// Check 1e: booked leave / unavailability is HARD, so a pin on a day off can't stand.
				if (employee.isUnavailableOn(shift.getShiftStart())) {
					skippedOnLeave++;
					skipped.add(skippedPin(shift, pin, employee, "Carer is on leave or unavailable that day"));
					logger.warn("Skipping pin: {} onto {} {} {}: on leave / unavailable",
							employee.getName(), shift.getShiftTemplate().getLocation(), shift.getShiftStart(),
							shift.getShiftTemplate().getShiftTypeCode());
					continue;
				}

				// Check 1d: compliance 6:1 - a pin must not give this carer a 7th day in a row.
				// Standing pins set 6 days a week can still chain across a week boundary
				// (off Monday of week 1, off Sunday of week 2 = 12 days on). A full live-in week
				// (7 days of long day + its sleep-in at one house) is allowed, and must be
				// followed by solver_tuning daysOffAfterLiveIn days off (V049).
				if (com.midco.rota.opt.RotaConstraintProvider.sixOneApplies(employee)) {
					List<ShiftAssignment> proposed = new ArrayList<>(pinnedByEmployee.getOrDefault(empId, List.of()));
					proposed.add(assignment);
					proposed = withFollowers(proposed);
					String sixOneReason = null;
					if (com.midco.rota.opt.RotaConstraintProvider.sixOneBreaches(employee, proposed) > 0) {
						sixOneReason = "Would be a 7th day in a row (6:1)"
								+ (com.midco.rota.opt.RotaConstraintProvider.sixOneBreaches(proposed) > 0 ? "" : LAST_ROTA);
					} else if (com.midco.rota.opt.RotaConstraintProvider.liveInRestBreaches(employee, proposed, daysOffAfterLiveIn) > 0) {
						sixOneReason = "Within " + daysOffAfterLiveIn + " days after a live-in week (days off needed)"
								+ (com.midco.rota.opt.RotaConstraintProvider.liveInRestBreaches(proposed, daysOffAfterLiveIn) > 0 ? "" : LAST_ROTA);
					}
					if (sixOneReason != null) {
						skippedSixOne++;
						skipped.add(skippedPin(shift, pin, employee, sixOneReason));
						logger.warn("Skipping pin: {} onto {} {} {}: {} - review this pin",
								employee.getName(), shift.getShiftTemplate().getLocation(), shift.getShiftStart(),
								shift.getShiftTemplate().getShiftTypeCode(), sixOneReason);
						continue;
					}
				}

				// Check 2: Same-day conflict detection
				String conflictKey = empId + "-" + shift.getShiftStart();
				Set<String> existingShifts = employeeDayAssignments.get(conflictKey);

				if (existingShifts != null && !existingShifts.isEmpty()) {
					// Employee already has a shift this day - check if allowed
					List<String> todaysShifts = new ArrayList<>(existingShifts);
					todaysShifts.add(shift.getShiftTemplate().getShiftTypeCode());

					if (!isAllowedDayShiftCodes(todaysShifts)) {
						logger.debug("⚠️ Skipping pin: {} already assigned conflicting shift on {}", employee.getName(),
								shift.getShiftStart());
						skippedConflict++;
						skipped.add(skippedPin(shift, pin, employee, "Carer already pinned to another shift that day"));
						continue;
					}
				}

				// Check 3: time overlap with a pin already applied to this employee (catches
				// cross-day clashes, e.g. a waking night to 08:00 then a 07:00 long day).
				// The clashing slot is left for the solver instead of starting with a hard break.
				List<ShiftAssignment> empPins = pinnedByEmployee.get(empId);
				if (empPins != null && empPins.stream()
						.anyMatch(p -> com.midco.rota.opt.ShiftOverlap.overlaps(p, assignment))) {
					skippedOverlap++;
					skipped.add(skippedPin(shift, pin, employee, "Overlaps another pinned shift"));
					logger.warn("Skipping pin: {} {} {} {} overlaps another pinned shift", employee.getName(),
							shift.getShiftTemplate().getLocation(), shift.getShiftStart(),
							shift.getShiftTemplate().getShiftTypeCode());
					continue;
				}

				// Check 4: no shift straight after a pinned waking night (pins are applied in date
				// order, so the night stands and the next-day shift is left for the solver).
				if (empPins != null && empPins.stream()
						.anyMatch(p -> com.midco.rota.opt.RotaConstraintProvider.wakingNightClash(p, assignment))) {
					skippedRest++;
					skipped.add(skippedPin(shift, pin, employee, "Straight after a waking night (only another waking night may follow)"));
					logger.warn("Skipping pin: {} {} {} {} is straight after a pinned waking night", employee.getName(),
							shift.getShiftTemplate().getLocation(), shift.getShiftStart(),
							shift.getShiftTemplate().getShiftTypeCode());
					continue;
				}

				// Check 4b: minimum rest next to the carer's pins already applied (date order, so the
				// earlier pin stands and this one is left for the solver).
				if (empPins != null && com.midco.rota.opt.RotaConstraintProvider.shortRestNextTo(empPins, assignment, restMins)) {
					skippedShortRest++;
					skipped.add(skippedPin(shift, pin, employee,
							"Under " + (restMins / 60) + " hours' rest next to another of the carer's pinned shifts"));
					logger.warn("Skipping pin: {} {} {} {} is under the minimum rest next to another pin", employee.getName(),
							shift.getShiftTemplate().getLocation(), shift.getShiftStart(),
							shift.getShiftTemplate().getShiftTypeCode());
					continue;
				}

				// Check 4c: the carer's last shifts of the previous rota (history): no overlap, nothing
				// but a waking night straight after a waking night, and the minimum rest.
				List<ShiftAssignment> lastRota = employee.getPriorShifts();
				if (!lastRota.isEmpty() && (lastRota.stream()
						.anyMatch(p -> com.midco.rota.opt.ShiftOverlap.overlaps(p, assignment)
								|| com.midco.rota.opt.RotaConstraintProvider.wakingNightClash(p, assignment))
						|| com.midco.rota.opt.RotaConstraintProvider.shortRestNextTo(lastRota, assignment, restMins))) {
					skippedShortRest++;
					skipped.add(skippedPin(shift, pin, employee,
							"Too soon after the carer's last shift of the previous rota (rest or waking night)"));
					logger.warn("Skipping pin: {} {} {} {} is too soon after their last shift of the previous rota",
							employee.getName(), shift.getShiftTemplate().getLocation(), shift.getShiftStart(),
							shift.getShiftTemplate().getShiftTypeCode());
					continue;
				}

				// Check 5: house cap - a carer pinned at more houses than allowed keeps only the pins
				// at their highest-weight services; the fallback catches anything that still slips past.
				Set<String> keep = housesToKeep.get(empId);
				boolean lessFamiliarHouse = keep != null
						&& com.midco.rota.opt.RotaConstraintProvider.countsTowardLocationRules(assignment)
						&& !keep.contains(com.midco.rota.opt.RotaConstraintProvider.locationKey(assignment));
				if (lessFamiliarHouse
						|| wouldExceedLocationCap(empPins == null ? List.of() : empPins, assignment, locationCap)) {
					skippedLocations++;
					skipped.add(skippedPin(shift, pin, employee,
							"Would be more than " + locationCap + " houses this period (pins kept at their highest-weight services)"));
					logger.warn("Skipping pin: {} {} {} {} would take them past {} houses this period", employee.getName(),
							shift.getShiftTemplate().getLocation(), shift.getShiftStart(),
							shift.getShiftTemplate().getShiftTypeCode(), locationCap);
					continue;
				}

				// Check 6: weekly max hours, sleep-ins included (V046). Pins go in date order, so the
				// pin that would take the carer over is the one left for the solver.
				if (weeklyCap && com.midco.rota.opt.RotaConstraintProvider.overWeeklyMax(employee,
						withFollowers(empPins == null ? List.of() : empPins), withFollowers(List.of(assignment)),
						plannedLiveIn.getOrDefault(empId, Set.of()))) {
					skippedHours++;
					skipped.add(skippedPin(shift, pin, employee,
							"Would take the carer over their max " + employee.getMaxHrs().stripTrailingZeros().toPlainString()
									+ " hours that week (sleep-ins count)"));
					logger.warn("Skipping pin: {} {} {} {} would take them over their weekly max hours", employee.getName(),
							shift.getShiftTemplate().getLocation(), shift.getShiftStart(),
							shift.getShiftTemplate().getShiftTypeCode());
					continue;
				}

				// ✅ All checks passed - apply pin
				assignment.setEmployee(employee);
				assignment.setPinned(true);
				pinnedCount++;
				assigned = true;

				// Track for conflict detection
				employeeDayAssignments.computeIfAbsent(conflictKey, k -> new HashSet<>())
						.add(shift.getShiftTemplate().getShiftTypeCode());
				pinnedByEmployee.computeIfAbsent(empId, k -> new ArrayList<>()).add(assignment);

				logger.debug("✅ PINNED: {} to {} {} {}", employee.getName(), shift.getShiftTemplate().getLocation(),
						shift.getShiftStart(), shift.getShiftTemplate().getShiftType());

				break; // Stop after first successful pin
			}
		}

		logger.info("Template pinning complete:");
		logger.info("  ✅ Successfully pinned: {}", pinnedCount);
		logger.info("  ⚠️ Skipped (inactive employee): {}", skippedInactive);
		logger.info("  ⚠️ Skipped (same-day conflict): {}", skippedConflict);
		logger.info("  ⚠️ Skipped (supervisor lead on care shift): {}", skippedSupervisor);
		logger.info("  ⚠️ Skipped (gender/skill/restriction/never worked there): {}", skippedIneligible);
		logger.info("  ⚠️ Skipped (on leave / unavailable): {}", skippedOnLeave);
		logger.info("  ⚠️ Skipped (straight after a waking night): {}", skippedRest);
		logger.info("  ⚠️ Skipped (under the minimum rest): {}", skippedShortRest);
		logger.info("  ⚠️ Skipped (7th consecutive day, 6:1): {}", skippedSixOne);
		logger.info("  ⚠️ Skipped (overlaps another pin): {}", skippedOverlap);
		logger.info("  ⚠️ Skipped (past the house cap): {}", skippedLocations);
		logger.info("  ⚠️ Skipped (over weekly max hours): {}", skippedHours);
		logger.info("  📋 Unassigned (for solver): {}", shiftAssignments.size() - pinnedCount);
		return skipped;
	}

	private static com.midco.rota.model.SkippedPin skippedPin(Shift shift, PinnedTemplateAssignment pin, Employee employee,
			String reason) {
		return new com.midco.rota.model.SkippedPin(shift.getShiftStart(), shift.getShiftTemplate().getLocation(),
				shift.getShiftTemplate().getShiftTypeCode(), pin.getShiftTemplateId(), pin.getWeekOfPeriod(),
				pin.getEmployeeId(), employee == null ? null : employee.getName(), reason);
	}

	/**
	 * 1-based week index of {@code shiftDate} within a period anchored at
	 * {@code periodStart} (which should be week 1's Monday). Integer-divides
	 * (shiftDate - periodStart) by 7 so any date in week K returns K. Negative
	 * deltas (shift before periodStart) clamp to week 1.
	 */
	private static Short weekOfPeriod(LocalDate periodStart, LocalDate shiftDate) {
		long days = ChronoUnit.DAYS.between(periodStart, shiftDate);
		if (days < 0) {
			return (short) 1;
		}
		return (short) ((days / 7) + 1);
	}

	/**
	 * Whether one carer may be pinned to all these shift types (codes) on the same day.
	 * FLOATING may only be combined with FLOATING; otherwise two shifts are allowed only
	 * when they are a configured leader/follower pair (e.g. LONG_DAY + SLEEP_IN, or any pair
	 * set up in Manage Shift Types). Time overlaps are checked separately.
	 */
	public static boolean isAllowedDayShiftCodes(List<String> codes) {
		if (codes == null || codes.size() < 2) {
			return true;
		}
		boolean allFloating = codes.stream().allMatch("FLOATING"::equals);
		if (allFloating) {
			return true; // Can't check locations here
		}
		if (codes.contains("FLOATING")) {
			return false; // no mixing FLOATING with other shift types
		}
		return codes.size() == 2 && com.midco.rota.opt.ShiftTypeMeta.isLeaderFollowerPair(codes.get(0), codes.get(1));
	}

	private record YearWeek(int year, int week) {
		public static YearWeek from(LocalDate date) {
			java.time.temporal.WeekFields wf = java.time.temporal.WeekFields.ISO;
			return new YearWeek(date.get(wf.weekBasedYear()), date.get(wf.weekOfWeekBasedYear()));
		}
	}
}