package com.bento.crm.access;

import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Settings → Access management: each user's job role and access roles, the job roles, and the log of changes. */
@RestController
@RequiredArgsConstructor
@Tag(name = "Access management")
public class AccessController {

    private static final String MANAGE = "hasAuthority('ACCESS_MANAGE')";

    private final AccessService access;

    @GetMapping("/access")
    @PreAuthorize(MANAGE)
    public AccessDtos.Overview overview() {
        return access.overview();
    }

    @PutMapping("/access/users/{id}")
    @PreAuthorize(MANAGE)
    public AccessDtos.UserAccess assign(@PathVariable UUID id, @RequestBody AccessDtos.AssignRequest req) {
        return access.assign(id, req);
    }

    @DeleteMapping("/access/users/{id}")
    @PreAuthorize(MANAGE)
    public AccessDtos.UserAccess clear(@PathVariable UUID id) {
        return access.clear(id);
    }

    @GetMapping("/access/job-roles")
    @PreAuthorize(MANAGE)
    public List<AccessDtos.JobRole> jobRoles() {
        return access.jobRoles();
    }

    @PostMapping("/access/job-roles")
    @PreAuthorize(MANAGE)
    public ResponseEntity<AccessDtos.JobRole> createJobRole(@RequestBody AccessDtos.JobRoleRequest req) {
        return ResponseEntity.status(201).body(access.createJobRole(req));
    }

    @PutMapping("/access/job-roles/{id}")
    @PreAuthorize(MANAGE)
    public AccessDtos.JobRole updateJobRole(@PathVariable UUID id, @RequestBody AccessDtos.JobRoleRequest req) {
        return access.updateJobRole(id, req);
    }

    @PostMapping("/access/job-roles/{id}/reset")
    @PreAuthorize(MANAGE)
    public AccessDtos.JobRole resetJobRole(@PathVariable UUID id) {
        return access.resetJobRole(id);
    }

    @DeleteMapping("/access/job-roles/{id}")
    @PreAuthorize(MANAGE)
    public ResponseEntity<Void> archiveJobRole(@PathVariable UUID id) {
        access.archiveJobRole(id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/access/audit")
    @PreAuthorize(MANAGE)
    public List<AccessDtos.AuditEntry> audit(@RequestParam(defaultValue = "100") int limit) {
        return access.audit(limit);
    }
}
