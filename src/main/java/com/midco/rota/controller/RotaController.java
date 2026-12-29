package com.midco.rota.controller;

import java.io.BufferedWriter;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import org.optaplanner.core.api.score.constraint.ConstraintMatchTotal;
import org.optaplanner.core.api.solver.SolverJob;
import org.optaplanner.core.api.solver.SolverManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.messaging.simp.user.SimpUser;
import org.springframework.messaging.simp.user.SimpUserRegistry;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import com.midco.rota.PinConflictException;
import com.midco.rota.RateTableProvider;
import com.midco.rota.SolverTrigger;
import com.midco.rota.dto.ConflictError;
import com.midco.rota.dto.ScheduleResponseDTO;
import com.midco.rota.model.DeferredSolveRequest;
import com.midco.rota.model.Employee;
import com.midco.rota.model.Rota;
import com.midco.rota.model.RotaCorrection;
import com.midco.rota.model.Shift;
import com.midco.rota.model.ShiftAssignment;
import com.midco.rota.model.ShiftAssignmentFactory;
import com.midco.rota.model.ShiftTemplate;
import com.midco.rota.repository.DeferredSolveRequestRepository;
import com.midco.rota.repository.EmployeeRepository;
import com.midco.rota.repository.RotaCorrectionRepository;
import com.midco.rota.repository.RotaRepository;
import com.midco.rota.repository.ShiftAssignmentRepository;
import com.midco.rota.repository.ShiftRepository;
import com.midco.rota.repository.ShiftTemplateRepository;
import com.midco.rota.service.ConstraintExplanationService;
import com.midco.rota.service.PayCycleDataService;
import com.midco.rota.service.PeriodService;
import com.midco.rota.service.PinValidationService;
import com.midco.rota.service.RosterAnalysisService;
import com.midco.rota.service.LiveSolverSessionService;
import com.midco.rota.service.RosterUpdateService;
import com.midco.rota.service.ShiftRequestService;
import com.midco.rota.service.SolverConfigService;
import com.midco.rota.util.PayCycleRow;

@RestController
@RequestMapping("/api")
public class RotaController {

	private static final Logger log = LoggerFactory.getLogger(RotaController.class);

	@Autowired
	private PinValidationService pinValidationService;

	@Autowired
	private ShiftRequestService shiftRequestService;

	@Autowired
	private SolverConfigService solverConfigService;

	@org.springframework.beans.factory.annotation.Autowired
	private com.midco.rota.repository.EmployeeAvailabilityRepository employeeAvailabilityRepository;

	@Autowired
	private com.midco.rota.service.PriorShiftHistoryService priorShiftHistoryService;

	@Autowired
	private com.midco.rota.service.WorkPatternService workPatternService;

	@Autowired
	private com.midco.rota.service.HouseHistoryService houseHistoryService;

	private final PeriodService periodService;

	@Autowired
	private com.midco.rota.repository.SkippedPinRepository skippedPinRepository;

	private final ShiftRepository shiftRepository;

	private final AuthController authController;

	private final SolverManager<Rota, Long> solverManager;
	private final RosterUpdateService updateService;
	private final ConstraintExplanationService explanationService;
	private final RosterAnalysisService rosterAnalysisService;
	private final EmployeeRepository employeeRepository;
	private final ShiftTemplateRepository shiftTemplateRepository;
	private final RotaRepository rotaRepository;
	private final PayCycleDataService payCycleDataService;
	private final DeferredSolveRequestRepository deferredSolveRequestRepository;
	private final RotaCorrectionRepository rotaCorrectionRepository;
	private final ShiftAssignmentRepository shiftAssignmentRepository;
	private final RateTableProvider rateTableProvider;
	private final SolverTrigger solverTrigger;
	private final LiveSolverSessionService liveSolverSessionService;
	// private final ExecutorService securityExecutorService;
	@Autowired
	private SimpUserRegistry simpUserRegistry;

	public RotaController(SolverManager<Rota, Long> solverManager, RosterUpdateService updateService,
			ConstraintExplanationService explanationService, RosterAnalysisService rosterAnalysisService,
			EmployeeRepository employeeRepository, ShiftTemplateRepository shiftTemplateRepository,
			DeferredSolveRequestRepository deferredSolveRequestRepository, AuthController authController,
			RotaRepository rotaRepository, ShiftRepository shiftRepository, PayCycleDataService payCycleDataService,
			PeriodService periodService, RotaCorrectionRepository rotaCorrectionRepository,
			ShiftAssignmentRepository shiftAssignmentRepository, RateTableProvider rateTableProvider,
			SolverTrigger solverTrigger, LiveSolverSessionService liveSolverSessionService) {
		this.solverManager = solverManager;
		this.updateService = updateService;
		this.explanationService = explanationService;
		this.rosterAnalysisService = rosterAnalysisService;
		this.employeeRepository = employeeRepository;
		this.shiftTemplateRepository = shiftTemplateRepository;
		this.deferredSolveRequestRepository = deferredSolveRequestRepository;
		this.authController = authController;
		this.rotaRepository = rotaRepository;
		this.shiftRepository = shiftRepository;
		this.payCycleDataService = payCycleDataService;
		this.periodService = periodService;
		this.rotaCorrectionRepository = rotaCorrectionRepository;
		this.shiftAssignmentRepository = shiftAssignmentRepository;
		this.rateTableProvider = rateTableProvider;
		this.solverTrigger = solverTrigger;
		this.liveSolverSessionService = liveSolverSessionService;
	}

