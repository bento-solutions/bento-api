package com.bento.crm.payroll;

import com.bento.crm.payroll.RecruitmentDtos.Application;
import com.bento.crm.payroll.RecruitmentDtos.PublicOpening;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartHttpServletRequest;

import java.util.Map;

/**
 * The public application form of an opening. No sign-in: the unguessable link is the credential, and HR can close it.
 * Whitelisted in SecurityConfig and TenantFilterInterceptor; sending is limited per address in RateLimitFilter.
 */
@RestController
@RequestMapping("/public/applications/{token}")
@RequiredArgsConstructor
@Tag(name = "HR")
public class PublicApplicationController {

    private final RecruitmentIntakeService intake;

    @GetMapping
    public ResponseEntity<PublicOpening> opening(@PathVariable String token) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(intake.publicOpening(token));
    }

    /** application: the answers as JSON. cv: the CV. document-{id}: one file for each document asked for. */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Boolean> apply(@PathVariable String token, @Valid @RequestPart(value = "application", required = false) Application application,
                                      MultipartHttpServletRequest request) {
        var files = new java.util.HashMap<>(request.getMultiFileMap());
        files.remove("application"); // the JSON part itself, which browsers send as a blob
        intake.apply(token, application, files);
        return Map.of("received", true);
    }
}
