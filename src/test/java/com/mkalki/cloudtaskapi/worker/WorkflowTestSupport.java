package com.mkalki.cloudtaskapi.worker;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Helpers for the workflow integration tests. Subclasses carry @WorkerTestContext. */
abstract class WorkflowTestSupport extends WorkerTestSupport {

    protected static final String WORKFLOWS = "/api/v1/workflows";

    /** Runs after WorkerTestSupport.cleanSlate, which already deleted every job (and with them every edge). */
    @BeforeEach
    void deleteWorkflows() {
        jdbc.update("delete from workflows");
    }

    /** A job of a workflow, as JSON. */
    protected static String job(String key, String type, String payload, int priority, int maxAttempts) {
        return """
                {"key": "%s", "type": "%s", "payload": %s, "priority": %d, "maxAttempts": %d}
                """.formatted(key, type, payload, priority, maxAttempts);
    }

    /** a -> (b, c) -> d with the given jobs (keys must be a, b, c, d). */
    protected static String diamond(String a, String b, String c, String d) {
        return """
                {"name": "diamond",
                 "jobs": [%s, %s, %s, %s],
                 "dependencies": [{"from": "a", "to": "b"}, {"from": "a", "to": "c"},
                                  {"from": "b", "to": "d"}, {"from": "c", "to": "d"}]}
                """.formatted(a, b, c, d);
    }

    protected ResultActions submitWorkflow(String userToken, String body) throws Exception {
        return mockMvc.perform(post(WORKFLOWS)
                .header("Authorization", "Bearer " + userToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    /** Submits a workflow that must be accepted and returns the response body. */
    protected String submitWorkflowOk(String userToken, String body) throws Exception {
        return submitWorkflow(userToken, body)
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
    }

    protected ResultActions getWorkflow(String userToken, String id) throws Exception {
        return mockMvc.perform(get(WORKFLOWS + "/" + id).header("Authorization", "Bearer " + userToken));
    }

    protected ResultActions cancelWorkflow(String userToken, String id) throws Exception {
        return mockMvc.perform(post(WORKFLOWS + "/" + id + "/cancel").header("Authorization", "Bearer " + userToken));
    }

    protected String workflowStatus(String userToken, String id) throws Exception {
        String body = getWorkflow(userToken, id)
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.status");
    }

    protected static String workflowIdOf(String response) {
        return JsonPath.read(response, "$.id");
    }

    protected static UUID jobIdOf(String response, String key) {
        List<String> ids = JsonPath.read(response, "$.jobs[?(@.key == '" + key + "')].jobId");
        return UUID.fromString(ids.get(0));
    }

    protected int pendingParentsOf(UUID id) {
        return jdbc.queryForObject("select pending_parents from jobs where id = ?", Integer.class, id);
    }

    protected String lockedByOf(UUID id) {
        return jdbc.queryForObject("select locked_by from jobs where id = ?", String.class, id);
    }

    protected Timestamp timeOf(String column, UUID id) {
        return jdbc.queryForObject("select " + column + " from jobs where id = ?", Timestamp.class, id);
    }

    protected long auditRows(String action, String userToken) {
        return jdbc.queryForObject(
                "select count(*) from audit_logs where action = ? and user_id = ?",
                Long.class, action, userIdOf(userToken));
    }
}
