package com.midco.rota.controller;

import java.util.List;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.midco.rota.dto.CarerWorkPattern.Line;
import com.midco.rota.service.WorkPatternEditService;

/** The Work Patterns screen: a region's carers with their patterns, and saving one carer's. */
@RestController
@RequestMapping("/api/work-patterns")
public class WorkPatternController {

	public record SaveRequest(List<Long> knownIds, List<Line> lines) {
	}

	private final WorkPatternEditService patterns;

	public WorkPatternController(WorkPatternEditService patterns) {
		this.patterns = patterns;
	}

	@GetMapping
	public ResponseEntity<?> list(@RequestParam String region) {
		return ResponseEntity.ok(Map.of("carers", patterns.list(region), "houses", patterns.houses(region)));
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
