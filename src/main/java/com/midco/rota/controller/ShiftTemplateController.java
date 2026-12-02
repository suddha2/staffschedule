package com.midco.rota.controller;

import java.time.DayOfWeek;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.midco.rota.RateTableProvider;
import com.midco.rota.dto.BulkUpdateRequest;
import com.midco.rota.dto.ShiftTemplateDTO;
import com.midco.rota.dto.ShiftTemplateBulkRequest;
import com.midco.rota.dto.ShiftTemplateRequest;
import com.midco.rota.model.ShiftTemplate;
import com.midco.rota.repository.ShiftTemplateRepository;
import com.midco.rota.service.ShiftTemplateRules;
import com.midco.rota.util.ShiftType;

@RestController
@RequestMapping("/api/shift-templates")
public class ShiftTemplateController {

	private final ShiftTemplateRepository shiftTemplateRepository;
	private final ShiftTemplateRules rules;

	public ShiftTemplateController(ShiftTemplateRepository shiftTemplateRepository, ShiftTemplateRules rules) {
		this.shiftTemplateRepository = shiftTemplateRepository;
		this.rules = rules;
	}

	/** 400 listing why the template(s) can't be saved. */
	private static ResponseEntity<Map<String, Object>> refused(List<String> problems) {
		return ResponseEntity.badRequest().body(Map.of(
				"error", problems.size() == 1 ? "This shift can't be saved: " + problems.get(0)
						: "This shift can't be saved. Fix these first:",
				"problems", problems));
	}

	/** Refuse and undo whatever this transaction has changed so far. */
	private static ResponseEntity<Map<String, Object>> refusedRollback(List<String> problems) {
		try {
			org.springframework.transaction.interceptor.TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
		} catch (org.springframework.transaction.NoTransactionException e) {
			// called outside a transaction (unit tests): nothing was saved to undo
		}
		return refused(problems);
	}

	// ========== CRUD Operations ==========

	/**
	 * GET all shift templates
	 */
	@GetMapping
	public ResponseEntity<List<ShiftTemplate>> getAllShiftTemplates(@RequestParam(required = false) Boolean active) {

		List<ShiftTemplate> templates;
		if (active != null && active) {
			templates = shiftTemplateRepository.findByActiveTrue();
		} else {
			templates = shiftTemplateRepository.findAll();
		}
		return ResponseEntity.ok(templates);
	}

	/**
	 * GET shift template by ID
	 */
	@GetMapping("/{id}")
	public ResponseEntity<ShiftTemplate> getShiftTemplateById(@PathVariable Integer id) {
		return shiftTemplateRepository.findById(id).map(ResponseEntity::ok).orElse(ResponseEntity.notFound().build());
	}

	/**
	 * POST - Create new shift template
	 */
	@PreAuthorize("hasAnyRole('ADMIN','OPS_MANAGER')")
	@PostMapping
	public ResponseEntity<?> createShiftTemplate(@RequestBody ShiftTemplateRequest request) {
		try {
			// Ensure id is null for new entity
			request.setId(null);

			// Set active to true if not specified
			if (!request.isActive()) {
				request.setActive(true);
			}

			// Dedup check up-front, BEFORE any insert, so a clash on day N doesn't
			// leave templates for days 1..N-1 already persisted. Strict equality
			// on the natural key including break window — same time with a
			// different break is the legitimate 2-carer pattern and is allowed.
			List<Map<String, Object>> conflicts = new ArrayList<>();
			for (DayOfWeek day : request.getDaysOfWeek()) {
				// Native query: enum params come in as their stringified name.
				List<ShiftTemplate> clashes = shiftTemplateRepository.findActiveDuplicates(
						request.getRegion(), request.getLocation(),
						day.name(),
						request.getShiftTypeCode(),
						request.getStartTime(), request.getEndTime(),
						request.getBreakMinutes(),
						null);
				if (!clashes.isEmpty()) {
					Map<String, Object> entry = new HashMap<>();
					entry.put("dayOfWeek", day.name());
					entry.put("conflictingTemplateId", clashes.get(0).getId());
					conflicts.add(entry);
				}
			}
			if (!conflicts.isEmpty()) {
				return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
						"error", "Active shift template(s) with the same slot and times already exist. " +
								"Edit those instead, or change a time / break to differentiate.",
						"conflicts", conflicts));
			}