	@org.springframework.beans.factory.annotation.Autowired
	private com.midco.rota.repository.RegionRepository regionRepository;

	// Regions now come from the region master (V021), i.e. the operating regions
	// (distinct staffrota_region), replacing the rate-card-derived RateTableProvider list.
	@GetMapping("/regions")
	public ResponseEntity<List<Map<String, Object>>> getRegions() {
		List<String> regions = regionRepository.findOperatingRegions();
		List<Map<String, Object>> result = new ArrayList<>();
		for (int i = 0; i < regions.size(); i++) {
			Map<String, Object> entry = new HashMap<>();
			entry.put("id", i + 1);
			entry.put("region", regions.get(i));
			result.add(entry);
		}

		return ResponseEntity.ok(result);
	}

	@org.springframework.beans.factory.annotation.Autowired
	private com.midco.rota.repository.ServiceLocationRepository serviceLocationRepository;

	// Service list now comes from the service_location master (V021/V022), filtered by
	// operating region, replacing distinct ShiftTemplate.location. Values are the bridged
	// staffrota string where known (so existing data still matches), else the canonical name.
	@GetMapping("/service-locations/{regionName}")
	public ResponseEntity<List<String>> getServicesForRegion(@PathVariable String regionName) {
		List<String> services = serviceLocationRepository.findServiceNamesByStaffrotaRegion(regionName);
		return ResponseEntity.ok(services);
	}

	@PreAuthorize("hasAnyRole('ADMIN','OPS_MANAGER')")
	@PostMapping("/reenqueue")
	public ResponseEntity<?> reEnqueueSolve(@RequestBody Map<String, Object> payload, Authentication authentication) {
		LocalDate startDate = LocalDate.parse(payload.get("startDate").toString());
		LocalDate endDate = LocalDate.parse(payload.get("endDate").toString());
		String region = (String) payload.get("location");

		Optional<DeferredSolveRequest> requestOpt = deferredSolveRequestRepository
				.findByStartDateAndEndDateAndRegionAndCompleted(startDate, endDate, region, true);
		if (requestOpt.isEmpty()) {
			return ResponseEntity.badRequest().body(Map.of("error", "No request found"));
		}

		DeferredSolveRequest request = requestOpt.get();
		try {

			request.setStartDate(startDate);
			request.setEndDate(endDate);
			request.setRegion(region);
			request.setCreatedAt(LocalDateTime.now());
			request.setCreatedBy(authentication.getName());
			request.setCompleted(false);
			request.setCompletedAt(null);
			// Solve objective: SPREAD (even hours), CONTINUITY (stable/matching) or FRESH (no carry-over); default SPREAD.
			request.setProfile(com.midco.rota.opt.SolveProfile
					.fromString((String) payload.get("profile")).name());

		} catch (Exception ex) {
			return ResponseEntity.badRequest().body(ex.getMessage());
		}
		long daysBetween = ChronoUnit.DAYS.between(request.getStartDate(), request.getEndDate());

		if (daysBetween < 1) {
			return ResponseEntity.badRequest().body("End date must be after start date.");
		}

		if (daysBetween > 30) {
			return ResponseEntity.badRequest().body("Duration is over a month.");
		}

		if (employeeRepository.findByPreferredRegion(request.getRegion()).isEmpty()) {
			return ResponseEntity.badRequest().body(Map.of("error",
					"No employees with preferred_region='" + request.getRegion()
							+ "'. Assign at least one employee to this region before enqueueing a solve."));
		}

		request = deferredSolveRequestRepository.save(request);
		System.out.println("============================= " + request.toString() + " : Saved  ");
		// Kick the solver now instead of waiting for the ≤2-minute cron tick.
		// Runs async; the @Scheduled SolverTrigger remains the fallback drain.
		solverTrigger.triggerSolverAsync();
		return ResponseEntity.ok(request);
	}

