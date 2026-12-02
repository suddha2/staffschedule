package staffschedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.DayOfWeek;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.midco.rota.dto.BulkUpdateRequest.TemplateFieldUpdates;
import com.midco.rota.model.ShiftTemplate;
import com.midco.rota.service.TemplateBulkEdit;

/**
 * Bulk edit, on Golders Rise's split floats (12:00-20:00 and 16:00-20:00 Tue-Fri): one part at a
 * time so each day shows once, never both parts set to the same times, and house / type editable.
 */
class TemplateBulkEditTest {

	private static ShiftTemplate tpl(DayOfWeek day, int fromH, int toH, boolean active) {
		ShiftTemplate t = new ShiftTemplate();
		t.setRegion("BARNET");
		t.setLocation("GOLDERS RISE");
		t.setShiftTypeCode("FLOATING");
		t.setDayOfWeek(day);
		t.setStartTime(LocalTime.of(fromH, 0));
		t.setEndTime(LocalTime.of(toH, 0));
		t.setEmpCount(1);
		t.setActive(active);
		return t;
	}

	private static List<ShiftTemplate> goldersFloats() {
		List<ShiftTemplate> all = new ArrayList<>();
		for (DayOfWeek d : List.of(DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)) {
			all.add(tpl(d, 12, 20, true));
			all.add(tpl(d, 16, 20, true));
		}
		all.add(tpl(DayOfWeek.SATURDAY, 12, 14, false)); // switched off
		return all;
	}

	@Test
	void onePartOfASplitShowsEachDayOnce() {
		List<ShiftTemplate> part = TemplateBulkEdit.cohort(goldersFloats(), LocalTime.of(12, 0), LocalTime.of(20, 0));
		assertEquals(4, part.size());
		assertEquals(4, part.stream().map(ShiftTemplate::getDayOfWeek).distinct().count());
		assertEquals(8, TemplateBulkEdit.cohort(goldersFloats(), null, null).size()); // inactive left out
	}

	@Test
	void aTimeChangeAcrossBothPartsIsRefused() {
		List<ShiftTemplate> both = TemplateBulkEdit.cohort(goldersFloats(), null, null);
		TemplateFieldUpdates u = new TemplateFieldUpdates();
		u.setStartTime(LocalTime.of(12, 0));
		u.setEndTime(LocalTime.of(20, 0));
		List<String> problems = TemplateBulkEdit.problems(both, u);
		assertEquals(1, problems.size());
		assertTrue(problems.get(0).contains("split shift"));
		// a change that leaves the times alone is fine across both parts
		TemplateFieldUpdates gender = new TemplateFieldUpdates();
		gender.setEmpCount(1);
		assertTrue(TemplateBulkEdit.problems(both, gender).isEmpty());
	}

	@Test
	void houseAndTypeChangeForEveryDayOfThePart() {
		List<ShiftTemplate> part = TemplateBulkEdit.cohort(goldersFloats(), LocalTime.of(12, 0), LocalTime.of(20, 0));
		TemplateFieldUpdates u = new TemplateFieldUpdates();
		u.setShiftType("DAY");
		u.setLocation("  3 HIGHFIELDS ");
		u.setBreakMinutes(20);
		assertTrue(TemplateBulkEdit.problems(part, u).isEmpty());
		TemplateBulkEdit.apply(part, u);
		assertTrue(part.stream().allMatch(t -> "DAY".equals(t.getShiftTypeCode())
				&& "3 HIGHFIELDS".equals(t.getLocation()) && t.getBreakMinutes() == 20
				&& t.getStartTime().equals(LocalTime.of(12, 0))));
	}
}
