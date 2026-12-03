package com.gpr.payroll.controller;

import com.gpr.payroll.dto.SalaryAdjustmentDTOs.Dto;
import com.gpr.payroll.dto.SalaryAdjustmentDTOs.InternalPostRequest;
import com.gpr.payroll.dto.SalaryAdjustmentDTOs.RetroRequest;
import com.gpr.payroll.dto.SalaryAdjustmentDTOs.RetroResult;
import com.gpr.payroll.service.SalaryAdjustmentService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/**
 * Service-to-service bridge for posting a pay adjustment — used by wos-hr when a salary dispute is
 * approved, and the same door expense reimbursement will come through.
 *
 * <p>Guarded by the shared internal token: whitelisted from JWT auth in {@code SecurityConfig}
 * (the caller has no user token) but gated here, the same way wos-hr's
 * {@code InternalAccountController} is.
 */
@RestController
@RequestMapping("/internal/salary-adjustments")
@RequiredArgsConstructor
public class InternalSalaryAdjustmentController {

    private final SalaryAdjustmentService service;

    @Value("${internal.service-token:wos-internal-dev-token}")
    private String internalToken;

    @PostMapping
    public ResponseEntity<Dto> post(
            @RequestBody InternalPostRequest body,
            @RequestHeader(value = "X-Internal-Token", required = false) String token) {
        guard(token);
        return ResponseEntity.ok(service.postFromSource(body));
    }

    /**
     * Back pay owed when a salary change takes effect in periods that have already been paid.
     * Payroll computes it rather than wos-hr because only payroll knows what was actually paid —
     * which runs were released, and what each one prorated the basic to.
     *
     * <p>{@code dryRun} returns the figure without creating anything, which is how the dialog shows
     * the amount before the approver commits to it.
     */
    @PostMapping("/retro")
    public ResponseEntity<RetroResult> retro(
            @RequestBody RetroRequest body,
            @RequestHeader(value = "X-Internal-Token", required = false) String token) {
        guard(token);
        return ResponseEntity.ok(service.postRetro(body));
    }

    private void guard(String token) {
        if (internalToken == null || !internalToken.equals(token)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid internal token");
        }
    }
}
