package com.gpr.payroll.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.gpr.common.entity.PayrollRun;
import com.gpr.payroll.client.NotificationClient;
import com.gpr.payroll.client.UserDirectoryClient;
import com.gpr.payroll.dto.SalaryAdjustmentDTOs.Dto;
import com.gpr.payroll.entity.SalaryAdjustment;
import com.gpr.payroll.enums.AdjustmentStatus;
import com.gpr.payroll.enums.AdjustmentType;
import com.gpr.payroll.repository.PayrollRunRepository;
import com.gpr.payroll.repository.PayslipRepository;
import com.gpr.payroll.repository.SalaryAdjustmentRepository;
import com.gpr.payroll.repository.UserRepository;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

/**
 * Listing adjustments — specifically that a <em>pending</em> row can be listed at all.
 *
 * <p>A pending adjustment has no payroll run yet, so its {@code payrollRunId} is null. The run
 * periods were looked up into a {@link Map#of()} when nothing was posted, and an immutable map
 * throws {@code NullPointerException} on a null key instead of returning null — so the Pending
 * tab 500'd for every row while the summary card beside it worked fine.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SalaryAdjustmentService — listing")
class SalaryAdjustmentListTest {

    private static final long COMPANY_ID = 7L;
    private static final long USER_ID = 42L;

    @Mock private SalaryAdjustmentRepository adjustmentRepo;
    @Mock private PayrollRunRepository runRepo;
    @Mock private PayslipRepository payslipRepo;
    @Mock private UserRepository userRepo;
    @Mock private UserDirectoryClient userDirectory;
    @Mock private NotificationClient notificationClient;

    @InjectMocks private SalaryAdjustmentService service;

    @BeforeEach
    void setUp() {
        // The directory is best-effort and returns an immutable empty map when it has nothing —
        // which is the same shape that caused the bug, so it stays realistic here.
        lenient().when(userDirectory.getSummaries(anyCollection())).thenReturn(Map.of());
    }

    @Test
    @DisplayName("a pending row lists without blowing up on its null run id")
    void pendingRowListsCleanly() {
        when(adjustmentRepo.search(any(), any(), any(), any()))
                .thenReturn(page(pending()));

        assertThatCode(() -> service.list(AdjustmentStatus.PENDING_APPROVAL, null, null, 0, 20))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("the pending row comes back with no run period, not an error")
    void pendingRowHasNoPeriod() {
        when(adjustmentRepo.search(any(), any(), any(), any()))
                .thenReturn(page(pending()));

        Page<Dto> result = service.list(AdjustmentStatus.PENDING_APPROVAL, null, null, 0, 20);

        assertThat(result.getContent()).hasSize(1);
        assertThat(result.getContent().get(0).payrollRunPeriod()).isNull();
        assertThat(result.getContent().get(0).status()).isEqualTo(AdjustmentStatus.PENDING_APPROVAL);
    }

    /** Nothing posted means nothing to look up — the runs table should not be touched at all. */
    @Test
    @DisplayName("no run lookup happens when every row is pending")
    void noRunLookupForPendingOnly() {
        when(adjustmentRepo.search(any(), any(), any(), any()))
                .thenReturn(page(pending()));

        service.list(AdjustmentStatus.PENDING_APPROVAL, null, null, 0, 20);

        verify(runRepo, never()).findAllById(any());
    }

    @Test
    @DisplayName("a posted row still carries the period of the run that paid it")
    void postedRowCarriesItsPeriod() {
        SalaryAdjustment posted = pending();
        posted.setStatus(AdjustmentStatus.POSTED);
        posted.setPayrollRunId(9L);
        when(adjustmentRepo.search(any(), any(), any(), any())).thenReturn(page(posted));

        PayrollRun run = new PayrollRun();
        run.setId(9L);
        run.setPeriod("Dec 1-15, 2026");
        when(runRepo.findAllById(List.of(9L))).thenReturn(List.of(run));

        Page<Dto> result = service.list(AdjustmentStatus.POSTED, null, null, 0, 20);

        assertThat(result.getContent().get(0).payrollRunPeriod()).isEqualTo("Dec 1-15, 2026");
    }

    /** Pending and posted together — the mixed page is where a per-row null is easiest to miss. */
    @Test
    @DisplayName("a mixed page resolves each row independently")
    void mixedPageResolvesPerRow() {
        SalaryAdjustment posted = pending();
        posted.setId(2L);
        posted.setStatus(AdjustmentStatus.POSTED);
        posted.setPayrollRunId(9L);
        when(adjustmentRepo.search(any(), any(), any(), any()))
                .thenReturn(page(pending(), posted));

        PayrollRun run = new PayrollRun();
        run.setId(9L);
        run.setPeriod("Dec 1-15, 2026");
        when(runRepo.findAllById(List.of(9L))).thenReturn(List.of(run));

        Page<Dto> result = service.list(null, null, null, 0, 20);

        assertThat(result.getContent().get(0).payrollRunPeriod()).isNull();
        assertThat(result.getContent().get(1).payrollRunPeriod()).isEqualTo("Dec 1-15, 2026");
    }

    @Test
    @DisplayName("an empty page is not an error")
    void emptyPage() {
        when(adjustmentRepo.search(any(), any(), any(), any())).thenReturn(page());

        assertThatCode(() -> service.list(AdjustmentStatus.PENDING_APPROVAL, null, null, 0, 20))
                .doesNotThrowAnyException();
    }

    // ── Fixtures ──────────────────────────────────────────────────────────────

    private static Page<SalaryAdjustment> page(SalaryAdjustment... rows) {
        return new PageImpl<>(List.of(rows), PageRequest.of(0, 20), rows.length);
    }

    /** A freshly created adjustment: pending, and therefore carrying no run id. */
    private static SalaryAdjustment pending() {
        SalaryAdjustment a = SalaryAdjustment.builder()
                .id(1L)
                .companyId(COMPANY_ID)
                .userId(USER_ID)
                .type(AdjustmentType.CORRECTION)
                .amount(new BigDecimal("2500.00"))
                .reason("Salary dispute May 1-15, 2025")
                .status(AdjustmentStatus.PENDING_APPROVAL)
                .sourceType("SALARY_DISPUTE")
                .sourceId(7L)
                .build();
        a.setCreatedAt(LocalDateTime.now());
        return a;
    }
}
