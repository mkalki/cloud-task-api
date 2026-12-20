package com.mkalki.cloudtaskapi.queue;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Administrator endpoint for the Redis queues. SecurityConfig restricts /api/v1/admin/** to ROLE_ADMIN. */
@Tag(name = "Admin", description = "Administrator endpoints. ROLE_ADMIN only.")
@RestController
@RequestMapping("/api/v1/admin/queues")
@Profile("api")
public class AdminQueueController {

    private final AdminQueueService service;

    public AdminQueueController(AdminQueueService service) {
        this.service = service;
    }

    @Operation(summary = "Queue depths.",
            description = "How many entries jobs:scheduled (waiting for run_at, including retry backoff), jobs:ready "
                    + "(runnable) and jobs:processing (held by a worker) hold. Redis is an accelerator, so the numbers "
                    + "can differ briefly from the database. The call is written to the audit log.")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "The three depths."),
            @ApiResponse(responseCode = "401", description = "Missing or invalid token."),
            @ApiResponse(responseCode = "403", description = "The caller is not an administrator.")
    })
    @GetMapping
    public QueueDepths depths() {
        return service.depths();
    }
}