			List<ShiftTemplate> created = new ArrayList<>();

			for (DayOfWeek day : request.getDaysOfWeek()) {
				ShiftTemplate template = new ShiftTemplate();
				template.setDayOfWeek(day);
				template.setStartTime(request.getStartTime());
				template.setEndTime(request.getEndTime());
				// Use the raw code, not the derived enum (null for new data-driven types).
				template.setShiftTypeCode(request.getShiftTypeCode());
				template.setRegion(request.getRegion());
				template.setActive(request.isActive());
				template.setBreakMinutes(request.getBreakMinutes());
				template.setEmpCount(request.getEmpCount());
				template.setGender(request.getGender());
				template.setLocation(request.getLocation());
				template.setRequiredGender(request.getRequiredGender());
				template.setRequiredSkills(request.getRequiredSkills());
				// Ensure the type's eligibility skill is present (e.g. SHIFT_LEAD).
				String typeSkill = com.midco.rota.opt.ShiftTypeMeta.requiredSkill(request.getShiftTypeCode());
				if (typeSkill != null && !typeSkill.isBlank()) {
					java.util.List<String> skills = new java.util.ArrayList<>();
					if (request.getRequiredSkills() != null) {
						skills.addAll(request.getRequiredSkills());
					}
					if (!skills.contains(typeSkill)) {
						skills.add(typeSkill);
					}
					template.setRequiredSkills(skills);
				}
				template.setPriority(request.getPriority());
				// Data-driven type config (rate override, pairing).
				template.setRate(request.getRate());
				template.setRateBasis(request.getRateBasis());
				template.setFollower(request.isFollower());
				template.setPairingMode(request.getPairingMode());
				template.setPairedWithTemplateId(request.getPairedWithTemplateId());
				// total_hours is worked out from the times and break when it is saved.

				created.add(template);
			}
			List<String> problems = rules.problems(created);
			if (!problems.isEmpty()) {
				return refused(problems);
			}
			created = shiftTemplateRepository.saveAll(created);

