package com.gpr.payroll.controller;

import com.gpr.payroll.dto.SalaryAdjustmentDTOs.BatchCreateRequest;
import com.gpr.payroll.dto.SalaryAdjustmentDTOs.CreateRequest;
import com.gpr.payroll.dto.SalaryAdjustmentDTOs.DecisionRequest;
import com.gpr.payroll.dto.SalaryAdjustmentDTOs.Dto;
import com.gpr.payroll.dto.SalaryAdjustmentDTOs.Summary;
import com.gpr.payroll.dto.SalaryAdjustmentDTOs.UpdateRequest;
import com.gpr.payroll.enums.AdjustmentStatus;
import com.gpr.payroll.enums.AdjustmentType;
import com.gpr.payroll.service.SalaryAdjustmentService;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/**
 * One-off pay adjustments, admin-facing.
 *
 * <p>Mapped under {@code /salary-adjustments}, which the service's {@code /api/payroll}
 * context-path makes {@code /api/payroll/salary-adjustments} — a sub-resource, so it carries a
 * class-level path (unlike {@link PayrollController}, which is the payroll root).
 */
@RestController
@RequestMapping("/salary-adjustments")
@RequiredArgsConstructor
public class SalaryAdjustmentController {

    private static final String CAN_VIEW =
            "hasRole('ADMIN') or hasAuthority('SALARY_ADJUSTMENTS:VIEW_ALL') "
                    + "or hasAuthority('SALARY_ADJUSTMENTS:MANAGE')";
    private static final String CAN_MANAGE =
            "hasRole('ADMIN') or hasAuthority('SALARY_ADJUSTMENTS:MANAGE')";
    private static final String CAN_APPROVE =
            "hasRole('ADMIN') or hasAuthority('SALARY_ADJUSTMENTS:APPROVE')";

    private final SalaryAdjustmentService service;

    @GetMapping
    @PreAuthorize(CAN_VIEW)
    public ResponseEntity<Page<Dto>> list(
            @RequestParam(required = false) AdjustmentStatus status,
            @RequestParam(required = false) AdjustmentType type,
            @RequestParam(required = false) Long userId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ResponseEntity.ok(service.list(status, type, userId, page, size));
    }

    /** Stat cards. Separate from the list so the figures cover every row, not just the page. */
    @GetMapping("/summary")
    @PreAuthorize(CAN_VIEW)
    public ResponseEntity<Summary> summary() {
        return ResponseEntity.ok(service.summary());
    }

    @GetMapping("/{id}")
    @PreAuthorize(CAN_VIEW)
    public ResponseEntity<Dto> get(@PathVariable Long id) {
        return ResponseEntity.ok(service.get(id));
    }

    @PostMapping
    @PreAuthorize(CAN_MANAGE)
    public ResponseEntity<Dto> create(@RequestBody CreateRequest body) {
        return ResponseEntity.ok(service.create(body));
    }

    /**
     * Several adjustments decided together, applied atomically — one pass over an employee's pay
     * package usually produces more than one, and half of them landing is worse than none.
     */
    @PostMapping("/batch")
    @PreAuthorize(CAN_MANAGE)
    public ResponseEntity<List<Dto>> createBatch(@RequestBody BatchCreateRequest body) {
        return ResponseEntity.ok(service.createAll(body.adjustments()));
    }

    @PutMapping("/{id}")
    @PreAuthorize(CAN_MANAGE)
    public ResponseEntity<Dto> update(@PathVariable Long id, @RequestBody UpdateRequest body) {
        return ResponseEntity.ok(service.update(id, body));
    }

    /**
     * Agrees to a proposed adjustment. Only after this will a payroll run carry it.
     *
     * <p>Gated on its own authority, not on MANAGE: building an adjustment and agreeing to it are
     * meant to be separable, so a company can grant one without the other.
     */
    @PostMapping("/{id}/approve")
    @PreAuthorize(CAN_APPROVE)
    public ResponseEntity<Dto> approve(
            @PathVariable Long id,
            @RequestBody(required = false) DecisionRequest body) {
        return ResponseEntity.ok(service.approve(id, body == null ? null : body.note()));
    }

    /** Turns one down. The note is required — it is what tells the author what to change. */
    @PostMapping("/{id}/reject")
    @PreAuthorize(CAN_APPROVE)
    public ResponseEntity<Dto> reject(
            @PathVariable Long id,
            @RequestBody(required = false) DecisionRequest body) {
        return ResponseEntity.ok(service.reject(id, body == null ? null : body.note()));
    }

    /**
     * Withdraws an adjustment that has not been paid. Not a delete: it is a decision someone made
     * about an employee's pay, and the record of having withdrawn it is worth keeping.
     */
    @PostMapping("/{id}/void")
    @PreAuthorize(CAN_MANAGE)
    public ResponseEntity<Dto> voidAdjustment(@PathVariable Long id) {
        return ResponseEntity.ok(service.voidAdjustment(id));
    }
}
