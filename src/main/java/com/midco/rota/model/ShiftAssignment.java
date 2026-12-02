package com.midco.rota.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.optaplanner.core.api.domain.lookup.PlanningId;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.midco.rota.util.ShiftType;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.DiscriminatorColumn;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Inheritance;
import jakarta.persistence.InheritanceType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToOne;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import jakarta.persistence.Version;

/**
 * Base of the shift-assignment hierarchy (single-table inheritance on
 * {@code rota_shift_assignment}, discriminator column {@code assignment_type}).
 *
 * <p>Split into two planning entities so a follower (canonically a SLEEP_IN) can
 * carry a genuinely different planning role from work shifts:
 * <ul>
 *   <li>{@link WorkShiftAssignment} (DAY / LONG_DAY / WAKING_NIGHT / FLOATING) —
 *       {@code employee} is a genuine {@code @PlanningVariable}.</li>
 *   <li>{@link FollowerShiftAssignment} — {@code employee} is a
 *       {@code @ShadowVariable} that mirrors its paired leader continuously
 *       inside the solver (retires the post-solve SleepInPairingService).</li>
 * </ul>
 * The {@code employee} field lives in the subclasses (each maps the shared
 * {@code employee_id} column) with its own OptaPlanner annotation; the base only
 * declares the abstract accessors, so the ~40 constraints that call
 * {@code sa.getEmployee()} on {@code ShiftAssignment} are unchanged.
 */
@Entity(name = "rota_shift_assignment")
@Table(name = "rota_shift_assignment")
@Inheritance(strategy = InheritanceType.SINGLE_TABLE)
@DiscriminatorColumn(name = "assignment_type")
public abstract class ShiftAssignment {

	@Transient
	@PlanningId
	private String planningId;

	@OneToOne(cascade = CascadeType.PERSIST)
	private Shift shift;

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	/**
	 * Mapped to the shared {@code employee_id} column on the base so the two
	 * subclasses don't both map it (Hibernate forbids duplicate column mappings in
	 * single-table inheritance). The OptaPlanner role differs per subclass via the
	 * overridden {@link #getEmployee()} getter: genuine variable in
	 * {@link WorkShiftAssignment}, shadow in {@link FollowerShiftAssignment}.
	 */
	@ManyToOne
	@JoinColumn(name = "employee_id")
	private Employee employee;

	@ManyToOne
	@JoinColumn(name = "rota_id")
	@JsonIgnore
	private Rota rota;

	/**
	 * The employee who held this slot in the previous published period (one cycle
	 * back), set by the pre-solve continuity seeding. The "Continuity — keep carer
	 * in seeded slot" soft constraint penalises assigning anyone else, so the
	 * solver carries the prior period forward unless a change scores better. Null
	 * when there is no prior allocation for this slot. Not a planning variable.
	 */
	@Transient
	private Integer seededEmployeeId;

	/**
	 * The carer who held this slot last period when it was picked to change hands this period
	 * (variation, solver_tuning rotateCarryOverPct, V047). The "Rotated shift kept by the same
	 * carer" soft rule then penalises giving it back to them. Null otherwise. Not persisted.
	 */
	@Transient
	private Integer rotatedFromEmployeeId;

	@Transient
	private List<String> diagnosticReasons = new ArrayList<>();

	@Transient
	private List<String> unassignmentReasons = new ArrayList<>();

	@Column(name = "is_pinned")
	private boolean pinned = false;

	/** Solve-only lock (NOT persisted): for a CONTINUITY solve the seeded prior-period
	 *  assignments are pinned for the duration of the solve so the roster repeats, then
	 *  the saved rota carries no pins and stays fully editable. Transient, so it never
	 *  reaches the is_pinned column and is gone on reload. */
	@Transient
	private boolean seedLocked = false;

	@Version
	@Column(name = "version", nullable = false)
	private long version;

	/** True once the response-bound rules have hidden this slot from the mobile
	 *  Available list. Cleared on re-publish. */
	@Column(name = "withheld", nullable = false)
	private boolean withheld = false;

	/** True when this assignment's employee was set by approving a mobile shift
	 *  request (vs solver / manual). Cleared on any manual edit. Drives the
	 *  ViewSchedule highlight. */
	@Column(name = "filled_via_request", nullable = false)
	private boolean filledViaRequest = false;

