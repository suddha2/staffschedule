package staffschedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.function.Consumer;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.optaplanner.core.config.solver.EnvironmentMode;
import org.optaplanner.core.config.solver.SolverConfig;
import org.optaplanner.core.api.solver.SolverManager;
import org.optaplanner.core.api.solver.SolverStatus;
import org.optaplanner.core.config.localsearch.LocalSearchPhaseConfig;

import com.midco.rota.OptaPlannerConfig;
import com.midco.rota.model.DeferredSolveRequest;
import com.midco.rota.model.Rota;
import com.midco.rota.service.SolverService;

/**
 * Pins down what the solver configs actually do. The batch and live XML configs run
 * OptaPlanner's default phases; CONTINUITY solves use simulated annealing (benchmarked over
 * all regions on 2026-12-22). If you change phases on purpose, re-run that comparison first.
 */
class SolverConfigParseTest {

	@Test
	void batchConfigUsesDefaultPhases() {
		SolverConfig cfg = SolverConfig.createFromXmlResource("solverConfig.xml");
		assertNull(cfg.getPhaseConfigList(), "no custom phases: OptaPlanner defaults");
		assertEquals(EnvironmentMode.REPRODUCIBLE, cfg.getEnvironmentMode());
		assertEquals(300L, cfg.getTerminationConfig().getSecondsSpentLimit());
		assertEquals(120L, cfg.getTerminationConfig().getUnimprovedSecondsSpentLimit());
	}

	@Test
	void continuityConfigUsesSimulatedAnnealingWithTheSameLimits() {
		SolverConfig cfg = OptaPlannerConfig.continuitySolverConfig();
		assertEquals(2, cfg.getPhaseConfigList().size());
		LocalSearchPhaseConfig search = assertInstanceOf(LocalSearchPhaseConfig.class, cfg.getPhaseConfigList().get(1));
		assertEquals("0hard/1000000soft", search.getAcceptorConfig().getSimulatedAnnealingStartingTemperature());
		assertEquals(1, search.getForagerConfig().getAcceptedCountLimit());
		assertEquals(300L, cfg.getTerminationConfig().getSecondsSpentLimit());
		assertEquals(120L, cfg.getTerminationConfig().getUnimprovedSecondsSpentLimit());
		try (SolverManager<Rota, Long> manager = new OptaPlannerConfig().continuitySolverManager()) {
			assertNotNull(manager);
		}
	}

	@Test
	void onlyContinuityRequestsUseTheContinuitySolver() {
		assertUsesContinuitySolver("CONTINUITY", true);
		assertUsesContinuitySolver("SPREAD", false);
		assertUsesContinuitySolver("FRESH", false);
		assertUsesContinuitySolver(null, false);
	}

	@Test
	void statusIsReportedFromEitherSolver() {
		SolverManager<Rota, Long> batch = manager();
		SolverManager<Rota, Long> continuity = manager();
		when(batch.getSolverStatus(any())).thenReturn(SolverStatus.NOT_SOLVING);
		when(continuity.getSolverStatus(any())).thenReturn(SolverStatus.NOT_SOLVING);
		when(batch.getSolverStatus(1L)).thenReturn(SolverStatus.SOLVING_ACTIVE);
		when(continuity.getSolverStatus(2L)).thenReturn(SolverStatus.SOLVING_SCHEDULED);
		SolverService service = service(batch, continuity);
		assertSame(SolverStatus.SOLVING_ACTIVE, service.getSolverStatus(1L));
		assertSame(SolverStatus.SOLVING_SCHEDULED, service.getSolverStatus(2L));
		assertSame(SolverStatus.NOT_SOLVING, service.getSolverStatus(3L));
	}

	private static void assertUsesContinuitySolver(String profile, boolean expected) {
		SolverManager<Rota, Long> batch = manager();
		SolverManager<Rota, Long> continuity = manager();
		DeferredSolveRequest request = new DeferredSolveRequest();
		request.setProfile(profile);
		service(batch, continuity).solveAsync(mock(Rota.class), 7L, request);
		verify(expected ? continuity : batch).solve(eq(7L), SolverConfigParseTest.<Function<Long, Rota>>anyArg(),
				SolverConfigParseTest.<Consumer<Rota>>anyArg());
		verifyNoInteractions(expected ? batch : continuity);
	}

	private static <T> T anyArg() {
		return any();
	}

	@SuppressWarnings("unchecked")
	private static SolverManager<Rota, Long> manager() {
		return mock(SolverManager.class);
	}

	private static SolverService service(SolverManager<Rota, Long> batch, SolverManager<Rota, Long> continuity) {
		return new SolverService(batch, continuity, null, null, null, null, null);
	}

	@Test
	void liveConfigUsesDefaultPhases() {
		SolverConfig cfg = SolverConfig.createFromXmlResource("liveSolverConfig.xml");
		assertNull(cfg.getPhaseConfigList(), "no custom phases: OptaPlanner defaults");
		assertEquals(Boolean.TRUE, cfg.getDaemon());
	}
}
