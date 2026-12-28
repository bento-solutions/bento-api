package com.bento.crm.payroll;

import com.bento.crm.payroll.DeclarationDtos.*;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

/** HR plan step 5: Declarations (CNSS BDS, monthly IR, annual DTS) and the CIMR payment. Read with PAYROLL_READ, act with PAYROLL_WRITE. */
@RestController
@RequestMapping("/payroll-declarations")
@RequiredArgsConstructor
public class PayrollDeclarationController {

    private static final String READ = "hasAuthority('PAYROLL_READ')";
    private static final String WRITE = "hasAuthority('PAYROLL_WRITE')";
    /** A préétabli is a few hundred bytes per insured: 5 MB is far more than any company needs (DAMANCOM's own limit). */
    private static final long MAX_PREETABLI = 5L * 1024 * 1024;

    private final PayrollDeclarationService declarations;
    private final DeclarationPdfService pdfs;
    private final PayrollContributionsService contributions;

    @GetMapping
    @PreAuthorize(READ)
    public Overview overview(@RequestParam int year) {
        return declarations.overview(year);
    }

    /**
     * The contributions and income tax in Excel, due and paid, per employee, month and contribution. period: YYYY-MM or YYYY;
     * contributions: CNSS, AMO, CIMR, IR, FAMILY_ALLOWANCE, TRAINING_TAX (none: all). The payments posted in the ledger
     * need its own right.
     */
    @GetMapping("/contributions.xlsx")
    @PreAuthorize(READ)
    public ResponseEntity<byte[]> contributions(@RequestParam String period, @RequestParam(required = false) List<String> contributions,
                                                @RequestParam(defaultValue = "false") boolean family,
                                                @RequestParam(required = false) String lang, Authentication auth) {
        boolean ledger = auth.getAuthorities().stream().anyMatch(a -> "LEDGER_READ".equals(a.getAuthority()));
        return PayrollExcelService.response(this.contributions.file(period, contributions, family, lang, ledger));
    }

    @GetMapping("/employer")
    @PreAuthorize(READ)
    public Employer employer() {
        return declarations.employer();
    }

    @PutMapping("/employer/commune")
    @PreAuthorize(WRITE)
    public Employer commune(@RequestBody CommuneRequest r) {
        return declarations.saveCommune(r.communeCode());
    }

    @GetMapping("/communes")
    @PreAuthorize(READ)
    public List<Commune> communes(@RequestParam(required = false) String q) {
        return declarations.communes(q);
    }

    // ── CNSS ──

    @GetMapping("/cnss/{period}")
    @PreAuthorize(READ)
    public Cnss cnss(@PathVariable String period) {
        return declarations.cnss(period);
    }

    @PostMapping(value = "/cnss/{period}/preetabli", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(WRITE)
    public Cnss preetabli(@PathVariable String period, @RequestParam("file") MultipartFile file) throws IOException {
        if (file.isEmpty()) throw new IllegalArgumentException("The file is empty");
        if (file.getSize() > MAX_PREETABLI) throw new IllegalArgumentException("The file is too large for a préétabli");
        return declarations.importPreetabli(period, file.getOriginalFilename(), file.getBytes());
    }

    @PostMapping("/cnss/{period}/prepare")
    @PreAuthorize(WRITE)
    public Cnss prepare(@PathVariable String period) {
        return declarations.prepare(period);
    }

    @PutMapping("/cnss/lines/{lineId}")
    @PreAuthorize(WRITE)
    public Cnss line(@PathVariable UUID lineId, @Valid @RequestBody LineUpdate u) {
        return declarations.updateLine(lineId, u);
    }

    @GetMapping("/cnss/{period}/file")
    @PreAuthorize(WRITE)
    public ResponseEntity<byte[]> cnssFile(@PathVariable String period) {
        return download(declarations.cnssFile(period), MediaType.TEXT_PLAIN);
    }

    // ── IR ──

    @GetMapping("/ir/{period}")
    @PreAuthorize(READ)
    public Ir ir(@PathVariable String period) {
        return declarations.ir(period);
    }

    @GetMapping("/ir/{period}/pdf")
    @PreAuthorize(READ)
    public ResponseEntity<byte[]> irPdf(@PathVariable String period) {
        return download(pdfs.ir(period), MediaType.APPLICATION_PDF);
    }

    // ── CIMR ──

    @GetMapping("/cimr/{period}")
    @PreAuthorize(READ)
    public Cimr cimr(@PathVariable String period) {
        return declarations.cimr(period);
    }

    // ── DTS ──

    @GetMapping("/dts/{year}")
    @PreAuthorize(READ)
    public Dts dts(@PathVariable int year) {
        return declarations.dts(year);
    }

    @GetMapping("/dts/{year}/file")
    @PreAuthorize(WRITE)
    public ResponseEntity<byte[]> dtsFile(@PathVariable int year) {
        return download(declarations.dtsFile(year), MediaType.APPLICATION_XML);
    }

    @PutMapping("/exempt-natures/{lineCode}")
    @PreAuthorize(WRITE)
    public ResponseEntity<Void> nature(@PathVariable String lineCode, @Valid @RequestBody NatureRequest r) {
        declarations.setExemptNature(lineCode, r.natureCode());
        return ResponseEntity.noContent().build();
    }

    // ── Status ──

    @PutMapping("/{kind}/{period}/status")
    @PreAuthorize(WRITE)
    public State status(@PathVariable String kind, @PathVariable String period, @Valid @RequestBody StatusRequest r) {
        return declarations.setStatus(kind, period, r);
    }

    private static ResponseEntity<byte[]> download(PayslipPdfService.File f, MediaType type) {
        return ResponseEntity.ok().contentType(type)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(f.name()).build().toString())
                .body(f.content());
    }
}
