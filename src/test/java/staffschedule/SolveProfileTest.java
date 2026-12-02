package staffschedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.midco.rota.opt.SolveProfile;

/** The "Fresh start" option: Spread's weights with no carry-over from the last period. */
class SolveProfileTest {

	@Test
	void freshStartSkipsTheCarryOverAndTheOthersKeepIt() {
		assertFalse(SolveProfile.FRESH.carriesOver());
		assertTrue(SolveProfile.SPREAD.carriesOver());
		assertTrue(SolveProfile.CONTINUITY.carriesOver());
	}

	@Test
	void freshStartWeighsLikeSpread() {
		assertEquals(SolveProfile.SPREAD.weightOverrides(), SolveProfile.FRESH.weightOverrides());
	}

	@Test
	void freshIsReadFromTheRequestAndUnknownStillMeansSpread() {
		assertEquals(SolveProfile.FRESH, SolveProfile.fromString(" fresh "));
		assertEquals(SolveProfile.SPREAD, SolveProfile.fromString("NO_SUCH_MODE"));
		assertEquals(SolveProfile.SPREAD, SolveProfile.fromString(null));
	}
}
