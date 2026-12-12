package com.bento.crm.cashplan;

import com.bento.crm.common.security.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** GET /bank/cash-forecast: realistic and estimated income and expenses, month by month. */
@RestController
@RequestMapping("/bank/cash-forecast")
@RequiredArgsConstructor
@Tag(name = "Bank")
public class CashForecastController {

    private final CashForecastService service;

    @GetMapping
    @PreAuthorize("hasAuthority('PAYMENTS_READ')")
    @Operation(summary = "Cash forecast",
            description = "Month by month: realistic income (open invoices, moved by each customer's usual delay; recurring "
                    + "invoices), estimated income (won and open deals, weighted), realistic expenses (bills, fixed charges, "
                    + "payroll, orders) and estimated expenses (VAT, corporate tax, other taxes, provisions), with the balance")
    public CashForecastService.Forecast forecast(@RequestParam(defaultValue = "6") int months) {
        return service.forecast(months);
    }

    @GetMapping("/settings")
    @PreAuthorize("hasAuthority('PAYMENTS_READ')")
    public CashForecastService.Settings settings() {
        return service.settings();
    }

    @PutMapping("/settings")
    @PreAuthorize("hasAuthority('ADMIN_ACCESS')")
    public CashForecastService.Settings saveSettings(@RequestBody CashForecastService.Settings settings) {
        return service.saveSettings(settings, CurrentUser.idOrNull());
    }
}
