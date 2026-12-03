package com.gpr.payroll.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.gpr.payroll.client.NotificationClient;
import com.gpr.payroll.client.UserDirectoryClient;
import com.gpr.payroll.dto.SalaryAdjustmentDTOs.CreateRequest;
import com.gpr.payroll.dto.SalaryAdjustmentDTOs.Dto;
import com.gpr.payroll.dto.SalaryAdjustmentDTOs.LineRequest;
import com.gpr.payroll.entity.AdjustmentLine;
import com.gpr.payroll.entity.SalaryAdjustment;
import com.gpr.payroll.enums.AdjustmentStatus;
import com.gpr.payroll.enums.AdjustmentType;
import com.gpr.payroll.repository.PayrollRunRepository;
import com.gpr.payroll.repository.PayslipRepository;
import com.gpr.payroll.repository.SalaryAdjustmentRepository;
import com.gpr.payroll.repository.UserRepository;
import com.gpr.payroll.security.TenantContext;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * The approval step. An adjustment moves someone's pay, so building one and agreeing to it are two
 * separate acts — and nothing a run carries may have skipped the second.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SalaryAdjustmentService — approval")
class SalaryAdjustmentApprovalTest {

    private static final long COMPANY_ID = 7L;
    private static final long USER_ID = 42L;
    private static final long APPROVER_ID = 5L;

    @Mock private SalaryAdjustmentRepository adjustmentRepo;
    @Mock private PayrollRunRepository runRepo;
    @Mock private PayslipRepository payslipRepo;
    @Mock private UserRepository userRepo;
    @Mock private UserDirectoryClient userDirectory;
    @Mock private NotificationClient notificationClient;

    @InjectMocks private SalaryAdjustmentService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(COMPANY_ID, false, APPROVER_ID);
        lenient().when(userDirectory.getSummary(anyLong())).thenReturn(null);
        lenient().when(adjustmentRepo.save(any(SalaryAdjustment.class)))
                .thenAnswer(inv -> inv.getArgument(0));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ── Creating ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("a new adjustment awaits approval — building one only proposes it")
    void createAwaitsApproval() {
        Dto created = service.create(new CreateRequest(USER_ID, "Pay increase",
                List.of(new LineRequest("Increase — basic pay", AdjustmentType.CORRECTION,
                        new BigDecimal("2500.00")))));

        assertThat(created.status()).isEqualTo(AdjustmentStatus.PENDING_APPROVAL);
    }

    /** One decision, several pay lines — the whole point of parts. */
    @Test
    @DisplayName("several lines become one adjustment, netted")
    void manyLinesOneAdjustment() {
        Dto created = service.create(new CreateRequest(USER_ID, "Package change", List.of(
                new LineRequest("Increase — basic pay", AdjustmentType.CORRECTION,
                        new BigDecimal("2500.00")),
                new LineRequest("Increase — Food", AdjustmentType.CORRECTION,
                        new BigDecimal("75.00")),
                new LineRequest("Equipment", AdjustmentType.DEDUCTION,
                        new BigDecimal("300.00")))));

        assertThat(created.lines()).hasSize(3);
        // 2500 + 75 − 300
        assertThat(created.netAmount()).isEqualByComparingTo("2275.00");
        verify(adjustmentRepo).save(any(SalaryAdjustment.class));
    }

    /** A mixed adjustment has no single type; claiming one would mislabel it in every list. */
    @Test
    @DisplayName("a mixed adjustment carries no overall type")
    void mixedHasNoType() {
        Dto created = service.create(new CreateRequest(USER_ID, "Package change", List.of(
                new LineRequest("Raise", AdjustmentType.CORRECTION, new BigDecimal("1000.00")),
                new LineRequest("Equipment", AdjustmentType.DEDUCTION, new BigDecimal("200.00")))));

        assertThat(created.type()).isNull();
    }

    @Test
    @DisplayName("a single-line adjustment keeps its type, so lists can still show it")
    void singleLineKeepsType() {
        Dto created = service.create(new CreateRequest(USER_ID, "Bonus",
                List.of(new LineRequest("Q4 bonus", AdjustmentType.BONUS,
                        new BigDecimal("5000.00")))));

        assertThat(created.type()).isEqualTo(AdjustmentType.BONUS);
    }

