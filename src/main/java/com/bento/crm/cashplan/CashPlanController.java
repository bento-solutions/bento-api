package com.bento.crm.cashplan;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;

@RestController
@RequestMapping("/bank/cash-plan")
@RequiredArgsConstructor
@Tag(name = "Bank")
public class CashPlanController {

    private final CashPlanService service;

    @GetMapping
    @PreAuthorize("hasAuthority('PAYMENTS_READ')")
    @Operation(summary = "Cash plan",
            description = "Cash today and, week by week, what is expected in and out: open invoices and bills, recurring "
                    + "invoices, fixed charges, open deals, purchase orders, VAT and taxes; each week red, blue or green "
                    + "against the band")
    public CashPlanDtos.Plan plan(@RequestParam(defaultValue = "12") int months,
                                  @RequestParam(required = false) BigDecimal band,
                                  @RequestParam(defaultValue = "true") boolean pipeline) {
        return service.plan(months, band, pipeline);
    }
}
