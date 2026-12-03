package com.gpr.payroll.seeder;

import com.gpr.payroll.enums.AdjustmentStatus;
import java.util.Arrays;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Brings {@code salary_adjustments} into line with the current {@link AdjustmentStatus} at boot.
 *
 * <p>Two things {@code ddl-auto=update} will not do for us:
 *
 * <ul>
 *   <li>It never updates an enum's CHECK constraint. Hibernate writes one when it first creates the
 *       column, and adding a value afterwards leaves every insert of that value failing against a
 *       stale constraint.
 *   <li>It never migrates data, and never relaxes NOT NULL. The old {@code PENDING} meant "agreed,
 *       waiting for a run", which is now {@code APPROVED}; and {@code type} became nullable when an
 *       adjustment gained parts, since a mixed one has no single type.
 * </ul>
 *
 * <p><b>Order matters, in a way that is easy to get wrong twice.</b> It has to be drop → migrate
 * → add:
 *
 * <ul>
 *   <li>Migrating before dropping fails, because the old constraint rejects {@code APPROVED}.
 *   <li>Adding before migrating also fails — Postgres validates a new CHECK against existing rows,
 *       and the legacy {@code PENDING} ones are not in the new list.
 * </ul>
 *
 * <p>So the window in which the rows can be rewritten is precisely while no constraint is in
 * force. Each step also stands alone, with no shared transaction: on Postgres a failed statement
 * aborts its transaction, so sharing one would let the first failure silently skip everything
 * after it — which is how the first version of this ran to completion and changed nothing.
 *
 * <p>Every step is idempotent and safe to re-run.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SalaryAdjustmentSchemaSync implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void run(ApplicationArguments args) {
        // Drop → migrate → add. See the class comment: no other order works.
        step("drop the old status CHECK", this::dropStatusConstraint);
        step("migrate legacy PENDING rows", this::migrateLegacyPendingToApproved);
        step("add the current status CHECK", this::addStatusConstraint);
        step("relax type to nullable", this::relaxTypeNullability);
    }

    /**
     * Runs one step on its own, logging rather than throwing.
     *
     * <p>A schema that is already current is the normal case, and a failure here must not stop
     * payroll from starting — every other endpoint works without it. It is logged at error level
     * because adjustments genuinely will not save until it succeeds.
     */
    private void step(String what, Runnable action) {
        try {
            action.run();
        } catch (Exception e) {
            log.error("salary_adjustments schema sync — could not {}. Adjustments may fail to "
                    + "save until this is resolved.", what, e);
        }
    }

    /** Lifts the constraint so the rows underneath can be rewritten. */
    private void dropStatusConstraint() {
        jdbcTemplate.execute("ALTER TABLE IF EXISTS salary_adjustments "
                + "DROP CONSTRAINT IF EXISTS salary_adjustments_status_check");
    }

    /**
     * Puts it back, allowing exactly today's enum values.
     *
     * <p>Postgres validates this against every existing row, so it can only succeed once the
     * migration above has run — which is why it is the last of the three.
     */
    private void addStatusConstraint() {
        String allowed = Arrays.stream(AdjustmentStatus.values())
                .map(Enum::name)
                .map(v -> "'" + v + "'")
                .collect(Collectors.joining(", "));
        jdbcTemplate.execute("ALTER TABLE IF EXISTS salary_adjustments "
                + "ADD CONSTRAINT salary_adjustments_status_check CHECK (status IN (" + allowed + "))");
        log.info("Synchronized salary_adjustments status CHECK with {} enum values",
                AdjustmentStatus.values().length);
    }

    /** A mixed adjustment has no single type, so the column can no longer be NOT NULL. */
    private void relaxTypeNullability() {
        jdbcTemplate.execute("ALTER TABLE IF EXISTS salary_adjustments "
                + "ALTER COLUMN type DROP NOT NULL");
    }

    /**
     * {@code PENDING} meant "approved, waiting for a run" before adjustments had an approval step.
     * Those rows were agreed to, so they become {@code APPROVED} rather than being sent back for a
     * decision nobody expects to make.
     */
    private void migrateLegacyPendingToApproved() {
        int moved = jdbcTemplate.update(
                "UPDATE salary_adjustments SET status = 'APPROVED' WHERE status = 'PENDING'");
        if (moved > 0) {
            log.info("Migrated {} salary adjustment(s) from the old PENDING to APPROVED", moved);
        }
    }
}