			return ResponseEntity.status(HttpStatus.CREATED).body(created);
		} catch (Exception e) {
			e.printStackTrace();
			return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
		}
	}

	/**
	 * Reconcile a whole service's templates to the grid's desired state: create
	 * newly-ticked (type, day) cells, update/reactivate existing ones, deactivate
	 * cells that were unticked. Only shift types present in the payload are touched.
	 * Rate + required_skills stay as they are (rate is the type's tag; skills are set
	 * elsewhere), so this is safe to run repeatedly.
	 */
	@PreAuthorize("hasAnyRole('ADMIN','OPS_MANAGER')")
	@PostMapping("/bulk")
	@org.springframework.transaction.annotation.Transactional
	public ResponseEntity<?> bulkSetTemplates(@RequestBody ShiftTemplateBulkRequest req) {
		if (req.getLocation() == null || req.getRegion() == null || req.getRows() == null) {
			return ResponseEntity.badRequest().body(Map.of("error", "location, region and rows are required"));
		}

		// Desired state: (code|DAY) -> row spec; and the set of types this grid covers.
		Map<String, ShiftTemplateBulkRequest.Row> desired = new HashMap<>();
		java.util.Set<String> codes = new java.util.HashSet<>();
		for (ShiftTemplateBulkRequest.Row row : req.getRows()) {
			if (row.getShiftType() == null) {
				continue;
			}
			codes.add(row.getShiftType());
			if (row.getDays() == null) {
				continue;
			}
			for (DayOfWeek d : row.getDays()) {
				desired.put(row.getShiftType() + "|" + d.name(), row);
			}
		}

		List<ShiftTemplate> existing = shiftTemplateRepository.findByLocation(req.getLocation());
		List<ShiftTemplate> toSave = new ArrayList<>();
		java.util.Set<String> matched = new java.util.HashSet<>();
		int created = 0, updated = 0, deactivated = 0;

		for (ShiftTemplate t : existing) {
			if (t.getShiftTypeCode() == null || t.getDayOfWeek() == null
					|| !codes.contains(t.getShiftTypeCode())) {
				continue; // type not shown in this grid — leave untouched
			}
			String key = t.getShiftTypeCode() + "|" + t.getDayOfWeek().name();
			ShiftTemplateBulkRequest.Row row = desired.get(key);
			if (row != null && !matched.contains(key)) {
				applyRow(t, row);
				t.setActive(true);
				toSave.add(t);
				matched.add(key);
				updated++;
			} else if (row == null && t.isActive()) {
				t.setActive(false); // unticked -> deactivate (reversible, no FK issues)
				toSave.add(t);
				deactivated++;
			}
		}

		for (Map.Entry<String, ShiftTemplateBulkRequest.Row> e : desired.entrySet()) {
			if (matched.contains(e.getKey())) {
				continue;
			}
			DayOfWeek day = DayOfWeek.valueOf(e.getKey().substring(e.getKey().indexOf('|') + 1));
			ShiftTemplate t = new ShiftTemplate();
			t.setLocation(req.getLocation());
			t.setRegion(req.getRegion());
			t.setDayOfWeek(day);
			t.setActive(true);
			applyRow(t, e.getValue());
			toSave.add(t);
			created++;
		}

		List<String> problems = rules.problems(toSave);
		if (!problems.isEmpty()) {
			return refusedRollback(problems); // existing rows were changed in place above
		}
		shiftTemplateRepository.saveAll(toSave);
		return ResponseEntity.ok(Map.of("created", created, "updated", updated, "deactivated", deactivated));
	}

	private void applyRow(ShiftTemplate t, ShiftTemplateBulkRequest.Row row) {
		t.setShiftTypeCode(row.getShiftType());
		t.setStartTime(row.getStartTime());
		t.setEndTime(row.getEndTime());
		t.setEmpCount(row.getEmpCount() == null ? 1 : row.getEmpCount());
		// Sleep-in staffing (own carer vs same carer as the long day) only means anything
		// for follower types; other rows leave the template's setting alone.
		if (com.midco.rota.opt.ShiftTypeMeta.isFollower(row.getShiftType())) {
			t.setPairingMode(row.getPairingMode());
		}
		// Break in minutes; a row that doesn't send one keeps the template's own.
		if (row.getBreakMinutes() != null) {
			t.setBreakMinutes(row.getBreakMinutes());
		}
		// Auto-tag the type's eligibility skill (e.g. SHIFT_LEAD) so it's lead-only without
		// hand-editing. Types with no required_skill leave existing skills untouched.
		if (row.getRequiredGender() != null) {
			t.setRequiredGender(row.getRequiredGender());
		}
		String reqSkill = com.midco.rota.opt.ShiftTypeMeta.requiredSkill(row.getShiftType());
		if (row.getRequiredSkills() != null) {
			// Skills chosen in the grid, plus the type's own eligibility skill (e.g. SHIFT_LEAD).
			java.util.List<String> skills = new java.util.ArrayList<>();
			for (String s : row.getRequiredSkills()) {
				if (s != null && !s.isBlank() && skills.stream().noneMatch(x -> x.equalsIgnoreCase(s.trim()))) {
					skills.add(s.trim());
				}
			}
			if (reqSkill != null && !reqSkill.isBlank() && skills.stream().noneMatch(x -> x.equalsIgnoreCase(reqSkill))) {
				skills.add(reqSkill);
			}
			t.setRequiredSkills(skills);
		} else if (reqSkill != null && !reqSkill.isBlank()) {
			t.setRequiredSkills(java.util.List.of(reqSkill));
		}
	}

	/**
	 * PUT - Update existing shift template
	 */
	@PreAuthorize("hasAnyRole('ADMIN','OPS_MANAGER')")
	@PutMapping("/{id}")
	public ResponseEntity<?> updateShiftTemplate(@PathVariable Integer id,
			@RequestBody ShiftTemplate shiftTemplateDetails) {

		return shiftTemplateRepository.findById(id).map(template -> {
			// Dedup check BEFORE mutating: would the saved tuple clash with
			// another active template? Excludes this same row from the check.
			// Strict natural-key equality (region, location, day, type, times,
			// breaks) — same time with a different break is the legitimate
			// 2-carer pattern and is allowed through.
			List<ShiftTemplate> clashes = shiftTemplateRepository.findActiveDuplicates(
					shiftTemplateDetails.getRegion(), shiftTemplateDetails.getLocation(),
					shiftTemplateDetails.getDayOfWeek() != null ? shiftTemplateDetails.getDayOfWeek().name() : null,
					shiftTemplateDetails.getShiftTypeCode(),
					shiftTemplateDetails.getStartTime(), shiftTemplateDetails.getEndTime(),
					shiftTemplateDetails.getBreakMinutes(),
					id);
			if (!clashes.isEmpty()) {
				return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
						"error", "An active shift template with the same slot and times already exists. " +
								"Edit that template instead, or change a time / break to differentiate.",
						"conflictingTemplateId", clashes.get(0).getId()));
			}
			// Checked on the incoming values, before the stored template is touched.
			List<String> problems = rules.problems(shiftTemplateDetails);
			if (!problems.isEmpty()) {
				return refused(problems);
			}

			// Update all fields
			template.setLocation(shiftTemplateDetails.getLocation());
			template.setRegion(shiftTemplateDetails.getRegion());
			template.setShiftTypeCode(shiftTemplateDetails.getShiftTypeCode());
			template.setDayOfWeek(shiftTemplateDetails.getDayOfWeek());
			template.setStartTime(shiftTemplateDetails.getStartTime());
			template.setEndTime(shiftTemplateDetails.getEndTime());
			template.setBreakMinutes(shiftTemplateDetails.getBreakMinutes());
			template.setRequiredGender(shiftTemplateDetails.getRequiredGender());
			template.setRequiredSkills(shiftTemplateDetails.getRequiredSkills());
			template.setPairingMode(shiftTemplateDetails.getPairingMode());
			template.setEmpCount(shiftTemplateDetails.getEmpCount());
			template.setPriority(shiftTemplateDetails.getPriority());
			template.setActive(shiftTemplateDetails.isActive());

			ShiftTemplate updatedTemplate = shiftTemplateRepository.save(template);
			return ResponseEntity.ok(updatedTemplate);
		}).orElse(ResponseEntity.notFound().build());
	}

	/**
	 * DELETE - Delete shift template
	 */
	@PreAuthorize("hasAnyRole('ADMIN','OPS_MANAGER')")
	@DeleteMapping("/{id}")
	public ResponseEntity<Void> deleteShiftTemplate(@PathVariable Integer id) {
		return shiftTemplateRepository.findById(id).map(template -> {
			shiftTemplateRepository.delete(template);
			return ResponseEntity.noContent().<Void>build();
		}).orElse(ResponseEntity.notFound().build());
	}

	/**
	 * PATCH - Toggle active status
	 */
	@PreAuthorize("hasAnyRole('ADMIN','OPS_MANAGER')")
	@PatchMapping("/{id}/toggle-active")
	@org.springframework.transaction.annotation.Transactional
	public ResponseEntity<?> toggleActive(@PathVariable Integer id) {
		return shiftTemplateRepository.findById(id).<ResponseEntity<?>>map(template -> {
			template.setActive(!template.isActive());
			// Switching off is always allowed; switching on must pass the save checks.
			List<String> problems = rules.problems(template);
			if (!problems.isEmpty()) {
				return refusedRollback(problems);
			}
			ShiftTemplate updated = shiftTemplateRepository.save(template);
			return ResponseEntity.ok(updated);
		}).orElse(ResponseEntity.notFound().build());
	}


	// ========== Query Operations ==========

	/**
	 * GET shift templates by region
	 */
	@GetMapping("/by-region/{region}")
	public ResponseEntity<List<ShiftTemplate>> getShiftTemplatesByRegion(@PathVariable String region,
			@RequestParam(required = false, defaultValue = "true") Boolean active) {

		List<ShiftTemplate> templates;
		if (active) {
			templates = shiftTemplateRepository.findByRegionAndActiveTrue(region);
		} else {
			templates = shiftTemplateRepository.findByRegion(region);
		}
		return ResponseEntity.ok(templates);
	}

	/**
	 * GET shift templates by location (service)
	 */
	@GetMapping("/by-location/{location}")
	public ResponseEntity<List<ShiftTemplate>> getShiftTemplatesByLocation(@PathVariable String location,
			@RequestParam(required = false, defaultValue = "true") Boolean active) {

		List<ShiftTemplate> templates;
		if (active) {
			templates = shiftTemplateRepository.findByLocationAndActiveTrue(location);
		} else {
			templates = shiftTemplateRepository.findByLocation(location);
		}
		return ResponseEntity.ok(templates);
	}

	/**
	 * GET shift templates by day of week
	 */
	@GetMapping("/by-day/{dayOfWeek}")
	public ResponseEntity<List<ShiftTemplate>> getShiftTemplatesByDay(@PathVariable DayOfWeek dayOfWeek) {

		List<ShiftTemplate> templates = shiftTemplateRepository.findByDayOfWeek(dayOfWeek);
		return ResponseEntity.ok(templates);
	}

	/**
	 * GET shift templates by shift type
	 */
	@GetMapping("/by-shift-type/{shiftType}")
	public ResponseEntity<List<ShiftTemplate>> getShiftTemplatesByShiftType(@PathVariable ShiftType shiftType) {

		List<ShiftTemplate> templates = shiftTemplateRepository.findByShiftType(shiftType);
		return ResponseEntity.ok(templates);
	}

	/**
	 * GET all distinct regions
	 */
	@org.springframework.beans.factory.annotation.Autowired
	private com.midco.rota.repository.RegionRepository regionRepository;

	// Regions from the region master (V021): operating regions (distinct staffrota_region).
	@GetMapping("/regions")
	public ResponseEntity<List<String>> getAllRegions() {
		List<String> regions = regionRepository.findOperatingRegions();
		return ResponseEntity.ok(regions);
	}

	/**
	 * GET all locations for a region
	 */
	@org.springframework.beans.factory.annotation.Autowired
	private com.midco.rota.repository.ServiceLocationRepository serviceLocationRepository;

	// Locations from the service_location master (V021/V022), filtered by operating region.
	@GetMapping("/regions/{region}/locations")
	public ResponseEntity<List<String>> getLocationsByRegion(@PathVariable String region) {
		List<String> locations = serviceLocationRepository.findServiceNamesByStaffrotaRegion(region);
		return ResponseEntity.ok(locations);
	}

	// The same locations for a dropdown: services with flats grouped, flats before the whole service.
	@GetMapping("/regions/{region}/location-options")
	public ResponseEntity<List<com.midco.rota.dto.LocationOption>> getLocationOptions(@PathVariable String region) {
		return ResponseEntity.ok(com.midco.rota.dto.LocationOption
				.from(serviceLocationRepository.findByStaffrotaRegionAndActiveTrueOrderByNameAsc(region)));
	}

	/**
	 * GET templates ordered by priority
	 */
	@GetMapping("/by-priority")
	public ResponseEntity<List<ShiftTemplate>> getShiftTemplatesByPriority(
			@RequestParam(required = false) String region) {

		List<ShiftTemplate> templates;
		if (region != null && !region.isEmpty()) {
			templates = shiftTemplateRepository.findByRegionAndActiveTrueOrderByPriorityAsc(region);
		} else {
			templates = shiftTemplateRepository.findByActiveTrueOrderByPriorityAsc();
		}
		return ResponseEntity.ok(templates);
	}

	/**
	 * Bulk-propagate non-key field changes across every active template that
	 * shares (region, location, shiftType). Used by the admin form's "Bulk Edit
	 * Mode" — e.g. shift the daily break window from 13:00 to 14:00 for all 7
	 * days of a location's DAY templates in one call.
	 *
	 * <p>Cohort selection is the <i>existing</i> shift type — bulk update never
	 * changes type (the FE locks that dropdown in bulk mode). Each field in the
	 * {@code updates} block is null-safe: a null means "leave this field alone",
	 * a non-null value is applied to every matched template.
	 */
	@PreAuthorize("hasAnyRole('ADMIN','OPS_MANAGER')")
	@PutMapping("/bulk-update")
	@org.springframework.transaction.annotation.Transactional
	public ResponseEntity<?> bulkUpdate(@RequestBody BulkUpdateRequest request) {
		if (request == null || request.getLocation() == null || request.getShiftType() == null
				|| request.getRegion() == null) {
			return ResponseEntity.badRequest().body(Map.of(
					"error", "location, shiftType and region are required"));
		}
		BulkUpdateRequest.TemplateFieldUpdates u = request.getUpdates();
		if (u == null) {
			return ResponseEntity.badRequest().body(Map.of(
					"error", "updates block is required"));
		}

		// Only ACTIVE rows participate (inactive templates are operationally dead and a bulk
		// update must not revive them), narrowed to one part of a split shift when its times
		// are given, so each day appears once.
		List<ShiftTemplate> templates = com.midco.rota.service.TemplateBulkEdit.cohort(
				shiftTemplateRepository.findByLocationAndShiftTypeCodeAndRegion(
						request.getLocation(), request.getShiftType(), request.getRegion()),
				request.getStartTime(), request.getEndTime());

		// Checked before anything changes: a time change across both parts of a split shift
		// would give them the same times; an unknown shift type can't be saved.
		List<String> refusals = com.midco.rota.service.TemplateBulkEdit.problems(templates, u);
		if (!refusals.isEmpty()) {
			return refused(refusals);
		}

		// Apply each field only when the request supplied a non-null value (a null-everything
		// body once deactivated and time-cleared a whole cohort). House and type can change.
		com.midco.rota.service.TemplateBulkEdit.apply(templates, u);

		List<String> problems = rules.problems(templates);
		if (!problems.isEmpty()) {
			return refusedRollback(problems);
		}
		// A new house, type or time must not land on top of an existing active template.
		for (ShiftTemplate t : templates) {
			List<ShiftTemplate> clashes = shiftTemplateRepository.findActiveDuplicates(t.getRegion(), t.getLocation(),
					t.getDayOfWeek() != null ? t.getDayOfWeek().name() : null, t.getShiftTypeCode(),
					t.getStartTime(), t.getEndTime(), t.getBreakMinutes(), t.getId());
			if (!clashes.isEmpty()) {
				return refusedRollback(List.of("An active " + t.getShiftTypeCode() + " template at " + t.getLocation()
						+ " on " + t.getDayOfWeek() + " already has these times and break (template "
						+ clashes.get(0).getId() + "). Edit or switch off that one first."));
			}
		}
		shiftTemplateRepository.saveAll(templates);

		return ResponseEntity.ok(Map.of(
				"updated", templates.size(),
				"message", templates.size() + " templates updated"));
	}

	/**
	 * The bulk-edit cohort: active templates of this house and type, one part of a split shift
	 * when {@code startTime}/{@code endTime} are given (so each day shows once).
	 */
	@GetMapping("/match")
	public ResponseEntity<List<ShiftTemplateDTO>> getMatchingTemplates(@RequestParam String location,
			@RequestParam String shiftType, @RequestParam String region,
			@RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.TIME) java.time.LocalTime startTime,
			@RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.TIME) java.time.LocalTime endTime) {

		List<ShiftTemplate> templates = com.midco.rota.service.TemplateBulkEdit.cohort(
				shiftTemplateRepository.findByLocationAndShiftTypeCodeAndRegion(location, shiftType, region),
				startTime, endTime);

		// Convert to DTOs
		List<ShiftTemplateDTO> dtos = templates.stream().map(this::convertToDTO)
				.sorted(Comparator.comparing(ShiftTemplateDTO::getDayOfWeek)) // Sort by day
				.collect(Collectors.toList());

		return ResponseEntity.ok(dtos);
	}

	private ShiftTemplateDTO convertToDTO(ShiftTemplate template) {
		ShiftTemplateDTO dto = new ShiftTemplateDTO();
		dto.setId(template.getId());
		dto.setLocation(template.getLocation());
		dto.setRegion(template.getRegion());
		dto.setShiftType(template.getShiftTypeCode());
		dto.setDayOfWeek(template.getDayOfWeek());
		dto.setStartTime(template.getStartTime());
		dto.setEndTime(template.getEndTime());
		dto.setBreakMinutes(template.getBreakMinutes());
		dto.setTotalHours(template.getTotalHours());
		dto.setRequiredGender(template.getRequiredGender());
		dto.setRequiredSkills(template.getRequiredSkills());
		dto.setEmpCount(template.getEmpCount());
		dto.setPriority(template.getPriority());
		dto.setActive(template.isActive());
		return dto;
	}
}