	@PreAuthorize("hasAnyRole('ADMIN','OPS_MANAGER')")
	@PostMapping("/enqueueRequest")
	public ResponseEntity<?> enqueueSolve(@RequestBody Map<String, Object> payload, Authentication authentication) {

		String startDate = (String) payload.get("startDate");
		String endDate = (String) payload.get("endDate");
		String region = (String) payload.get("location");

		DeferredSolveRequest request = new DeferredSolveRequest();
		try {
			request.setStartDate(LocalDate.parse(startDate));
			request.setEndDate(LocalDate.parse(endDate));
			request.setRegion(region);
			request.setCreatedBy(authentication.getName());
			// Solve objective: SPREAD (even hours), CONTINUITY (stable/matching) or FRESH (no carry-over); default SPREAD.
			request.setProfile(com.midco.rota.opt.SolveProfile
					.fromString((String) payload.get("profile")).name());

		} catch (Exception ex) {
			return ResponseEntity.badRequest().body("All fields (startDate, endDate, location) are required.");
		}
		long daysBetween = ChronoUnit.DAYS.between(request.getStartDate(), request.getEndDate());

		if (daysBetween < 1) {
			return ResponseEntity.badRequest().body("End date must be after start date.");
		}

		if (daysBetween > 30) {
			return ResponseEntity.badRequest().body("Duration is over a month.");
		}

		if (employeeRepository.findByPreferredRegion(request.getRegion()).isEmpty()) {
			return ResponseEntity.badRequest().body(Map.of("error",
					"No employees with preferred_region='" + request.getRegion()
							+ "'. Assign at least one employee to this region before enqueueing a solve."));
		}

		request = deferredSolveRequestRepository.save(request);

		// Kick the solver now instead of waiting for the ≤2-minute cron tick.
		// Runs async; the @Scheduled SolverTrigger remains the fallback drain.
		solverTrigger.triggerSolverAsync();

		return ResponseEntity.ok(request);
	}

	@GetMapping("/enqueue/latest")
	public ResponseEntity<List<DeferredSolveRequest>> listRequests() {

		List<DeferredSolveRequest> response = deferredSolveRequestRepository.findTop5ByOrderByCreatedAtDesc();
		return ResponseEntity.ok(response);

	}