    @Test
    @DisplayName("an adjustment with no lines is refused")
    void noLinesRefused() {
        assertThatThrownBy(() -> service.create(new CreateRequest(USER_ID, "Nothing", List.of())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least one line");
    }

    @Test
    @DisplayName("a zero or negative line is refused — the type carries the direction")
    void nonPositiveLineRefused() {
        assertThatThrownBy(() -> service.create(new CreateRequest(USER_ID, "Bad", List.of(
                new LineRequest("x", AdjustmentType.BONUS, new BigDecimal("-5"))))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("greater than zero");
    }

    /** Validation runs over every row first, so a bad one cannot leave earlier ones written. */
    @Test
    @DisplayName("a batch with one bad row writes none of them")
    void batchIsAllOrNothing() {
        CreateRequest good = new CreateRequest(USER_ID, "Good",
                List.of(new LineRequest("a", AdjustmentType.BONUS, new BigDecimal("100"))));
        CreateRequest bad = new CreateRequest(USER_ID, "Bad",
                List.of(new LineRequest("b", AdjustmentType.BONUS, BigDecimal.ZERO)));

        assertThatThrownBy(() -> service.createAll(List.of(good, bad)))
                .isInstanceOf(IllegalArgumentException.class);

        verify(adjustmentRepo, never()).save(any(SalaryAdjustment.class));
    }

    // ── Deciding ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("approving moves it to APPROVED and records who decided")
    void approveStampsDecider() {
        when(adjustmentRepo.findById(1L)).thenReturn(Optional.of(proposed()));

        Dto decided = service.approve(1L, "Agreed with the manager");

        assertThat(decided.status()).isEqualTo(AdjustmentStatus.APPROVED);
        assertThat(decided.approvedByUserId()).isEqualTo(APPROVER_ID);
        assertThat(decided.approvedAt()).isNotNull();
        assertThat(decided.decisionNote()).isEqualTo("Agreed with the manager");
    }

    @Test
    @DisplayName("rejecting needs a note — \"no\" alone cannot be acted on")
    void rejectNeedsNote() {
        assertThatThrownBy(() -> service.reject(1L, "  "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("note is required");

        verify(adjustmentRepo, never()).save(any(SalaryAdjustment.class));
    }

    @Test
    @DisplayName("rejecting records the reason")
    void rejectRecordsReason() {
        when(adjustmentRepo.findById(1L)).thenReturn(Optional.of(proposed()));

        Dto decided = service.reject(1L, "Budget not approved");

        assertThat(decided.status()).isEqualTo(AdjustmentStatus.REJECTED);
        assertThat(decided.decisionNote()).isEqualTo("Budget not approved");
    }

    @Test
    @DisplayName("an already-approved adjustment cannot be approved again")
    void doubleApprovalRefused() {
        SalaryAdjustment already = proposed();
        already.setStatus(AdjustmentStatus.APPROVED);
        when(adjustmentRepo.findById(1L)).thenReturn(Optional.of(already));

        assertThatThrownBy(() -> service.approve(1L, null))
                .isInstanceOf(IllegalStateException.class);
    }

    /** Editing after agreement would mean paying something nobody approved. */
    @Test
    @DisplayName("an approved adjustment cannot be edited")
    void approvedCannotBeEdited() {
        SalaryAdjustment approved = proposed();
        approved.setStatus(AdjustmentStatus.APPROVED);
        when(adjustmentRepo.findById(1L)).thenReturn(Optional.of(approved));

        assertThatThrownBy(() -> service.update(1L,
                new com.gpr.payroll.dto.SalaryAdjustmentDTOs.UpdateRequest("x",
                        List.of(new LineRequest("y", AdjustmentType.BONUS, BigDecimal.ONE)))))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("a posted adjustment cannot be voided — the money is already paid")
    void postedCannotBeVoided() {
        SalaryAdjustment posted = proposed();
        posted.setStatus(AdjustmentStatus.POSTED);
        when(adjustmentRepo.findById(1L)).thenReturn(Optional.of(posted));

        assertThatThrownBy(() -> service.voidAdjustment(1L))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("an approved adjustment can still be voided before a run takes it")
    void approvedCanBeVoided() {
        SalaryAdjustment approved = proposed();
        approved.setStatus(AdjustmentStatus.APPROVED);
        when(adjustmentRepo.findById(1L)).thenReturn(Optional.of(approved));

        assertThat(service.voidAdjustment(1L).status()).isEqualTo(AdjustmentStatus.VOID);
    }

    // ── What a run may carry ──────────────────────────────────────────────────

    /** The entire point of the approval step: an unapproved adjustment must never reach a payslip. */
    @Test
    @DisplayName("a run picks up approved adjustments only, never proposed ones")
    void runsCarryApprovedOnly() {
        service.approvedFor(List.of(USER_ID));

        ArgumentCaptor<AdjustmentStatus> status = ArgumentCaptor.forClass(AdjustmentStatus.class);
        verify(adjustmentRepo).findByStatusAndUserIdIn(status.capture(), any());
        assertThat(status.getValue()).isEqualTo(AdjustmentStatus.APPROVED);
    }

    // ── Older rows ────────────────────────────────────────────────────────────

    /**
     * Rows written before adjustments had parts hold a single unsigned amount with the direction on
     * {@code type}. They still have to be readable and payable.
     */
    @Test
    @DisplayName("a row with no parts reads as the single part it always was")
    void legacyRowReadsAsOneLine() {
        SalaryAdjustment legacy = SalaryAdjustment.builder()
                .id(3L)
                .companyId(COMPANY_ID)
                .userId(USER_ID)
                .type(AdjustmentType.RECOVERY)
                .amount(new BigDecimal("1500.00"))
                .reason("Overpayment recovery")
                .status(AdjustmentStatus.APPROVED)
                .build();

        List<AdjustmentLine> lines = legacy.effectiveLines();

        assertThat(lines).hasSize(1);
        assertThat(lines.get(0).getLabel()).isEqualTo("Overpayment recovery");
        assertThat(lines.get(0).getType()).isEqualTo(AdjustmentType.RECOVERY);
        // A recovery takes money off, so the net is negative even though the amount is not.
        assertThat(legacy.netAmount()).isEqualByComparingTo("-1500.00");
    }

    // ── Fixtures ──────────────────────────────────────────────────────────────

    private static SalaryAdjustment proposed() {
        return SalaryAdjustment.builder()
                .id(1L)
                .companyId(COMPANY_ID)
                .userId(USER_ID)
                .type(AdjustmentType.CORRECTION)
                .amount(new BigDecimal("2500.00"))
                .lines(List.of(new AdjustmentLine(
                        "Increase — basic pay", AdjustmentType.CORRECTION,
                        new BigDecimal("2500.00"))))
                .reason("Pay increase")
                .status(AdjustmentStatus.PENDING_APPROVAL)
                .sourceType("MANUAL")
                .build();
    }
}
