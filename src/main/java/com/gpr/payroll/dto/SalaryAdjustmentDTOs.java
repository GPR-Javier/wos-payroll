package com.gpr.payroll.dto;

import com.gpr.payroll.enums.AdjustmentStatus;
import com.gpr.payroll.enums.AdjustmentType;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Wire shapes for salary adjustments. The entity is not returned directly: the screen needs the
 * employee's name and email, which live in gpr-auth and are resolved per request.
 */
public final class SalaryAdjustmentDTOs {

    private SalaryAdjustmentDTOs() {}

    /** One part of an adjustment, as the screen shows and submits it. */
    public record LineDto(String label, AdjustmentType type, boolean earning, BigDecimal amount) {}

    /**
     * @param type null when the adjustment has several parts of differing direction — the parts
     *     carry their own, and {@link #lines} is what to read
     * @param netAmount the whole adjustment signed: positive adds to pay, negative takes away
     */
    public record Dto(
            Long id,
            Long userId,
            String userName,
            String userEmail,
            AdjustmentType type,
            BigDecimal netAmount,
            java.util.List<LineDto> lines,
            String reason,
            AdjustmentStatus status,
            String sourceType,
            Long sourceId,
            Long payrollRunId,
            String payrollRunPeriod,
            Long payslipId,
            LocalDateTime postedAt,
            Long approvedByUserId,
            String approvedByName,
            LocalDateTime approvedAt,
            String decisionNote,
            Long createdByUserId,
            LocalDateTime createdAt) {}

    /** One part of a proposed adjustment. */
    public record LineRequest(String label, AdjustmentType type, BigDecimal amount) {}

    /**
     * An adjustment an admin built, as one decision with however many parts it touches.
     *
     * <p>{@code sourceType} is always MANUAL for these, and they land on PENDING_APPROVAL —
     * building one proposes it, agreeing to it is a separate act.
     */
    public record CreateRequest(
            Long userId,
            String reason,
            java.util.List<LineRequest> lines) {}

    /**
     * Several adjustments decided together — one pass over an employee's pay package usually
     * produces more than one.
     *
     * <p>Applied atomically. They came from a single decision, so half of them landing is a worse
     * outcome than none: the approver would have to work out which, and re-entering the rest
     * risks duplicating what already posted.
     */
    public record BatchCreateRequest(java.util.List<CreateRequest> adjustments) {}

    /** Editable only while awaiting approval — once agreed, a change needs agreeing again. */
    public record UpdateRequest(
            String reason,
            java.util.List<LineRequest> lines) {}

    /**
     * An approver's decision. The note is required on a rejection: "no" with no reason cannot be
     * acted on by whoever built it.
     */
    public record DecisionRequest(String note) {}

    /**
     * Service-to-service posting, used by wos-hr when a salary dispute is approved. Carries the
     * tenant and actor explicitly because an internal call has no JWT to read them from.
     */
    public record InternalPostRequest(
            Long companyId,
            Long userId,
            AdjustmentType type,
            BigDecimal amount,
            String reason,
            String sourceType,
            Long sourceId,
            Long createdByUserId) {}

    /**
     * Back pay owed because a salary change took effect in a period that has already been paid.
     * Called by wos-hr right after it amends the contract.
     *
     * @param dryRun compute and return the figure without creating anything — what the dialog shows
     *     before the approver commits
     */
    public record RetroRequest(
            Long companyId,
            Long userId,
            java.time.LocalDate effectiveFrom,
            /**
             * Both rates as their contracts state them, period included. Payroll normalises them
             * to monthly with the same conversion it pays by, rather than wos-hr shipping a second
             * copy of that table that would drift.
             */
            BigDecimal oldSalaryAmount,
            String oldSalaryPeriod,
            BigDecimal newSalaryAmount,
            String newSalaryPeriod,
            String reason,
            String sourceType,
            Long sourceId,
            Long createdByUserId,
            Boolean dryRun) {}

    /**
     * What a salary change owes for periods already paid.
     *
     * @param periods how many released payslips the difference was computed across — shown so the
     *     figure can be sanity-checked rather than taken on faith
     * @param adjustmentId null on a dry run, or when nothing was owed
     */
    public record RetroResult(
            BigDecimal amount,
            int periods,
            java.time.LocalDate firstPeriodEnd,
            java.time.LocalDate lastPeriodEnd,
            Long adjustmentId) {}

    /** Stat cards: what is owed, what has been paid, and how many are waiting on a run. */
    /**
     * Stat cards. Awaiting-approval and approved are counted apart because they are different
     * queues: one needs someone to decide, the other is only waiting for the next run.
     */
    public record Summary(
            long awaitingApprovalCount,
            BigDecimal awaitingApprovalNet,
            long approvedCount,
            BigDecimal approvedNet,
            long postedCount,
            BigDecimal postedNet) {}
}
