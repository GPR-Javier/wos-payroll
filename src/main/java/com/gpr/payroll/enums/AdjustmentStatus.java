package com.gpr.payroll.enums;

/**
 * Lifecycle of a pay adjustment.
 *
 * <pre>
 *   PENDING_APPROVAL ──approve──▶ APPROVED ──(next run)──▶ POSTED
 *          │                          │
 *       reject                      void
 *          ▼                          ▼
 *      REJECTED                     VOID
 * </pre>
 *
 * <p>An adjustment moves someone's pay, so building it and agreeing to it are deliberately two
 * acts. Creating one only proposes it; a holder of {@code SALARY_ADJUSTMENTS:APPROVE} has to agree
 * before any payroll run will carry it.
 *
 * <p>The exception is an adjustment raised by approving a salary dispute: that approval <em>was</em>
 * the decision, so it lands on {@link #APPROVED} directly rather than asking for a second one.
 */
public enum AdjustmentStatus {

    /** Proposed, waiting for someone to agree. No run will carry it in this state. */
    PENDING_APPROVAL,

    /** Agreed. The next run covering the employee will pick it up. */
    APPROVED,

    /** Turned down, with a note saying why. Terminal. */
    REJECTED,

    /** Carried onto a payslip. {@code payrollRunId} / {@code payslipId} say which. */
    POSTED,

    /** Withdrawn before it was posted. Terminal; a posted adjustment cannot be voided. */
    VOID
}