	@GetMapping("/download/schedule")
	@Transactional(readOnly = true)
	@PreAuthorize("isAuthenticated()")
	public ResponseEntity<StreamingResponseBody> getRotaForCSV(@RequestParam String id) {
		Optional<Rota> rota = rotaRepository.findById(Long.valueOf(id));

		if (rota.isEmpty()) {
			return ResponseEntity.notFound().build();
		}

		DeferredSolveRequest dsr = deferredSolveRequestRepository.findByRotaId(rota.get().getId());

		// ✅ Build filename with null checks
		String outputFileName;
		if (dsr != null && dsr.getRegion() != null && dsr.getStartDate() != null && dsr.getEndDate() != null) {
			outputFileName = dsr.getRegion() + "_" + dsr.getStartDate().format(DateTimeFormatter.ofPattern("yyyyMMdd"))
					+ "_" + dsr.getEndDate().format(DateTimeFormatter.ofPattern("yyyyMMdd")) + ".csv";
		} else {
			// Fallback filename
			outputFileName = "Rota_" + id + "_" + LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"))
					+ ".csv";
			System.err.println("Using fallback filename due to missing data: " + outputFileName);
		}

		System.out.println("Generated filename: " + outputFileName);

		List<ShiftAssignment> saList = rota.get().getShiftAssignmentList();
		System.out.println("Data rows count: " + saList.size());

		DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm");

		StreamingResponseBody stream = out -> {
			try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8))) {
				writer.write("Location,Shift Type,Start Date,End Date,Duration,First Name,Last Name\n");

				for (ShiftAssignment sa : saList) {

					String firstName = Optional.ofNullable(sa.getEmployee()).map(Employee::getFirstName)
							.filter(s -> !s.isBlank()).orElse("UnAssigned");

					String lastName = Optional.ofNullable(sa.getEmployee()).map(Employee::getLastName)
							.filter(s -> !s.isBlank()).orElse("");

					LocalDateTime shiftStart = LocalDateTime.of(sa.getShift().getShiftStart(),
							sa.getShift().getShiftTemplate().getStartTime());
					LocalDateTime shiftEnd = LocalDateTime.of(sa.getShift().getShiftEnd(),
							sa.getShift().getShiftTemplate().getEndTime());

					Duration duration = Duration.between(shiftStart, shiftEnd);

					writer.write(String.join(",", escapeCsv(sa.getShift().getShiftTemplate().getLocation()),
							escapeCsv(sa.getShift().getShiftTemplate().getShiftTypeCode()),
							escapeCsv(shiftStart.format(formatter)), escapeCsv(shiftEnd.format(formatter)),
							escapeCsv(String.valueOf(duration.toMinutes() / 60.0)), escapeCsv(firstName),
							escapeCsv(lastName)) + "\n");
				}

				writer.flush();
				System.out.println("Streaming finished successfully");
			} catch (Exception e) {
				System.err.println("Streaming failed: " + e.getMessage());
				e.printStackTrace();
			}
		};

		HttpHeaders headers = new HttpHeaders();
		// ✅ Simple, standard format - no RFC encoding
		headers.add(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=" + outputFileName); // No quotes!
		headers.setContentType(MediaType.parseMediaType("text/csv"));
		headers.setCacheControl("no-store");

		return ResponseEntity.ok().headers(headers).body(stream);
	}

	@PreAuthorize("hasAnyRole('ADMIN','OPS_MANAGER','ROTA_EDITOR')")
	@PostMapping("/solveAsync")
	public String solveAsync(@RequestBody Map<String, Object> payload, Authentication auth) {

		String startDate = (String) payload.get("startDate");
		String endDate = (String) payload.get("endDate");

		Rota problem = loadData(LocalDate.parse(startDate), LocalDate.parse(endDate));

		SolverJob<Rota, Long> solvJob = solverManager.solve(problem.getId(), id -> problem, bestSolution -> {
			List<ConstraintMatchTotal<?>> violations = explanationService.getConstraintViolations(bestSolution);
			updateService.pushUpdate(bestSolution, violations, solverManager.getSolverStatus(problem.getId()),
					auth.getName());
//			rosterAnalysisService.printHighImpactViolations(bestSolution);
		});
		try {
			Rota solution = solvJob.getFinalBestSolution();

		} catch (Exception e) {
			// TODO Auto-generated catch block
			e.printStackTrace();
		}

		return "Solving started asynchronously.";
	}

	@PreAuthorize("hasRole('ADMIN')")
	@PostMapping("/updateMsgTest")
	public ResponseEntity<String> updateMsgTest(@RequestBody String rawJson, Authentication authentication) {
		updateService.pushUpdate("/queue/req-update", rawJson, authentication.getName());
		return ResponseEntity.ok("success ");
	}

	@PreAuthorize("hasAnyRole('ADMIN','OPS_MANAGER','ROTA_EDITOR')")
	@PostMapping("/save")
	@Transactional
	public ResponseEntity<?> saveSchedule(@RequestBody Map<String, Object> payload, Authentication auth) {

		if (!payload.containsKey("rota") || !payload.containsKey("assignments")) {
			return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", "Missing required fields"));
		}

		Long rotaId = Long.valueOf(payload.get("rota").toString());

		@SuppressWarnings("unchecked")
		Map<String, List<Map<String, Object>>> incomingAssignments = (Map<String, List<Map<String, Object>>>) payload
				.get("assignments");

		Rota rota = rotaRepository.findById(rotaId).orElseThrow(() -> new RuntimeException("Rota not found"));

		boolean isFirstSave = rotaCorrectionRepository.countBySourceAndShiftAssignmentRotaId("Auto", rotaId) == 0;

		// One slotKey can map to MULTIPLE ShiftAssignment rows when the shift template
		// has empCount > 1 (two carers on the same shift, etc.). The previous
		// Map<String, ShiftAssignment> collapsed them — second put overwrote the first
		// — causing one assignment to be lost on save in a non-deterministic order.
		Map<String, List<ShiftAssignment>> existingAssignmentsByKey = new HashMap<>();
		for (ShiftAssignment sa : rota.getShiftAssignmentList()) {
			if (sa.getShift() != null && sa.getShift().getShiftTemplate() != null) {
				String key = buildShiftKey(sa.getShift().getShiftTemplate().getLocation(),
						sa.getShift().getShiftTemplate().getShiftTypeCode(), sa.getShift().getShiftStart(),
						sa.getShift().getShiftTemplate().getStartTime(), sa.getShift().getId());
				existingAssignmentsByKey.computeIfAbsent(key, k -> new ArrayList<>()).add(sa);
			}
		}

		// Live-aware reroute: if a live solver session owns this rota, a save must
		// not write straight to the DB (that would diverge from the solver's
		// in-memory truth). Translate the desired per-slot employees into
		// ProblemChanges and hand them to the running solver instead; the caller
		// then persists via the live snapshot. Assignments pair with incoming
		// employees by index, exactly as the DB path below does.
		if (liveSolverSessionService.isLive(rotaId)) {
			Map<Long, Integer> desired = new HashMap<>();
			for (Map.Entry<String, List<Map<String, Object>>> entry : incomingAssignments.entrySet()) {
				List<ShiftAssignment> slotAssignments = existingAssignmentsByKey.get(entry.getKey());
				if (slotAssignments == null || slotAssignments.isEmpty()) {
					continue;
				}
				List<Map<String, Object>> empList = entry.getValue();
				for (int i = 0; i < slotAssignments.size(); i++) {
					Integer empId = null;
					if (i < empList.size() && empList.get(i) != null && empList.get(i).get("id") != null) {
						empId = Integer.valueOf(empList.get(i).get("id").toString());
					}
					desired.put(slotAssignments.get(i).getId(), empId);
				}
			}
			int queued = liveSolverSessionService.applyAssignments(rotaId, desired);
			log.info("Save rerouted to live solver for rota {}: {} change(s) queued", rotaId, queued);
			return ResponseEntity.ok(Map.of("message", "Queued to live solver", "saveType", "Live",
					"changesQueued", queued));
		}

		List<ShiftAssignment> modifiedAssignments = new ArrayList<>();
		Map<ShiftAssignment, CorrectionInfo> correctionData = new HashMap<>();
		int updatedCount = 0;

		for (Map.Entry<String, List<Map<String, Object>>> entry : incomingAssignments.entrySet()) {
			String slotKey = entry.getKey();
			List<Map<String, Object>> employeeList = entry.getValue();

			List<ShiftAssignment> existingSlotAssignments = existingAssignmentsByKey.get(slotKey);
			if (existingSlotAssignments == null || existingSlotAssignments.isEmpty()) {
				System.out.println("⚠️ WARNING: No assignment found for key: " + slotKey);
				continue;
			}

			// Pair employees[i] with existingSlotAssignments[i] by index.
			// If incoming list is shorter than existing SAs, the remaining SAs are unassigned.
			// If incoming list is longer than existing SAs (shouldn't happen — empCount caps it),
			// the extras are logged and ignored.
			int slots = existingSlotAssignments.size();
			int incoming = employeeList.size();

			if (incoming > slots) {
				System.out.println("⚠️ WARNING: slot " + slotKey + " has " + slots
						+ " SA row(s) but received " + incoming + " employee(s); extras ignored");
			}

			for (int i = 0; i < slots; i++) {
				ShiftAssignment existingAssignment = existingSlotAssignments.get(i);
				Employee originalEmployee = existingAssignment.getEmployee();

				if (i >= incoming) {
					// No incoming employee for this slot index → unassign.
					if (originalEmployee != null) {
						if (!isFirstSave) {
							correctionData.put(existingAssignment,
									new CorrectionInfo(originalEmployee, null, "Manual"));
						}
						existingAssignment.setEmployee(null);
						modifiedAssignments.add(existingAssignment);
						updatedCount++;
					}
					continue;
				}

				Map<String, Object> empPayload = employeeList.get(i);
				if (empPayload == null || empPayload.get("id") == null) {
					// Explicit null entry → unassign this position.
					if (originalEmployee != null) {
						if (!isFirstSave) {
							correctionData.put(existingAssignment,
									new CorrectionInfo(originalEmployee, null, "Manual"));
						}
						existingAssignment.setEmployee(null);
						modifiedAssignments.add(existingAssignment);
						updatedCount++;
					}
					continue;
				}

				Integer empId = Integer.valueOf(empPayload.get("id").toString());
				Employee newEmployee = employeeRepository.findById(empId).orElse(null);
				if (newEmployee == null) {
					continue;
				}

				boolean hasChanged = originalEmployee == null
						|| !originalEmployee.getId().equals(newEmployee.getId());

				if (isFirstSave) {
					correctionData.put(existingAssignment, new CorrectionInfo(null, newEmployee, "Auto"));
					existingAssignment.setEmployee(newEmployee);
					modifiedAssignments.add(existingAssignment);
					updatedCount++;
				} else if (hasChanged) {
					correctionData.put(existingAssignment,
							new CorrectionInfo(originalEmployee, newEmployee, "Manual"));
					existingAssignment.setEmployee(newEmployee);
					modifiedAssignments.add(existingAssignment);
					updatedCount++;
				}
			}
		}

		System.out.println("=== SAVE PROCESS ===");
		System.out.println("Modified assignments: " + modifiedAssignments.size());
		System.out.println("Corrections to create: " + correctionData.size());

		// Pre-save validation: the in-memory rota.getShiftAssignmentList() already
		// reflects every employee change we made above. Re-use the same rules as the
		// pin-save path so /api/save can't silently introduce same-day double-bookings
		// or invalid shift-type combinations.
		List<ConflictError> conflicts = pinValidationService.validateAssignments(rota.getShiftAssignmentList());
		if (!conflicts.isEmpty()) {
			log.error("Save rejected for rota {}: {} same-day conflicts found", rotaId, conflicts.size());
			conflicts.forEach(c -> log.error("  - Employee {} ({}) on {}: {}",
					c.getEmployeeName(), c.getEmployeeId(), c.getDate(),
					c.getConflictingShifts().stream()
							.map(s -> s.getShiftType() + "@" + s.getLocation()
									+ " " + s.getStartTime() + "-" + s.getEndTime())
							.toList()));
			throw new PinConflictException(
					"Save rejected: schedule has same-day conflicts that must be resolved first",
					conflicts);
		}

		if (!modifiedAssignments.isEmpty()) {
			// A manual edit supersedes the "filled via mobile request" highlight —
			// clear the flag so the ViewSchedule grid no longer tints these cells.
			modifiedAssignments.forEach(sa -> sa.setFilledViaRequest(false));
			System.out.println("Saving " + modifiedAssignments.size() + " modified assignments...");
			shiftAssignmentRepository.saveAll(modifiedAssignments);
			shiftAssignmentRepository.flush();
			System.out.println("✅ Assignments saved and flushed");
		}

		List<RotaCorrection> corrections = new ArrayList<>();
		for (Map.Entry<ShiftAssignment, CorrectionInfo> entry : correctionData.entrySet()) {
			ShiftAssignment assignment = entry.getKey();
			CorrectionInfo info = entry.getValue();
			corrections.add(createCorrection(assignment, info.original, info.corrected, info.source));
		}

		if (!corrections.isEmpty()) {
			System.out.println("Saving " + corrections.size() + " corrections...");
			rotaCorrectionRepository.saveAll(corrections);
			rotaCorrectionRepository.flush();
			System.out.println("✅ Corrections saved and flushed");
		}

		// Slots filled by this save (direct allocation, not the approve flow)
		// still need their pending mobile requests reconciled + the employees
		// notified, so My Requests updates and the shift clears from Available.
		shiftRequestService.reconcileFilledAssignments(modifiedAssignments, auth.getName());

		System.out.println("=== SAVE COMPLETE ===");

		return ResponseEntity.ok(Map.of("message", "Success", "saveType", isFirstSave ? "Auto" : "Manual",
				"correctionsCreated", corrections.size(), "assignmentsUpdated", updatedCount));
	}

	@GetMapping("/solved")
	public ResponseEntity<?> solvedSolution(@RequestParam Long id) {
		Optional<Rota> rota = rotaRepository.findById(id);

		if (rota.isPresent()) {
			Rota rotaEntity = rota.get();

			// ✅ Force load templates before conversion
			rotaEntity.getShiftAssignmentList().forEach(sa -> {
				if (sa.getShift() != null && sa.getShift().getShiftTemplate() != null) {
					sa.getShift().getShiftTemplate().getLocation(); // Touch to load
				}
			});

			List<Employee> fullEmpListByRegion = employeeRepository
					.findByPreferredRegion(rotaEntity.getEmployeeList().get(0).getPreferredRegion());
			// ✅ Convert to DTO (no circular references!)
			ScheduleResponseDTO response = ScheduleResponseDTO.fromRotaAndFullEmpList(rotaEntity, fullEmpListByRegion);

			// Surface the solve objective this rota was generated with, for the view screen.
			DeferredSolveRequest dsr = deferredSolveRequestRepository.findByRotaId(id);
			if (dsr != null) {
				response.setProfile(dsr.getProfile());
			}

			return ResponseEntity.ok(response);
		} else {
			return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Rota not found for ID: " + id));
		}
	}

	@GetMapping("/payCycle")
	public ResponseEntity<?> payCycleList(@RequestParam String location) {
		List<PayCycleRow> pcr = payCycleDataService.fetchRows(location);

		if (pcr.size() < 1)
			return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "payCycleList is empty"));

		return ResponseEntity.ok(pcr);
	}

	@GetMapping("/wsUsers")
	public List<String> getWsUsers() {
		return simpUserRegistry.getUsers().stream().map(SimpUser::getName).collect(Collectors.toList());
	}

	/**
	 * Score breakdown for an already-persisted rota: which constraints it breaks and
	 * which slots break them, straight from OptaPlanner's {@code explainScore}.
	 * Read-only; rehydrates only the transient planning state (constraint config,
	 * per-employee unavailable dates, SLEEP_IN pairing, planning ids) so the score
	 * matches what the solver produced.
	 */
	@PreAuthorize("hasAnyRole('ADMIN','OPS_MANAGER','ROTA_EDITOR')")
	@GetMapping("/rota/{id}/violations")
	@Transactional(readOnly = true)
	public ResponseEntity<?> explainRotaViolations(@PathVariable("id") Long id) {
		Rota rota = rotaRepository.findById(id).orElse(null);
		if (rota == null || rota.getShiftAssignmentList() == null || rota.getShiftAssignmentList().isEmpty()) {
			return ResponseEntity.status(HttpStatus.NOT_FOUND)
					.body(Map.of("error", "No rota with assignments for id " + id));
		}
		hydrateForScoring(rota);
		return ResponseEntity.ok(explanationService.explainDetailed(rota));
	}

	/**
	 * Authoritative same-day conflicts for a persisted rota: the same
	 * {@link PinValidationService} rule that blocks a bad save. The frontend uses this
	 * as the source of truth for the Conflicts drawer, so what it shows cannot diverge
	 * from what the backend enforces. Returns the (possibly empty) list of conflicts.
	 */
	/**
	 * Standing pins the solver did not apply when this rota was generated, and why (carer has
	 * left, wrong gender, 7th consecutive day, clash). Shown on the schedule page so planners
	 * can fix or remove stale pins.
	 */
	@PreAuthorize("hasAnyRole('ADMIN','OPS_MANAGER','ROTA_EDITOR')")
	@GetMapping("/rota/{id}/skipped-pins")
	public ResponseEntity<List<com.midco.rota.model.SkippedPin>> skippedPins(@PathVariable("id") Long id) {
		return ResponseEntity.ok(skippedPinRepository.findByRotaIdOrderByShiftDateAscEmployeeNameAsc(id));
	}

	@PreAuthorize("hasAnyRole('ADMIN','OPS_MANAGER','ROTA_EDITOR')")
	@GetMapping("/rota/{id}/conflicts")
	@Transactional(readOnly = true)
	public ResponseEntity<?> rotaConflicts(@PathVariable("id") Long id) {
		Rota rota = rotaRepository.findById(id).orElse(null);
		if (rota == null || rota.getShiftAssignmentList() == null) {
			return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "No rota for id " + id));
		}
		return ResponseEntity.ok(pinValidationService.validateAssignments(rota.getShiftAssignmentList()));
	}

	/**
	 * Side-by-side comparison of two rotas (typically the same period solved SPREAD vs
	 * CONTINUITY): fill, carers used, weekly stability, and the soft trade-off costs.
	 * Lets a planner see the concrete effect of each solve profile and pick one.
	 */
	/**
	 * Find the solved rota for a region + exact date range, so the schedule view can
	 * open an existing custom-period solve or, when none exists, show a fresh
	 * (unsolved) state where the user can auto-generate. Returns {@code {rotaId: <id or null>}}.
	 */
	@PreAuthorize("hasAnyRole('ADMIN','OPS_MANAGER','ROTA_EDITOR')")
	@GetMapping("/rota/find")
	public ResponseEntity<?> findRota(@RequestParam String region,
			@RequestParam String startDate, @RequestParam String endDate) {
		Long rotaId = deferredSolveRequestRepository
				.findByStartDateAndEndDateAndRegionAndCompleted(
						LocalDate.parse(startDate), LocalDate.parse(endDate), region, true)
				.map(DeferredSolveRequest::getRotaId)
				.orElse(null);
		Map<String, Object> body = new java.util.HashMap<>();
		body.put("rotaId", rotaId);
		return ResponseEntity.ok(body);
	}

	@PreAuthorize("hasAnyRole('ADMIN','OPS_MANAGER','ROTA_EDITOR')")
	@GetMapping("/rota/compare")
	public ResponseEntity<?> compareRotas(@RequestParam Long a, @RequestParam Long b) {
		return ResponseEntity.ok(Map.of("a", rotaCompareStats(a), "b", rotaCompareStats(b)));
	}

	private Map<String, Object> rotaCompareStats(Long rid) {
		Map<String, Object> m = new java.util.LinkedHashMap<>();
		m.put("rotaId", rid);
		List<Object[]> rows = shiftAssignmentRepository.compareStats(rid);
		if (rows.isEmpty() || rows.get(0) == null) {
			m.put("found", false);
			return m;
		}
		Object[] r = rows.get(0);
		long slots = num(r[0]), filled = num(r[1]), carers = num(r[2]), distinctPatterns = num(r[3]);
		m.put("found", true);
		m.put("slots", slots);
		m.put("filled", filled);
		m.put("fillPct", slots > 0 ? Math.round(1000.0 * filled / slots) / 10.0 : 0.0);
		m.put("carers", carers);
		m.put("weeksPerPattern", distinctPatterns > 0 ? Math.round(100.0 * filled / distinctPatterns) / 100.0 : 0.0);
		m.put("genderMismatch", num(r[4]));
		m.put("restrictedDay", num(r[5]));
		m.put("restrictedShift", num(r[6]));
		m.put("restrictedService", num(r[7]));
		m.put("belowMinHours", num(r[8]));
		DeferredSolveRequest dsr = deferredSolveRequestRepository.findByRotaId(rid);
		if (dsr != null) {
			m.put("profile", dsr.getProfile());
			m.put("region", dsr.getRegion());
			m.put("startDate", dsr.getStartDate());
			m.put("endDate", dsr.getEndDate());
		}
		return m;
	}

	private static long num(Object o) {
		return o == null ? 0L : ((Number) o).longValue();
	}

	/**
	 * Rebuild the transient planning state a persisted rota loses on load, so
	 * {@code explainScore} reproduces the solve-time score. Only {@code @Transient}
	 * fields are touched, so this is safe inside a read-only transaction. Mirrors the
	 * wiring in {@link #loadData}.
	 */
	private void hydrateForScoring(Rota rota) {
		List<ShiftAssignment> assignments = rota.getShiftAssignmentList();

		LocalDate start = assignments.stream().map(ShiftAssignment::getShift).filter(java.util.Objects::nonNull)
				.map(Shift::getShiftStart).filter(java.util.Objects::nonNull).min(LocalDate::compareTo).orElse(null);
		LocalDate end = assignments.stream().map(ShiftAssignment::getShift).filter(java.util.Objects::nonNull)
				.map(Shift::getShiftStart).filter(java.util.Objects::nonNull).max(LocalDate::compareTo).orElse(null);

		rota.setPlanningId(rota.getId());
		rota.setConstraintConfiguration(solverConfigService.buildConstraintConfiguration());
		if (rota.getIdealShiftCountList() == null) {
			rota.setIdealShiftCountList(new ArrayList<>()); // no constraint reads it; keep the fact collection non-null
		}

		for (ShiftAssignment sa : assignments) {
			if (sa.getPlanningId() == null) {
				sa.setPlanningId(String.valueOf(sa.getId()));
			}
		}

		List<Employee> emps = assignments.stream().map(ShiftAssignment::getEmployee).filter(java.util.Objects::nonNull)
				.distinct().toList();
		if (!emps.isEmpty() && start != null && end != null) {
			List<Integer> empIds = emps.stream().map(Employee::getId).toList();
			java.util.Map<Integer, java.util.Set<LocalDate>> unavailable = com.midco.rota.util.AvailabilityCalendar
					.build(employeeAvailabilityRepository.findOverlapping(empIds, start, end), start, end);
			for (Employee e : emps) {
				e.setUnavailableDates(unavailable.get(e.getId()));
			}
			// The end of the previous rota, as the solve saw it (6:1, live-in days off, rest).
			priorShiftHistoryService.attach(emps, start);
			workPatternService.apply(emps, start, end);
		}

		// People Planner house history, so "Carer new to this house" / "never worked at this
		// house" score here as they did in the solve (without it they always showed 0).
		List<ShiftTemplate> templates = assignments.stream().map(ShiftAssignment::getShift)
				.filter(java.util.Objects::nonNull).map(Shift::getShiftTemplate).filter(java.util.Objects::nonNull)
				.distinct().toList();
		houseHistoryService.apply(emps, templates);

		ShiftAssignmentFactory.linkFollowerPairs(assignments);
	}

	private Rota loadData(LocalDate startDate, LocalDate endDate) {

		final AtomicLong idGenerator = new AtomicLong();

		// Query all employees
		List<Employee> employees = employeeRepository.findAll();
//		System.out.println("Employees -" + employees.size());
		List<ShiftTemplate> shiftTemplates = shiftTemplateRepository.findAll();
//		System.out.println("Shifts -" + shifts.size());
		List<ShiftAssignment> shiftAssignments = new ArrayList<>();

		shiftAssignments = this.generateShiftInstances(startDate, endDate, shiftTemplates);
//		System.out.println("shiftAssignments - " + shiftAssignments.size());
		Long id = idGenerator.incrementAndGet();
		ShiftAssignmentFactory.linkFollowerPairs(shiftAssignments);
		Rota solution = new Rota(employees, shiftAssignments);

		// Same database-driven weights as the deferred solve path, so a rota built
		// here scores identically to one built by SolverTrigger.
		solution.setConstraintConfiguration(solverConfigService.buildConstraintConfiguration());

		// Same pre-solve unavailability map, so this path also never allocates onto booked leave.
		if (!employees.isEmpty()) {
			List<Integer> empIds = employees.stream().map(Employee::getId).toList();
			java.util.Map<Integer, java.util.Set<java.time.LocalDate>> unavailable =
					com.midco.rota.util.AvailabilityCalendar.build(
							employeeAvailabilityRepository.findOverlapping(empIds, startDate, endDate),
							startDate, endDate);
			for (Employee e : employees) {
				e.setUnavailableDates(unavailable.get(e.getId()));
			}
			workPatternService.apply(employees, startDate, endDate);
		}

		return solution;

	}

	private List<ShiftAssignment> generateShiftInstances(LocalDate startDate, LocalDate endDate,
			List<ShiftTemplate> templates) {

		List<ShiftAssignment> assignments = new ArrayList<>();
		List<Shift> instances = new ArrayList<>();

		// Create shift instance for the date range
		AtomicLong id = new AtomicLong();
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

	private String escapeCsv(String value) {
		if (value == null) {
			return "";
		}
		// Escape double quotes by doubling them
		String escaped = value.replace("\"", "\"\"");
		// Wrap in quotes
		return "\"" + escaped + "\"";
	}

//	private String buildShiftKey(String location, String shiftType, LocalDate date, LocalTime startTime) {
//		// ✅ Use HH:mm:ss format to match frontend
//		String timeStr = startTime.format(DateTimeFormatter.ofPattern("HH:mm:ss"));
//		return location + "|" + shiftType + "|" + date.toString() + "|" + timeStr;
//	}

	// ✅ UPDATED METHOD: Now includes shift.id
	private String buildShiftKey(String location, String shiftType, LocalDate date, LocalTime startTime, Long shiftId) {
		String timeStr = startTime.format(DateTimeFormatter.ofPattern("HH:mm:ss"));
		return location + "|" + shiftType + "|" + date + "|" + timeStr + "|" + shiftId;
	}

	private RotaCorrection createCorrection(ShiftAssignment assignment, Employee originalEmployee,
			Employee correctedEmployee, String source) {
		RotaCorrection correction = new RotaCorrection();
		correction.setShiftAssignment(assignment);
		correction.setOriginalEmployee(originalEmployee);
		correction.setCorrectedEmployee(correctedEmployee);

// Extract details from existing assignment
		correction.setLocation(assignment.getShift().getShiftTemplate().getLocation());
		correction.setShiftType(assignment.getShift().getShiftTemplate().getShiftType());
		correction.setDayOfWeek(assignment.getShift().getShiftStart().getDayOfWeek());
		correction.setShiftDate(assignment.getShift().getShiftStart());
		correction.setSource(source);
		correction.setCorrectionDate(LocalDateTime.now());

		if ("Auto".equals(source)) {
			correction.setCorrectionReason("OptaPlanner initial allocation");
		} else {
			correction.setCorrectionReason("Manual correction via UI");
		}

		return correction;
	}

	// Helper class
	private static class CorrectionInfo {
		Employee original;
		Employee corrected;
		String source;

		CorrectionInfo(Employee original, Employee corrected, String source) {
			this.original = original;
			this.corrected = corrected;
			this.source = source;
		}
	}

	@GetMapping("/debug/keys/{rotaId}")
	public ResponseEntity<?> debugKeys(@PathVariable Long rotaId) {
		Rota rota = rotaRepository.findById(rotaId).orElseThrow();

		List<String> keys = rota.getShiftAssignmentList().stream()
				.filter(sa -> sa.getShift() != null && sa.getShift().getShiftTemplate() != null)
				.map(sa -> buildShiftKey(sa.getShift().getShiftTemplate().getLocation(),
						sa.getShift().getShiftTemplate().getShiftTypeCode(), sa.getShift().getShiftStart(),
						sa.getShift().getShiftTemplate().getStartTime(), sa.getShift().getId()))
				.limit(10).collect(Collectors.toList());

		return ResponseEntity.ok(Map.of("sampleKeys", keys));
	}
}
