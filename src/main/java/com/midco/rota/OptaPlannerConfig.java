package com.midco.rota;

import org.optaplanner.core.api.score.ScoreManager;
import org.optaplanner.core.api.score.buildin.hardsoftlong.HardSoftLongScore;
import org.optaplanner.core.api.solver.SolverFactory;
import org.optaplanner.core.api.solver.SolverManager;
import org.optaplanner.core.config.constructionheuristic.ConstructionHeuristicPhaseConfig;
import org.optaplanner.core.config.constructionheuristic.placer.QueuedEntityPlacerConfig;
import org.optaplanner.core.config.heuristic.selector.entity.EntitySelectorConfig;
import org.optaplanner.core.config.localsearch.LocalSearchPhaseConfig;
import org.optaplanner.core.config.localsearch.decider.acceptor.LocalSearchAcceptorConfig;
import org.optaplanner.core.config.localsearch.decider.forager.LocalSearchForagerConfig;
import org.optaplanner.core.config.solver.SolverConfig;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.midco.rota.model.Rota;
import com.midco.rota.model.WorkShiftAssignment;

/**
 * Explicit OptaPlanner beans for the batch solve path.
 *
 * <p>OptaPlanner 10's Spring Boot starter auto-configuration does not reliably
 * register the {@code SolverConfig} / {@code SolverManager} / {@code ScoreManager}
 * beans in this project (the context failed to start with "No qualifying bean of
 * type SolverConfig/ScoreManager"), and its benchmark auto-config additionally
 * demands a {@code SolverConfig} bean. Both auto-configs are excluded on
 * {@link RotaServiceApplication}; we build the beans here directly from
 * {@code solverConfig.xml} — the same pattern used for the live solver in
 * {@link LiveSolverConfiguration}.
 *
 * <p>The batch manager keeps the bean name {@code solverManager} so existing
 * injections resolve to it; the live one stays {@code liveSolverManager}. CONTINUITY
 * solves run on a third, {@code continuitySolverManager} (see {@link #continuitySolverConfig()}).
 */
@Configuration
public class OptaPlannerConfig {

	private static SolverFactory<Rota> batchSolverFactory() {
		return SolverFactory.create(SolverConfig.createFromXmlResource("solverConfig.xml"));
	}

	/**
	 * The batch config with a simulated-annealing search, for CONTINUITY solves only.
	 *
	 * <p>CONTINUITY's large pattern weights leave the default late-acceptance search stuck near
	 * its first fill. Over all eight regions (2026-12-22, 300 s, one run each) this search filled
	 * 7,353 shifts against 7,248 and never fewer in any region, with 0 hard broken and a similar
	 * match to People Planner. The starting temperature suits CONTINUITY's weights: on SPREAD the
	 * same value never improved on the first fill, so SPREAD and FRESH keep the default search.
	 *
	 * <p>Keep the 120 s unimproved limit: annealing cools on whichever limit is nearer, so that
	 * limit drives the cooling. Without it Northants and Kent never beat their first fill, even in
	 * 600 s. Lower starting temperatures (2026-12-23): 100,000 barely moves (Kent 1,111 filled
	 * against 1,166); 300,000 fills 1 to 7 more in Northants, Barnet and Hertfordshire but 37 fewer
	 * in Kent.
	 */
	public static SolverConfig continuitySolverConfig() {
		SolverConfig config = SolverConfig.createFromXmlResource("solverConfig.xml");

		// The placer OptaPlanner builds itself when no phase is configured. A bare construction
		// heuristic sorts shifts by difficulty instead, which gives a different first rota.
		ConstructionHeuristicPhaseConfig firstFill = new ConstructionHeuristicPhaseConfig();
		firstFill.setEntityPlacerConfig(new QueuedEntityPlacerConfig()
				.withEntitySelectorConfig(new EntitySelectorConfig()
						.withId(WorkShiftAssignment.class.getName())
						.withEntityClass(WorkShiftAssignment.class)));

		LocalSearchPhaseConfig search = new LocalSearchPhaseConfig()
				.withAcceptorConfig(new LocalSearchAcceptorConfig()
						.withSimulatedAnnealingStartingTemperature("0hard/1000000soft"))
				.withForagerConfig(new LocalSearchForagerConfig().withAcceptedCountLimit(1));

		return config.withPhases(firstFill, search);
	}

	@Bean
	public SolverManager<Rota, Long> solverManager() {
		return SolverManager.create(batchSolverFactory());
	}

	/** Batch solver for {@link com.midco.rota.opt.SolveProfile#CONTINUITY} requests. */
	@Bean
	public SolverManager<Rota, Long> continuitySolverManager() {
		return SolverManager.create(SolverFactory.<Rota>create(continuitySolverConfig()));
	}

	@Bean
	public ScoreManager<Rota, HardSoftLongScore> scoreManager() {
		return ScoreManager.create(batchSolverFactory());
	}
}
