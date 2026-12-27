package com.mkalki.cloudtaskapi.workflow;

import com.mkalki.cloudtaskapi.workflow.dto.CreateWorkflowRequest;
import com.mkalki.cloudtaskapi.workflow.dto.WorkflowResponse;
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
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.UUID;

@Tag(name = "Workflows",
        description = "Submit a graph of jobs that run in dependency order. Workflows are private to their owner.")
@RestController
@RequestMapping("/api/v1/workflows")
@Profile("api")
public class WorkflowController {

    private final WorkflowService workflowService;

    public WorkflowController(WorkflowService workflowService) {
        this.workflowService = workflowService;
    }

    @Operation(summary = "Submit a workflow.",
            description = "Jobs without dependencies start at once. A job runs when all jobs it depends on have "
                    + "succeeded; jobs whose parents are done run in parallel. If a job ends DEAD, every job that "
                    + "depends on it becomes UPSTREAM_FAILED.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
                    content = @Content(examples = @ExampleObject(name = "Diamond", value = """
                            {"name": "diamond",
                             "jobs": [
                               {"key": "a", "type": "demo.work", "payload": {"durationMs": 500}},
                               {"key": "b", "type": "demo.work", "payload": {"durationMs": 500}},
                               {"key": "c", "type": "demo.work", "payload": {"durationMs": 500}},
                               {"key": "d", "type": "demo.work", "payload": {"durationMs": 500}}],
                             "dependencies": [
                               {"from": "a", "to": "b"}, {"from": "a", "to": "c"},
                               {"from": "b", "to": "d"}, {"from": "c", "to": "d"}]}
                            """))))
    @ApiResponses(value = {
            @ApiResponse(responseCode = "201", description = "Workflow created."),
            @ApiResponse(responseCode = "400", description = "Invalid job, unknown or duplicate key, self-dependency, "
                    + "duplicate dependency, or more than 100 jobs or 500 dependencies."),
            @ApiResponse(responseCode = "401", description = "Missing or invalid token."),
            @ApiResponse(responseCode = "403", description = "A job asks for something this user may not do."),
            @ApiResponse(responseCode = "413", description = "A payload is larger than 64 KB, or the body is larger "
                    + "than 1 MB."),
            @ApiResponse(responseCode = "422", description = "The dependencies contain a cycle. The message names it."),
            @ApiResponse(responseCode = "429", description = "Rate limit hit, or the workflow would exceed the "
                    + "active-job limit.")
    })
    @PostMapping
    public ResponseEntity<WorkflowResponse> submit(@Valid @RequestBody CreateWorkflowRequest request) {
        WorkflowResponse response = workflowService.submit(request);
        return ResponseEntity.created(URI.create("/api/v1/workflows/" + response.id())).body(response);
    }

    @Operation(summary = "Get a workflow.",
            description = "The derived workflow status, every job with its status, and the dependencies.")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "The workflow."),
            @ApiResponse(responseCode = "404", description = "No such workflow for this user.")
    })
    @GetMapping("/{id}")
    public WorkflowResponse get(@Parameter(description = "Workflow id (UUID).") @PathVariable UUID id) {
        return workflowService.get(id);
    }

    @Operation(summary = "Cancel a workflow.",
            description = "Cancels every job that has not finished. Cancelling a cancelled workflow succeeds "
                    + "without change. A workflow that already succeeded or failed returns 409.")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "The workflow is CANCELLED."),
            @ApiResponse(responseCode = "404", description = "No such workflow for this user."),
            @ApiResponse(responseCode = "409", description = "The workflow already finished.")
    })
    @PostMapping("/{id}/cancel")
    public WorkflowResponse cancel(@Parameter(description = "Workflow id (UUID).") @PathVariable UUID id) {
        return workflowService.cancel(id);
    }
}
