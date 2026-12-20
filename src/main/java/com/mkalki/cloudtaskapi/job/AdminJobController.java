package com.mkalki.cloudtaskapi.job;

import com.mkalki.cloudtaskapi.job.dto.AdminJobResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.data.domain.Page;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** Administrator endpoints for the dead-letter queue. SecurityConfig restricts /api/v1/admin/** to ROLE_ADMIN. */
@Tag(name = "Admin", description = "Administrator endpoints. ROLE_ADMIN only.")
@RestController
@RequestMapping("/api/v1/admin/jobs")
@Profile("api")
public class AdminJobController {

    private final AdminJobService service;

    public AdminJobController(AdminJobService service) {
        this.service = service;
    }

    @Operation(summary = "List jobs of all users by status.",
            description = "The dead-letter queue is the DEAD status, so status defaults to DEAD. Jobs of every owner are "
                    + "listed, most recently changed first, without payloads. The call is written to the audit log.")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "A page of jobs."),
            @ApiResponse(responseCode = "400", description = "Invalid page, size or status."),
            @ApiResponse(responseCode = "401", description = "Missing or invalid token."),
            @ApiResponse(responseCode = "403", description = "The caller is not an administrator.")
    })
    @GetMapping
    public Page<AdminJobResponse> list(
            @Parameter(description = "Only jobs in this status.")
            @RequestParam(defaultValue = "DEAD") JobStatus status,
            @Parameter(description = "Zero-based page index.")
            @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "Page size, 1 to 100.")
            @RequestParam(defaultValue = "20") int size) {
        return service.list(status, page, size);
    }

    @Operation(summary = "Retry a dead job.",
            description = "Moves a DEAD job back to PENDING with attempt 0, to run now. Earlier attempts stay as history. "
                    + "Does not count against the owner's active-job limit. The call is written to the audit log.")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "The job is PENDING again."),
            @ApiResponse(responseCode = "401", description = "Missing or invalid token."),
            @ApiResponse(responseCode = "403", description = "The caller is not an administrator."),
            @ApiResponse(responseCode = "404", description = "No such job."),
            @ApiResponse(responseCode = "409", description = "The job is not DEAD.")
    })
    @PostMapping("/{id}/retry")
    public AdminJobResponse retry(@Parameter(description = "Job id (UUID).") @PathVariable UUID id) {
        return service.retry(id);
    }

    @Operation(summary = "Delete a dead job.",
            description = "Permanently removes a DEAD job and its attempts. Any other status returns 409. "
                    + "The call is written to the audit log.")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "204", description = "The job was deleted."),
            @ApiResponse(responseCode = "401", description = "Missing or invalid token."),
            @ApiResponse(responseCode = "403", description = "The caller is not an administrator."),
            @ApiResponse(responseCode = "404", description = "No such job."),
            @ApiResponse(responseCode = "409", description = "The job is not DEAD.")
    })
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@Parameter(description = "Job id (UUID).") @PathVariable UUID id) {
        service.delete(id);
        return ResponseEntity.noContent().build();
    }
}
