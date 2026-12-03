package com.gpr.payroll.entity;

import com.gpr.kernel.entity.Auditable;
import com.gpr.payroll.enums.AdjustmentStatus;
import com.gpr.payroll.enums.AdjustmentType;
import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import lombok.*;
import lombok.experimental.SuperBuilder;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.TenantId;
import org.hibernate.type.SqlTypes;

/**
 * A one-off amount added to or taken off an employee's pay, outside their contract and the
 * position's configured allowances/deductions.
 *
 * <p>This exists because every decision that owed someone money previously dead-ended: approving a
 * salary dispute recorded the outcome and changed nobody's pay. An adjustment is the rail that
 * carries such a decision into a payslip — and the same rail will serve expense reimbursement and
 * ad-hoc bonuses.
 *
 * <p>Owned by wos-payroll rather than wos-hr because the payslip builder is what consumes it, and
 * because it must outlive the thing that caused it: a dispute can be closed, an expense report
 * archived, while the money is still owed. {@code sourceType}/{@code sourceId} point back at the
 * cause as a bare id (no FK — the source lives in another service's tables), so a dispute cannot be
 * approved twice into two payments.
 *
 * <p>No target run is chosen on creation. {@code payrollPeriod} on a dispute is free text and the
 * period being corrected is usually already closed, so an adjustment waits as {@link
 * AdjustmentStatus#APPROVED} until the next run covering that employee picks it up. Whoever runs
 * payroll next pays it; nobody has to remember to re-target it.
 */
@Entity
@Table(
        name = "salary_adjustments",
        indexes = {
                @Index(name = "idx_sa_company_status", columnList = "company_id,status"),
                @Index(name = "idx_sa_company_user", columnList = "company_id,user_id"),
                // How the run picks up work: every approved adjustment for the employees in scope.
                @Index(name = "idx_sa_pickup", columnList = "company_id,status,user_id")
        },
        uniqueConstraints = @UniqueConstraint(
                name = "uq_sa_source",
                columnNames = {"company_id", "source_type", "source_id"})
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@SuperBuilder
public class SalaryAdjustment extends Auditable {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * Guards against two admins voiding/posting the same adjustment at once. {@code default 0}
     * backfills existing rows when {@code ddl-auto=update} adds the column.
     */
    @Version
    @Column(nullable = false, columnDefinition = "bigint default 0")
    private Long version;

    @TenantId
    @Column(name = "company_id", nullable = false)
    private Long companyId;

    /** Identity id of the employee being paid or charged. */
    @Column(name = "user_id", nullable = false)
    private Long userId;

    /**
     * The type, when the adjustment has exactly one part. Null for a mixed one — several parts of
     * differing direction have no single type, and the parts carry their own.
     */
    @Enumerated(EnumType.STRING)
    @Column(length = 24)
    private AdjustmentType type;

    /**
     * The net effect on pay, signed: positive adds, negative takes away.
     *
     * <p>Signed because a mixed adjustment (a raise on basic, a cut to an allowance) has no single
     * direction to read off {@link #type}. Kept as a stored column rather than derived on read so
     * the list can sort and total on it in the database.
     *
     * <p>Rows written before adjustments had parts hold an <em>unsigned</em> amount with the
     * direction on {@link #type}; {@link #netAmount()} reads both shapes.
     */
    @Column(nullable = false, precision = 15, scale = 2)
    private BigDecimal amount;

    /**
     * The parts this adjustment is made of — one per pay line it touches.
     *
     * <p>Empty on rows written before adjustments had parts. {@link #effectiveLines()} presents
     * those as the single part they always were, so nothing else needs to know which shape a row
     * is in.
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "lines_json", columnDefinition = "jsonb")
    private List<AdjustmentLine> lines;

    /** What the whole adjustment is for — the heading over its parts. */
    @Column(nullable = false, length = 200)
    private String reason;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private AdjustmentStatus status;

    /**
     * What caused this, for traceability and to stop a double payout: {@code SALARY_DISPUTE},
     * {@code EXPENSE_REPORT}, or {@code MANUAL} for one an admin entered directly. With
     * {@link #sourceId} it carries a unique constraint, so re-approving the same dispute cannot
     * create a second adjustment.
     */
    @Column(name = "source_type", nullable = false, length = 32)
    @Builder.Default
    private String sourceType = "MANUAL";

    /**
     * Id of the source record in its own service's table — a bare id, no FK, since it lives outside
     * wos-payroll. Null for a MANUAL adjustment; the unique constraint tolerates that because
     * Postgres treats NULLs as distinct, so manual rows never collide.
     */
    @Column(name = "source_id")
    private Long sourceId;

    /** The run that carried it. Null until posted. */
    @Column(name = "payroll_run_id")
    private Long payrollRunId;

    /** The payslip it landed on, for jumping straight to the proof it was paid. Null until posted. */
    @Column(name = "payslip_id")
    private Long payslipId;

    @Column(name = "posted_at")
    private LocalDateTime postedAt;

    /** Identity id of whoever agreed to it, or turned it down. Null until decided. */
    @Column(name = "approved_by_user_id")
    private Long approvedByUserId;

    @Column(name = "approved_at")
    private LocalDateTime approvedAt;

    /** The approver's note. Required on a rejection — "no" without a reason cannot be acted on. */
    @Column(name = "decision_note", length = 2000)
    private String decisionNote;

    /** Identity id of whoever created it — the approving admin, or the dispute's reviewer. */
    @Column(name = "created_by_user_id")
    private Long createdByUserId;

    @PrePersist
    void onCreateDefaults() {
        if (status == null) status = AdjustmentStatus.PENDING_APPROVAL;
        if (sourceType == null) sourceType = "MANUAL";
    }

    /**
     * The parts, with a row written before parts existed presented as the single part it was.
     *
     * <p>Everything that reads an adjustment goes through here, so no caller has to know which
     * shape a given row is in — which is what keeps the older rows payable.
     */
    @Transient
    public List<AdjustmentLine> effectiveLines() {
        if (lines != null && !lines.isEmpty()) return lines;
        if (type == null || amount == null) return List.of();
        return List.of(new AdjustmentLine(reason, type, amount.abs()));
    }

    /**
     * Signed contribution to net pay: earnings add, deductions subtract.
     *
     * <p>Summed from the parts rather than read off {@link #amount}, so a stale stored total can
     * never be what someone is paid. The column is for sorting and database-side totals.
     */
    @Transient
    public BigDecimal netAmount() {
        return effectiveLines().stream()
                .map(AdjustmentLine::signedAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}
