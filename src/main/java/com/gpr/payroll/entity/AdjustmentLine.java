package com.gpr.payroll.entity;

import com.gpr.payroll.enums.AdjustmentType;
import java.math.BigDecimal;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * One part of a pay adjustment — what it is for, which way it moves, and how much.
 *
 * <p>An adjustment is one decision ("give them a raise's worth of back pay across their package")
 * that usually touches several pay lines. Those parts live here rather than as separate adjustment
 * records so the decision is approved, voided and tracked once, while the payslip still prints each
 * part under its own label — the employee keeps the explanation either way.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AdjustmentLine {

    /** Becomes the payslip line label, so it has to read for the employee. */
    private String label;

    /** Decides which side of the payslip this part lands on, via {@link AdjustmentType#earning()}. */
    private AdjustmentType type;

    /** Always positive; {@link #type} carries the direction. */
    private BigDecimal amount;

    /** Signed contribution to net pay: earnings add, deductions subtract. */
    public BigDecimal signedAmount() {
        BigDecimal a = amount == null ? BigDecimal.ZERO : amount;
        return type != null && type.earning() ? a : a.negate();
    }
}
