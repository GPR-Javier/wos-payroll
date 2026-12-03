package com.gpr.payroll.repository;

import com.gpr.payroll.entity.SalaryAdjustment;
import com.gpr.payroll.enums.AdjustmentStatus;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SalaryAdjustmentRepository extends JpaRepository<SalaryAdjustment, Long> {

    /**
     * Admin list with optional filters — a null parameter means "don't filter on this".
     *
     * <p>No CASTs here, deliberately. The {@code CAST(:param AS …)} wrapper the other request
     * repositories use is specifically for <em>date/time</em> binds, which Postgres cannot type
     * when they are null. Enums and numbers type fine on their own, and wrapping an enum —
     * {@code CAST(:status AS string)} — fails the query outright, which is what 500'd this list.
     */
    @Query("""
        SELECT a FROM SalaryAdjustment a
        WHERE (:status IS NULL OR a.status = :status)
          AND (:type IS NULL OR a.type = :type)
          AND (:userId IS NULL OR a.userId = :userId)
        ORDER BY a.createdAt DESC
        """)
    Page<SalaryAdjustment> search(@Param("status") AdjustmentStatus status,
                                  @Param("type") com.gpr.payroll.enums.AdjustmentType type,
                                  @Param("userId") Long userId,
                                  Pageable pageable);

    /** What a run should carry: everything still pending for the employees it covers. */
    List<SalaryAdjustment> findByStatusAndUserIdIn(AdjustmentStatus status, Collection<Long> userIds);

    List<SalaryAdjustment> findByStatus(AdjustmentStatus status);

    /** One employee's pending adjustments — used by the payslip builder for a single-employee preview. */
    List<SalaryAdjustment> findByUserIdAndStatus(Long userId, AdjustmentStatus status);

    List<SalaryAdjustment> findByPayrollRunId(Long payrollRunId);

    /**
     * The double-payout guard: an approved dispute that already produced an adjustment must not
     * produce a second one. Matches VOID rows too — re-approving after a deliberate void should be
     * an explicit new adjustment, not a silent re-post.
     */
    Optional<SalaryAdjustment> findBySourceTypeAndSourceId(String sourceType, Long sourceId);

    /**
     * Net value of the adjustments in one status.
     *
     * <p>{@code amount} is already the signed net for a row written with parts, so it only needs
     * flipping for the older unsigned rows — the ones whose direction still lives on {@code type}.
     * Those are identified by having no parts.
     *
     * <p>{@code earningTypes} is a parameter rather than a literal list in the query: spelling the
     * enum names into JPQL risks the literal-to-enum coercion and would put a second copy of
     * {@link com.gpr.payroll.enums.AdjustmentType#earning()} somewhere nobody would think to update.
     */
    @Query("""
        SELECT COALESCE(SUM(CASE WHEN a.lines IS NOT NULL THEN a.amount
                                 WHEN a.type IN :earningTypes THEN a.amount
                                 ELSE -a.amount END), 0)
        FROM SalaryAdjustment a WHERE a.status = :status
        """)
    BigDecimal sumSignedByStatus(
            @Param("status") AdjustmentStatus status,
            @Param("earningTypes") Collection<com.gpr.payroll.enums.AdjustmentType> earningTypes);

    long countByStatus(AdjustmentStatus status);
}
