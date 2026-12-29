package com.midco.rota.controller;

import java.util.List;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.midco.rota.dto.CarerWorkPattern.Line;
import com.midco.rota.service.PpShiftDownloadService;
import com.midco.rota.service.WorkPatternEditService;
import com.midco.rota.service.WorkPatternSuggestionService;

/** The Work Patterns screen: a region's carers with their patterns, and saving one carer's. */
@RestController
@RequestMapping("/api/work-patterns")
public class WorkPatternController {

	public record SaveRequest(List<Long> knownIds, List<Line> lines) {
	}

	private final WorkPatternEditService patterns;
	private final WorkPatternSuggestionService suggestions;
	private final PpShiftDownloadService downloads;

	public WorkPatternController(WorkPatternEditService patterns, WorkPatternSuggestionService suggestions,
			PpShiftDownloadService downloads) {
		this.patterns = patterns;
		this.suggestions = suggestions;
		this.downloads = downloads;
	}

	@GetMapping
	public ResponseEntity<?> list(@RequestParam String region) {
		return ResponseEntity.ok(Map.of("carers", patterns.list(region), "houses", patterns.houses(region),
				"peoplePlanner", downloads.status()));
	}

	/** Replaces the region's waiting suggestions with ones from the latest People Planner shifts. */
	@PreAuthorize("hasAnyRole('ADMIN','OPS_MANAGER')")
	@PostMapping("/suggest")
	public ResponseEntity<?> suggest(@RequestParam String region) {
		try {
			return ResponseEntity.ok(suggestions.suggest(region));
		} catch (IllegalArgumentException e) {
			return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
		}
	}

	@PreAuthorize("hasAnyRole('ADMIN','OPS_MANAGER')")
	@PutMapping("/{employeeId}")
	public ResponseEntity<?> save(@PathVariable int employeeId, @RequestBody SaveRequest body, Authentication auth) {
		try {
			return ResponseEntity.ok(patterns.save(employeeId, body.knownIds(), body.lines(), auth.getName()));
		} catch (IllegalArgumentException e) {
			return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
		}
	}
}