	/**
	 * Solver pin: a genuine (persisted) pin or the transient CONTINUITY seed-lock.
	 * Honoured via {@code WorkShiftAssignment}'s {@code pinningFilter} — NOT FLOATING,
	 * which stays solver-assignable (it's filled last, not pinned). Same as
	 * {@link #isPinned()}.
	 */
	public boolean isSolverPinned() {
		return pinned || seedLocked;
	}

	/**
	 * A real pin (standing/template pin or this solve's lock) — what the rota screens show
	 * with a pin icon. FLOATING shifts used to report true here, so every floating shift with
	 * a carer showed as pinned with no pin behind it; callers that skip floating shifts
	 * (continuity seeding) now test {@link #isFloating()} themselves.
	 */
	public boolean isPinned() {
		return pinned || seedLocked;
	}

	/** FLOATING shift: filled last by the solver or grabbed on mobile; never carried over. */
	@JsonIgnore
	public boolean isFloating() {
		return shift != null && shift.getShiftTemplate() != null
				&& (shift.getShiftTemplate().getShiftType() == ShiftType.FLOATING
						|| "FLOATING".equals(shift.getShiftTemplate().getShiftTypeCode()));
	}

	protected ShiftAssignment() {
	}

	protected ShiftAssignment(Shift shift) {
		this.shift = shift;
		this.planningId = UUID.randomUUID().toString();
	}

	/**
	 * Overridden in the subclasses to carry the OptaPlanner role annotation
	 * (@PlanningVariable / @ShadowVariable); the backing field lives here on the
	 * base to keep a single {@code employee_id} column.
	 */
	public Employee getEmployee() {
		return employee;
	}

	public void setEmployee(Employee employee) {
		this.employee = employee;
	}

	public Integer getSeededEmployeeId() {
		return seededEmployeeId;
	}

	public void setSeededEmployeeId(Integer seededEmployeeId) {
		this.seededEmployeeId = seededEmployeeId;
	}

	public Integer getRotatedFromEmployeeId() {
		return rotatedFromEmployeeId;
	}

	public void setRotatedFromEmployeeId(Integer rotatedFromEmployeeId) {
		this.rotatedFromEmployeeId = rotatedFromEmployeeId;
	}

	public Shift getShift() {
		return shift;
	}

	public Long getId() {
		return id;
	}

	public void setId(Long id) {
		this.id = id;
	}

	public void setShift(Shift shift) {
		this.shift = shift;
	}

	@Override
	public String toString() {
		Employee employee = getEmployee();
		return shift.getShiftTemplate().getLocation() + " " + shift.getShiftTemplate().getShiftTypeCode() + " "
				+ shift.getShiftStart() + " " + shift.getShiftTemplate().getStartTime() + " -> "
				+ (employee == null ? "UNASSIGNED" : employee.toString());
	}

	@Override
	public boolean equals(Object o) {
		if (this == o)
			return true;
		if (o == null || !(o instanceof ShiftAssignment))
			return false;
		ShiftAssignment that = (ShiftAssignment) o;

		if (planningId != null && that.planningId != null) {
			return Objects.equals(planningId, that.planningId);
		}
		if (id != null && that.id != null) {
			return Objects.equals(id, that.id);
		}
		return false;
	}

	@Override
	public int hashCode() {
		if (planningId != null) {
			return Objects.hash(planningId);
		}
		return id != null ? Objects.hash(id) : 0;
	}

	public String getPlanningId() {
		return planningId;
	}

	public void setPlanningId(String planningId) {
		this.planningId = planningId;
	}

	public Rota getRota() {
		return rota;
	}

	public void setRota(Rota rota) {
		this.rota = rota;
	}

	public List<String> getDiagnosticReasons() {
		return diagnosticReasons;
	}

	public void setDiagnosticReasons(List<String> diagnosticReasons) {
		this.diagnosticReasons = diagnosticReasons;
	}

	public List<String> getUnassignmentReasons() {
		return unassignmentReasons;
	}

	public void setUnassignmentReasons(List<String> reasons) {
		this.unassignmentReasons = reasons;
	}

	public void setPinned(boolean pinned) {
		this.pinned = pinned;
	}

	public boolean isSeedLocked() {
		return seedLocked;
	}

	public void setSeedLocked(boolean seedLocked) {
		this.seedLocked = seedLocked;
	}

	public boolean isWithheld() {
		return withheld;
	}

	public void setWithheld(boolean withheld) {
		this.withheld = withheld;
	}

	public boolean isFilledViaRequest() {
		return filledViaRequest;
	}

	public void setFilledViaRequest(boolean filledViaRequest) {
		this.filledViaRequest = filledViaRequest;
	}
}
