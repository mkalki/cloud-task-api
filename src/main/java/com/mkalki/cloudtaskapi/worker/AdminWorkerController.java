package com.mkalki.cloudtaskapi.worker;

import com.mkalki.cloudtaskapi.worker.dto.WorkerResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Administrator endpoints for workers. SecurityConfig restricts /api/v1/admin/** to ROLE_ADMIN. */
@Tag(name = "Admin", description = "Administrator endpoints. ROLE_ADMIN only.")
@RestController
@RequestMapping("/api/v1/admin/workers")
@Profile("api")
public class AdminWorkerController {

    private final AdminWorkerService service;

    public AdminWorkerController(AdminWorkerService service) {
        this.service = service;
    }

    @Operation(summary = "List live workers.",
            description = "Workers whose heartbeat is still fresh (a crashed worker drops out about 15 seconds "
                    + "after its last heartbeat). runningJobs is the count at the worker's last heartbeat. "
                    + "The call is written to the audit log.")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "The live workers, oldest start first."),
            @ApiResponse(responseCode = "401", description = "Missing or invalid token."),
            @ApiResponse(responseCode = "403", description = "The caller is not an administrator.")
    })
    @GetMapping
    public List<WorkerResponse> list() {
        return service.listLiveWorkers();
    }
}
