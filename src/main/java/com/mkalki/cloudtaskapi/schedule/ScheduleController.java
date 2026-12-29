package com.mkalki.cloudtaskapi.schedule;

import com.mkalki.cloudtaskapi.schedule.dto.CreateScheduleRequest;
import com.mkalki.cloudtaskapi.schedule.dto.ScheduleResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;
import java.util.UUID;

@Tag(name = "Schedules",
        description = "Recurring jobs. A schedule submits a job every time its cron expression fires. "
                + "Schedules are private to their owner.")
@RestController
@RequestMapping("/api/v1/schedules")
@Profile("api")
public class ScheduleController {

    private final ScheduleService scheduleService;

    public ScheduleController(ScheduleService scheduleService) {
        this.scheduleService = scheduleService;
    }

    @Operation(summary = "Create a schedule.",
            description = "Each fire submits a normal job for the owner. If the system was down and several fires "
                    + "were missed, only the latest missed fire creates a job. The cron has six fields "
                    + "(second minute hour day-of-month month day-of-week) and may fire at most once a minute.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
                    content = @Content(examples = @ExampleObject(name = "Weekdays at 09:00 Berlin time", value = """
                            {"type": "demo.work", "payload": {"durationMs": 500}, "priority": 5,
                             "cron": "0 0 9 * * MON-FRI", "timezone": "Europe/Berlin"}
                            """))))
    @ApiResponses(value = {
            @ApiResponse(responseCode = "201", description = "Schedule created."),
            @ApiResponse(responseCode = "400", description = "Invalid cron, time zone, job type or payload."),
            @ApiResponse(responseCode = "401", description = "Missing or invalid token."),
            @ApiResponse(responseCode = "403", description = "The payload asks for something this user may not do."),
            @ApiResponse(responseCode = "413", description = "The request body is larger than 72 KB."),
            @ApiResponse(responseCode = "429", description = "Rate limit hit, or the schedule limit is reached.")
    })
    @PostMapping
    public ResponseEntity<ScheduleResponse> create(@Valid @RequestBody CreateScheduleRequest request) {
        ScheduleResponse response = scheduleService.create(request);
        return ResponseEntity.created(URI.create("/api/v1/schedules/" + response.id())).body(response);
    }

    @Operation(summary = "List your schedules.", description = "All of the caller's schedules, oldest first.")
    @ApiResponse(responseCode = "200", description = "The schedules.")
    @GetMapping
    public List<ScheduleResponse> list() {
        return scheduleService.list();
    }

    @Operation(summary = "Delete a schedule.",
            description = "Stops future fires. Jobs the schedule already created keep running.")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "204", description = "The schedule is deleted."),
            @ApiResponse(responseCode = "404", description = "No such schedule for this user.")
    })
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@Parameter(description = "Schedule id (UUID).") @PathVariable UUID id) {
        scheduleService.delete(id);
        return ResponseEntity.noContent().build();
    }
}
