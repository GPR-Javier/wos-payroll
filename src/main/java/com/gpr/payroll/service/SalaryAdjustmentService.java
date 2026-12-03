package com.gpr.payroll.service;

import com.gpr.kernel.dto.UserSummaryDto;
import com.gpr.kernel.exception.ResourceNotFoundException;
import com.gpr.payroll.client.NotificationClient;
import com.gpr.payroll.client.UserDirectoryClient;
import com.gpr.common.entity.Payslip;
import com.gpr.payroll.dto.SalaryAdjustmentDTOs;
import com.gpr.payroll.dto.SalaryAdjustmentDTOs.CreateRequest;
import com.gpr.payroll.dto.SalaryAdjustmentDTOs.Dto;
import com.gpr.payroll.dto.SalaryAdjustmentDTOs.InternalPostRequest;
import com.gpr.payroll.dto.SalaryAdjustmentDTOs.Summary;
import com.gpr.payroll.dto.SalaryAdjustmentDTOs.UpdateRequest;
import com.gpr.payroll.entity.AdjustmentLine;
import com.gpr.payroll.entity.SalaryAdjustment;
import com.gpr.payroll.enums.AdjustmentStatus;
import com.gpr.payroll.enums.AdjustmentType;
import com.gpr.payroll.repository.PayrollRunRepository;
import com.gpr.payroll.repository.PayslipRepository;
import com.gpr.payroll.repository.UserRepository;
import com.gpr.payroll.repository.SalaryAdjustmentRepository;
import com.gpr.payroll.security.TenantContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * One-off pay adjustments: corrections, retro pay, bonuses, reimbursements and recoveries.
 *
 * <p>Creation needs no approval step of its own — only someone already holding
 * {@code SALARY_ADJUSTMENTS:MANAGE} can reach these endpoints, and the internal path is reached only
 * from a dispute an approver has just approved. The lifecycle is therefore just PENDING until a run
 * carries it (see {@link PayrollService#processRun}), or VOID if withdrawn first.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SalaryAdjustmentService {

    private final SalaryAdjustmentRepository adjustmentRepo;
    private final PayrollRunRepository runRepo;
    private final PayslipRepository payslipRepo;
    private final UserRepository userRepo;
    private final UserDirectoryClient userDirectory;
    private final NotificationClient notificationClient;

    // ── Reads ─────────────────────────────────────────────────────────────────

    public Page<Dto> list(AdjustmentStatus status, AdjustmentType type, Long userId,
                          int page, int size) {
        Page<SalaryAdjustment> rows =
                adjustmentRepo.search(status, type, userId, PageRequest.of(page, size));

        // One directory call for the page rather than one per row.
        Map<Long, UserSummaryDto> summaries = userDirectory.getSummaries(
                rows.getContent().stream().map(SalaryAdjustment::getUserId).distinct().toList());
        Map<Long, String> periods = runPeriods(rows.getContent());

        return rows.map(a -> toDto(a, summaries.get(a.getUserId()), periodOf(periods, a)));
    }

    public Dto get(Long id) {
        SalaryAdjustment a = require(id);
        return toDto(a, userDirectory.getSummary(a.getUserId()),
                periodOf(runPeriods(List.of(a)), a));
    }

    /**
     * The run's period, or null while the adjustment is still pending.
     *
     * <p>Not {@code periods.get(a.getPayrollRunId())}: a pending adjustment has no run id, and
     * {@link Map#of()} — what {@link #runPeriods} returns when nothing is posted — throws
     * {@code NullPointerException} on a null key rather than returning null. Every row on the
     * Pending tab hits that, so the list 500'd while the summary beside it worked.
     */
    private static String periodOf(Map<Long, String> periods, SalaryAdjustment a) {
        Long runId = a.getPayrollRunId();
        return runId == null ? null : periods.get(runId);
    }

    /**
     * Stat-card figures. Net rather than gross, so "₱12,400 pending" means money that will actually
     * leave the company, with recoveries already netted off.
     */
    public Summary summary() {
        // Derived from the enum, so adding an earning type cannot leave the totals behind.
        List<AdjustmentType> earning = java.util.Arrays.stream(AdjustmentType.values())
                .filter(AdjustmentType::earning)
                .toList();
        return new Summary(
                adjustmentRepo.countByStatus(AdjustmentStatus.PENDING_APPROVAL),
                nz(adjustmentRepo.sumSignedByStatus(AdjustmentStatus.PENDING_APPROVAL, earning)),
                adjustmentRepo.countByStatus(AdjustmentStatus.APPROVED),
                nz(adjustmentRepo.sumSignedByStatus(AdjustmentStatus.APPROVED, earning)),
                adjustmentRepo.countByStatus(AdjustmentStatus.POSTED),
                nz(adjustmentRepo.sumSignedByStatus(AdjustmentStatus.POSTED, earning)));
    }

    // ── Writes ────────────────────────────────────────────────────────────────

    /**
     * Builds one adjustment from however many pay lines it touches, awaiting approval.
     *
     * <p>It lands on {@link AdjustmentStatus#PENDING_APPROVAL}, not approved: building an
     * adjustment proposes it, and someone holding {@code SALARY_ADJUSTMENTS:APPROVE} has to agree
     * before a run will carry it.
     */
    @Transactional
    public Dto create(CreateRequest req) {
        List<AdjustmentLine> lines = validateLines(req.userId(), req.reason(), req.lines());

        SalaryAdjustment saved = adjustmentRepo.save(SalaryAdjustment.builder()
                .companyId(TenantContext.requireCompanyId())
                .userId(req.userId())
                .type(singleType(lines))
                .amount(netOf(lines))
                .lines(lines)
                .reason(req.reason().trim())
                .status(AdjustmentStatus.PENDING_APPROVAL)
                .sourceType("MANUAL")
                .createdByUserId(TenantContext.userId())
                .build());

        notifyAwaitingApproval(saved);
        return toDto(saved, userDirectory.getSummary(saved.getUserId()), null);
    }

    /**
     * Several adjustments from one decision, all or nothing.
     *
     * <p>Every row is validated before any is written, so a typo in the last one cannot leave the
     * first three created. {@code @Transactional} covers the writes; the up-front validation covers
     * the notifications, which are not transactional and would otherwise have gone out for rows
     * that then rolled back.
     */
    @Transactional
    public List<Dto> createAll(List<CreateRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            throw new IllegalArgumentException("No adjustments to create.");
        }
        for (CreateRequest r : requests) {
            validateLines(r.userId(), r.reason(), r.lines());
        }
        List<Dto> out = new ArrayList<>();
        for (CreateRequest r : requests) {
            out.add(create(r));
        }
        return out;
    }

    /**
     * Agrees to an adjustment. Only now will a run carry it.
     *
     * <p>No self-approval guard. Companies here are small enough that one admin is often the only
     * holder of the authority, and blocking it would make the feature unusable rather than safer.
     * Who approved is recorded instead, so a single-handed decision is visible rather than
     * prevented.
     */
    @Transactional
    public Dto approve(Long id, String note) {
        SalaryAdjustment a = require(id);
        requireStatus(a, AdjustmentStatus.PENDING_APPROVAL, "approved");
        a.setStatus(AdjustmentStatus.APPROVED);
        stampDecision(a, note);
        SalaryAdjustment saved = adjustmentRepo.save(a);
        notifyDecided(saved, true);
        return toDto(saved, userDirectory.getSummary(saved.getUserId()), null);
    }

    /** Turns it down. The note is required — "no" with no reason cannot be acted on. */
    @Transactional
    public Dto reject(Long id, String note) {
        if (note == null || note.isBlank()) {
            throw new IllegalArgumentException(
                    "A note is required when rejecting — say what would need to change.");
        }
        SalaryAdjustment a = require(id);
        requireStatus(a, AdjustmentStatus.PENDING_APPROVAL, "rejected");
        a.setStatus(AdjustmentStatus.REJECTED);
        stampDecision(a, note);
        SalaryAdjustment saved = adjustmentRepo.save(a);
        notifyDecided(saved, false);
        return toDto(saved, userDirectory.getSummary(saved.getUserId()), null);
    }

    private void stampDecision(SalaryAdjustment a, String note) {
        a.setApprovedByUserId(TenantContext.userId());
        a.setApprovedAt(LocalDateTime.now());
        if (note != null && !note.isBlank()) a.setDecisionNote(note.trim());
    }

    /**
     * Posts an adjustment on behalf of another service — currently wos-hr approving a salary
     * dispute. Idempotent on {@code (sourceType, sourceId)}: re-approving the same dispute returns
     * the adjustment that already exists rather than paying twice.
     */
    @Transactional
    public Dto postFromSource(InternalPostRequest req) {
        if (req.companyId() == null) {
            throw new IllegalArgumentException("companyId is required on an internal post");
        }
        if (req.sourceType() == null || req.sourceType().isBlank() || req.sourceId() == null) {
            throw new IllegalArgumentException(
                    "sourceType and sourceId are required on an internal post");
        }
        List<AdjustmentLine> lines = validateLines(req.userId(), req.reason(),
                List.of(new SalaryAdjustmentDTOs.LineRequest(
                        req.reason(), req.type(), req.amount())));

        // An internal call carries no JWT, so the tenant comes from the body and has to be pushed
        // onto the context explicitly — otherwise @TenantId would write a root-scoped row.
        return TenantContext.callAsTenant(req.companyId(), () -> {
            Optional<SalaryAdjustment> existing =
                    adjustmentRepo.findBySourceTypeAndSourceId(req.sourceType(), req.sourceId());
            if (existing.isPresent()) {
                log.info("Adjustment for {} {} already exists (id {}) — not creating a second",
                        req.sourceType(), req.sourceId(), existing.get().getId());
                return toDto(existing.get(), userDirectory.getSummary(req.userId()), null);
            }

            SalaryAdjustment saved = adjustmentRepo.save(SalaryAdjustment.builder()
                    .companyId(req.companyId())
                    .userId(req.userId())
                    .type(singleType(lines))
                    .amount(netOf(lines))
                    .lines(lines)
                    .reason(req.reason().trim())
                    // The source already approved this — a dispute approval IS the decision, so
                    // asking for a second one would stall money someone has already agreed to pay.
                    .status(AdjustmentStatus.APPROVED)
                    .sourceType(req.sourceType())
                    .sourceId(req.sourceId())
                    .createdByUserId(req.createdByUserId())
                    .build());

            notifyApproved(saved);
            return toDto(saved, userDirectory.getSummary(saved.getUserId()), null);
        });
    }

    /**
     * Back pay for a salary change that took effect in periods already paid.
     *
     * <p>The difference is derived from each released payslip's own {@code basicSalary} scaled by
     * {@code newMonthly / oldMonthly}, rather than recomputed from the period dates. That reuses
     * exactly what was paid, so a half-month, a mid-period hire or any proration the run applied
     * carries through for free — recomputing would have to reproduce all of it and would disagree
     * the moment one of those rules changed.
     *
     * <p>Only released payslips count. A draft or generated run has paid nobody yet and will pick
     * up the new contract rate when it processes, so counting it here would pay twice.
     */
    @Transactional
    public SalaryAdjustmentDTOs.RetroResult postRetro(SalaryAdjustmentDTOs.RetroRequest req) {
        if (req.companyId() == null || req.userId() == null || req.effectiveFrom() == null) {
            throw new IllegalArgumentException(
                    "companyId, userId and effectiveFrom are required to compute back pay");
        }
        BigDecimal oldMonthly = SalaryResolver.toMonthly(req.oldSalaryAmount(), req.oldSalaryPeriod());
        BigDecimal newMonthly = SalaryResolver.toMonthly(req.newSalaryAmount(), req.newSalaryPeriod());
        boolean dryRun = Boolean.TRUE.equals(req.dryRun());

        // Nothing to scale from: with no previous rate there is no "difference" to pay.
        if (oldMonthly.signum() <= 0 || newMonthly.compareTo(oldMonthly) == 0) {
            return new SalaryAdjustmentDTOs.RetroResult(BigDecimal.ZERO, 0, null, null, null);
        }

        return TenantContext.callAsTenant(req.companyId(), () -> {
            String employeeId = employeeIdOf(req.userId(), req.companyId());
            if (employeeId == null) {
                return new SalaryAdjustmentDTOs.RetroResult(BigDecimal.ZERO, 0, null, null, null);
            }

            List<Payslip> paid = payslipRepo.findReleasedSince(employeeId, req.effectiveFrom());
            if (paid.isEmpty()) {
                return new SalaryAdjustmentDTOs.RetroResult(BigDecimal.ZERO, 0, null, null, null);
            }

            BigDecimal ratio = newMonthly.divide(oldMonthly, 10, RoundingMode.HALF_UP)
                    .subtract(BigDecimal.ONE);
            BigDecimal total = BigDecimal.ZERO;
            for (Payslip p : paid) {
                total = total.add(nz(p.getBasicSalary()).multiply(ratio));
            }
            total = total.setScale(2, RoundingMode.HALF_UP);

            SalaryAdjustmentDTOs.RetroResult preview = new SalaryAdjustmentDTOs.RetroResult(
                    total.abs(), paid.size(),
                    paid.get(0).getPeriodEnd(), paid.get(paid.size() - 1).getPeriodEnd(), null);
            if (dryRun || total.signum() == 0) return preview;

            // A cut applied to periods already paid is an overpayment to claw back, not back pay.
            AdjustmentType type = total.signum() > 0 ? AdjustmentType.RETRO : AdjustmentType.RECOVERY;
            Dto posted = postFromSource(new InternalPostRequest(
                    req.companyId(), req.userId(), type, total.abs(),
                    req.reason() == null || req.reason().isBlank()
                            ? "Salary change back pay" : req.reason(),
                    req.sourceType(), req.sourceId(), req.createdByUserId()));

            return new SalaryAdjustmentDTOs.RetroResult(
                    total.abs(), preview.periods(), preview.firstPeriodEnd(),
                    preview.lastPeriodEnd(), posted.id());
        });
    }

    /**
     * Payslips are keyed by the company's employee id, not the identity id, so the two have to be
     * bridged. A person can be employed by more than one company, hence the company filter.
     */
    private String employeeIdOf(Long userId, Long companyId) {
        return userRepo.findByUserId(userId).stream()
                .filter(u -> companyId.equals(u.getCompanyId()))
                .map(com.gpr.common.entity.User::getEmployeeId)
                .filter(id -> id != null && !id.isBlank())
                .findFirst()
                .orElse(null);
    }

    /**
     * Editable only while it is still awaiting approval. Once agreed, changing the figures would
     * mean someone is owed something nobody approved — that needs a new adjustment.
     */
    @Transactional
    public Dto update(Long id, UpdateRequest req) {
        SalaryAdjustment a = require(id);
        requireStatus(a, AdjustmentStatus.PENDING_APPROVAL, "edited");
        List<AdjustmentLine> lines = validateLines(a.getUserId(), req.reason(), req.lines());

        a.setType(singleType(lines));
        a.setAmount(netOf(lines));
        a.setLines(lines);
        a.setReason(req.reason().trim());
        SalaryAdjustment saved = adjustmentRepo.save(a);
        return toDto(saved, userDirectory.getSummary(saved.getUserId()), null);
    }

    /** Withdraws it. Allowed right up until a run carries it — after that the money is paid. */
    @Transactional
    public Dto voidAdjustment(Long id) {
        SalaryAdjustment a = require(id);
        if (a.getStatus() != AdjustmentStatus.PENDING_APPROVAL
                && a.getStatus() != AdjustmentStatus.APPROVED) {
            throw new IllegalStateException(
                    "Only an adjustment that has not been paid can be voided — this one is "
                            + a.getStatus().name().toLowerCase().replace('_', ' ') + ".");
        }
        a.setStatus(AdjustmentStatus.VOID);
        SalaryAdjustment saved = adjustmentRepo.save(a);
        return toDto(saved, userDirectory.getSummary(saved.getUserId()), null);
    }

    // ── Run integration ───────────────────────────────────────────────────────

    /**
     * What a run should carry for these employees: the APPROVED ones only.
     *
     * <p>Never PENDING_APPROVAL — an adjustment nobody has agreed to must not reach a payslip,
     * which is the entire point of the approval step.
     */
    public List<SalaryAdjustment> approvedFor(Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) return List.of();
        return adjustmentRepo.findByStatusAndUserIdIn(AdjustmentStatus.APPROVED, userIds);
    }

    /** One employee's approved adjustments, for a single-employee preview. */
    public List<SalaryAdjustment> approvedFor(Long userId) {
        return userId == null
                ? List.of()
                : adjustmentRepo.findByUserIdAndStatus(userId, AdjustmentStatus.APPROVED);
    }

    /**
     * Stamps the adjustments a run just paid. Called after the payslips are saved so {@code
     * payslipId} is known — which is what lets the employee go from the adjustment to the payslip
     * that proves it was paid.
     */
    @Transactional
    public void markPosted(List<SalaryAdjustment> adjustments, Long runId,
                           Map<Long, Long> payslipIdByUser) {
        if (adjustments == null || adjustments.isEmpty()) return;
        LocalDateTime now = LocalDateTime.now();
        for (SalaryAdjustment a : adjustments) {
            a.setStatus(AdjustmentStatus.POSTED);
            a.setPayrollRunId(runId);
            a.setPayslipId(payslipIdByUser.get(a.getUserId()));
            a.setPostedAt(now);
        }
        adjustmentRepo.saveAll(adjustments);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private SalaryAdjustment require(Long id) {
        return adjustmentRepo.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Salary adjustment not found: " + id));
    }

    /** Guards a transition, naming the state it actually found so the message is actionable. */
    private static void requireStatus(
            SalaryAdjustment a, AdjustmentStatus expected, String verb) {
        if (a.getStatus() != expected) {
            throw new IllegalStateException(
                    "Only an adjustment awaiting approval can be " + verb + " — this one is "
                            + a.getStatus().name().toLowerCase().replace('_', ' ') + ".");
        }
    }

    /**
     * Checks a proposed adjustment and turns it into its parts.
     *
     * <p>Validated as a whole before anything is written: an adjustment with one bad part is not
     * half-valid, and reporting the first problem found beats saving three of four parts.
     */
    private static List<AdjustmentLine> validateLines(
            Long userId, String reason, List<SalaryAdjustmentDTOs.LineRequest> requested) {
        if (userId == null) throw new IllegalArgumentException("An employee is required.");
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("A reason is required — it is what the employee sees.");
        }
        if (requested == null || requested.isEmpty()) {
            throw new IllegalArgumentException("An adjustment needs at least one line.");
        }

        List<AdjustmentLine> lines = new ArrayList<>();
        for (SalaryAdjustmentDTOs.LineRequest r : requested) {
            if (r == null) continue;
            if (r.type() == null) {
                throw new IllegalArgumentException("Every line needs a type.");
            }
            if (r.amount() == null || r.amount().signum() <= 0) {
                // Direction comes from the type, so a negative amount would silently invert it.
                throw new IllegalArgumentException(
                        "Every line's amount must be greater than zero — the type decides whether "
                                + "it is added or deducted.");
            }
            String label = r.label() == null || r.label().isBlank() ? reason.trim() : r.label().trim();
            lines.add(new AdjustmentLine(label, r.type(), r.amount()));
        }
        if (lines.isEmpty()) {
            throw new IllegalArgumentException("An adjustment needs at least one line.");
        }
        return lines;
    }

    /** The whole adjustment, signed: positive adds to pay, negative takes away. */
    private static BigDecimal netOf(List<AdjustmentLine> lines) {
        return lines.stream()
                .map(AdjustmentLine::signedAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * The adjustment's type when its parts agree on one, else null — a mixed adjustment genuinely
     * has no single type, and inventing one would mislabel it in every list.
     */
    private static AdjustmentType singleType(List<AdjustmentLine> lines) {
        AdjustmentType first = lines.get(0).getType();
        return lines.stream().allMatch(l -> l.getType() == first) ? first : null;
    }

    /** Run periods for the posted rows on this page, in one query instead of one per row. */
    private Map<Long, String> runPeriods(List<SalaryAdjustment> rows) {
        List<Long> runIds = rows.stream()
                .map(SalaryAdjustment::getPayrollRunId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (runIds.isEmpty()) return Map.of();
        Map<Long, String> out = new HashMap<>();
        for (com.gpr.common.entity.PayrollRun r : runRepo.findAllById(runIds)) {
            out.put(r.getId(), r.getPeriod());
        }
        return out;
    }

    /**
     * Nobody is told when an adjustment is raised, deliberately.
     *
     * <p>Not the employee: nothing has been agreed yet, and a message about money they may not get
     * is worse than silence. Not the approvers either — payroll has no way to address them.
     * wos-hr resolves "everyone holding this functionality" with a SQL join over the role tables
     * it owns ({@code NotificationClient.RECIPIENTS_SQL}); payroll's client only takes a single
     * user id, so there is no honest recipient to pass.
     *
     * <p>This method exists to hold that reasoning. It previously addressed
     * {@code approvedByUserId}, which is null until somebody decides — so every "awaiting
     * approval" notification was silently dropped by the client's null guard while looking, in the
     * code, like it worked.
     */
    private void notifyAwaitingApproval(SalaryAdjustment a) {
        log.info("Adjustment {} for user {} awaits approval ({})",
                a.getId(), a.getUserId(), a.getReason());
    }

    /** Tells the employee once it is actually agreed. */
    private void notifyApproved(SalaryAdjustment a) {
        notificationClient.notify(
                a.getCompanyId(), a.getUserId(), "SALARY_ADJUSTMENT",
                a.netAmount().signum() >= 0 ? "Pay adjustment approved" : "Pay deduction scheduled",
                a.getReason() + " — " + describe(a) + " on your next payslip.",
                "/dashboard/payroll");
    }

    private void notifyDecided(SalaryAdjustment a, boolean approved) {
        // Best-effort: the decision is the event; telling people is secondary.
        if (approved) {
            notifyApproved(a);
            return;
        }
        notificationClient.notify(
                a.getCompanyId(), a.getCreatedByUserId(), "SALARY_ADJUSTMENT",
                "Pay adjustment rejected",
                a.getReason() + " was not approved"
                        + (a.getDecisionNote() == null ? "." : " — " + a.getDecisionNote()),
                "/dashboard/salary-adjustments");
    }

    /** "₱2,575.00 will be added" / "₱300.00 will be deducted", from the net. */
    private static String describe(SalaryAdjustment a) {
        BigDecimal net = a.netAmount();
        return net.abs().toPlainString()
                + (net.signum() >= 0 ? " will be added to" : " will be deducted from");
    }

    private Dto toDto(SalaryAdjustment a, UserSummaryDto s, String runPeriod) {
        List<SalaryAdjustmentDTOs.LineDto> lines = a.effectiveLines().stream()
                .map(l -> new SalaryAdjustmentDTOs.LineDto(
                        l.getLabel(), l.getType(),
                        l.getType() != null && l.getType().earning(), l.getAmount()))
                .toList();
        UserSummaryDto approver = a.getApprovedByUserId() == null
                ? null : userDirectory.getSummary(a.getApprovedByUserId());
        return new Dto(
                a.getId(),
                a.getUserId(),
                displayName(s),
                s == null ? null : s.getEmail(),
                a.getType(),
                a.netAmount(),
                lines,
                a.getReason(),
                a.getStatus(),
                a.getSourceType(),
                a.getSourceId(),
                a.getPayrollRunId(),
                runPeriod,
                a.getPayslipId(),
                a.getPostedAt(),
                a.getApprovedByUserId(),
                displayName(approver),
                a.getApprovedAt(),
                a.getDecisionNote(),
                a.getCreatedByUserId(),
                a.getCreatedAt());

    }

    private static String displayName(UserSummaryDto s) {
        if (s == null) return null;
        if (s.getDisplayName() != null && !s.getDisplayName().isBlank()) return s.getDisplayName();
        String name = ((s.getFirstName() == null ? "" : s.getFirstName()) + " "
                + (s.getLastName() == null ? "" : s.getLastName())).trim();
        return name.isBlank() ? s.getEmail() : name;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
