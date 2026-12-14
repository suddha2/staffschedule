package com.midco.rota.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * Data-driven shift type: a label plus behaviour DEFAULTS a {@link ShiftTemplate}
 * inherits. Adding a new type is a row here — no code change. The actual behaviour
 * for a given service is set on the template when it's built (pairing, rate,
 * overrides); this row only supplies the sensible starting point.
 *
 * <p>Distinct from the legacy {@link com.midco.rota.util.ShiftType} enum, which is
 * being retired in favour of this table.
 */
@Entity
@Table(name = "shift_type")
public class ShiftTypeDef {

    @Id
    @Column(name = "code", length = 40)
    private String code;

    @Column(name = "display_name", length = 80, nullable = false)
    private String displayName;

    @Column(name = "active", nullable = false)
    private boolean active = true;

    @Column(name = "counts_toward_weekly_cap", nullable = false)
    private boolean countsTowardWeeklyCap = true;

    @Column(name = "counts_as_work", nullable = false)
    private boolean countsAsWork = true;

    @Column(name = "counts_as_location_coverage", nullable = false)
    private boolean countsAsLocationCoverage = true;

    @Column(name = "paid_hours", nullable = false)
    private boolean paidHours = true;

    @Column(name = "mineable", nullable = false)
    private boolean mineable = true;

    @Column(name = "default_rate_basis", length = 20, nullable = false)
    private String defaultRateBasis = "HOURLY";

    @Column(name = "default_is_follower", nullable = false)
    private boolean defaultIsFollower = false;

    @Column(name = "default_pairs_with", length = 40)
    private String defaultPairsWith;

    /** Flat rate override for this type (null = use the region/level rate card). */
    @Column(name = "rate", precision = 8, scale = 2)
    private java.math.BigDecimal rate;

    /** Skill/role required to work this type (null = none). Auto-applied to templates by the builder. */
    @Column(name = "required_skill", length = 40)
    private String requiredSkill;

    /** Max worked hours of this type per employee per day (null = no cap). */
    @Column(name = "max_hours_per_day")
    private Integer maxHoursPerDay;

    /** Max shifts of this type per employee per week (null = no cap). */
    @Column(name = "max_per_week")
    private Integer maxPerWeek;

    /** Least-favourable to assign: the solver penalises placing a carer on this type
     *  (e.g. FLOATING), using it only as a last resort. Tunable via the constraint weight. */
    @Column(name = "last_resort", nullable = false)
    private boolean lastResort = false;

    /** Templates of this type over 6 hours worked need a statutory break (V050); off where staff take compensatory rest. */
    @Column(name = "break_required", nullable = false)
    private boolean breakRequired = true;

    public ShiftTypeDef() {
    }

    public boolean isLastResort() { return lastResort; }
    public void setLastResort(boolean lastResort) { this.lastResort = lastResort; }

    public Integer getMaxHoursPerDay() { return maxHoursPerDay; }
    public void setMaxHoursPerDay(Integer maxHoursPerDay) { this.maxHoursPerDay = maxHoursPerDay; }

    public Integer getMaxPerWeek() { return maxPerWeek; }
    public void setMaxPerWeek(Integer maxPerWeek) { this.maxPerWeek = maxPerWeek; }

    public java.math.BigDecimal getRate() { return rate; }
    public void setRate(java.math.BigDecimal rate) { this.rate = rate; }

    public String getRequiredSkill() { return requiredSkill; }
    public void setRequiredSkill(String requiredSkill) { this.requiredSkill = requiredSkill; }

    public String getCode() { return code; }
    public void setCode(String code) { this.code = code; }

    public String getDisplayName() { return displayName; }
    public void setDisplayName(String displayName) { this.displayName = displayName; }

    public boolean isActive() { return active; }
    public void setActive(boolean active) { this.active = active; }

    public boolean isCountsTowardWeeklyCap() { return countsTowardWeeklyCap; }
    public void setCountsTowardWeeklyCap(boolean v) { this.countsTowardWeeklyCap = v; }

    public boolean isCountsAsWork() { return countsAsWork; }
    public void setCountsAsWork(boolean v) { this.countsAsWork = v; }

    public boolean isCountsAsLocationCoverage() { return countsAsLocationCoverage; }
    public void setCountsAsLocationCoverage(boolean v) { this.countsAsLocationCoverage = v; }

    public boolean isBreakRequired() { return breakRequired; }
    public void setBreakRequired(boolean v) { this.breakRequired = v; }

    public boolean isPaidHours() { return paidHours; }
    public void setPaidHours(boolean v) { this.paidHours = v; }

    public boolean isMineable() { return mineable; }
    public void setMineable(boolean v) { this.mineable = v; }

    public String getDefaultRateBasis() { return defaultRateBasis; }
    public void setDefaultRateBasis(String v) { this.defaultRateBasis = v; }

    public boolean isDefaultIsFollower() { return defaultIsFollower; }
    public void setDefaultIsFollower(boolean v) { this.defaultIsFollower = v; }

    public String getDefaultPairsWith() { return defaultPairsWith; }
    public void setDefaultPairsWith(String v) { this.defaultPairsWith = v; }
}
