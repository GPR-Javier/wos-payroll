package com.gpr.payroll.enums;

/**
 * What a {@link com.gpr.payroll.entity.SalaryAdjustment} is for, and — through {@link #earning()} —
 * which side of the payslip it lands on.
 *
 * <p>Direction is a property of the type rather than a separate column so the two can never
 * disagree: a BONUS is always an earning, a RECOVERY always a deduction. Amounts are therefore
 * stored unsigned and the sign is derived at payslip time.
 */
public enum AdjustmentType {

    /** Under- or over-payment being put right, typically from an approved salary dispute. */
    CORRECTION(true),

    /** Pay for a period already closed — a backdated raise, a late-approved overtime claim. */
    RETRO(true),

    /** Discretionary one-off addition (performance, referral, signing). */
    BONUS(true),

    /** Reimbursement of money the employee laid out (expenses, official receipts). */
    REIMBURSEMENT(true),

    /** Clawback of an overpayment the company already released. */
    RECOVERY(false),

    /** Any other agreed one-off deduction (equipment, unreturned property). */
    DEDUCTION(false);

    private final boolean earning;

    AdjustmentType(boolean earning) {
        this.earning = earning;
    }

    /** True if the amount adds to gross pay; false if it adds to total deductions. */
    public boolean earning() {
        return earning;
    }
}
