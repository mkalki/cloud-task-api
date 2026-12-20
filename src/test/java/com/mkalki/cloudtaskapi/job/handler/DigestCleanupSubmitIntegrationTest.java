package com.mkalki.cloudtaskapi.job.handler;

import com.mkalki.cloudtaskapi.job.JobApiTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Submit-time rules of tasks.daily-digest and maintenance.cleanup, through the real HTTP stack and security chain. */
@SpringBootTest
@AutoConfigureMockMvc
class DigestCleanupSubmitIntegrationTest extends JobApiTestSupport {

    private static final String ADMIN_ONLY = "maintenance.cleanup with scope GLOBAL requires the ADMIN role";

    private static String job(String type, String payload) {
        return "{\"type\": \"" + type + "\", \"payload\": " + payload + "}";
    }

    private String registerAdmin() throws Exception {
        String token = registerAndLogin("cleanup-admin");
        makeAdmin(token);
        return token;
    }

    private void makeAdmin(String token) {
        jdbc.update("update users set role = 'ADMIN' where id = ?", userIdOf(token));
    }

    @Test
    void theDigestAcceptsAnEmptyPayloadAndNoPayload() throws Exception {
        String token = registerAndLogin("digest-ok");

        submit(token, job("tasks.daily-digest", "{}")).andExpect(status().isCreated());
        submit(token, "{\"type\": \"tasks.daily-digest\"}").andExpect(status().isCreated());

        assertThat(jobCountFor(token)).isEqualTo(2);
    }

    @Test
    void theDigestRejectsAnyFieldAndNonObjectPayloadsWith400AndStoresNothing() throws Exception {
        String token = registerAndLogin("digest-bad");

        submit(token, job("tasks.daily-digest", "{\"hour\": 9}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("tasks.daily-digest takes no payload fields. Send {} or no payload"));
        submit(token, job("tasks.daily-digest", "[1]"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("tasks.daily-digest payload must be a JSON object"));

        assertThat(jobCountFor(token)).isZero();
    }

    @Test
    void anOrdinaryUserMaySubmitTheOwnerScope() throws Exception {
        String token = registerAndLogin("cleanup-owner");

        submit(token, "{\"type\": \"maintenance.cleanup\"}").andExpect(status().isCreated());
        submit(token, job("maintenance.cleanup", "{\"scope\": \"OWNER\", \"olderThanDays\": 7}"))
                .andExpect(status().isCreated());

        assertThat(jobCountFor(token)).isEqualTo(2);
    }

    @Test
    void theGlobalScopeIsForbiddenForAnOrdinaryUserAndNothingIsStored() throws Exception {
        String token = registerAndLogin("cleanup-global-user");

        submit(token, job("maintenance.cleanup", "{\"scope\": \"GLOBAL\"}"))
                .andExpect(status().isForbidden())
                .andExpect(content().string(ADMIN_ONLY));

        assertThat(jobCountFor(token)).isZero();
    }

    @Test
    void theGlobalScopeIsAcceptedForAnAdmin() throws Exception {
        String admin = registerAdmin();

        submit(admin, job("maintenance.cleanup", "{\"scope\": \"GLOBAL\", \"olderThanDays\": 90}"))
                .andExpect(status().isCreated());

        assertThat(jobCountFor(admin)).isEqualTo(1);
    }

    @Test
    void theRoleIsReadFromTheDatabaseOnEveryRequest() throws Exception {
        String token = registerAndLogin("cleanup-promoted");
        String body = job("maintenance.cleanup", "{\"scope\": \"GLOBAL\"}");

        submit(token, body).andExpect(status().isForbidden());
        makeAdmin(token);
        submit(token, body).andExpect(status().isCreated());
    }

    @Test
    void aBadPayloadIsA400EvenWhenTheScopeIsAlsoForbidden() throws Exception {
        String token = registerAndLogin("cleanup-400-first");

        submit(token, job("maintenance.cleanup", "{\"scope\": \"GLOBAL\", \"olderThanDays\": 0}"))
                .andExpect(status().isBadRequest());

        assertThat(jobCountFor(token)).isZero();
    }

    @Test
    void invalidCleanupPayloadsAreAnsweredWith400AndAClearMessage() throws Exception {
        String token = registerAndLogin("cleanup-bad");

        submit(token, job("maintenance.cleanup", "{\"olderThanDays\": 0}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("maintenance.cleanup olderThanDays must be a whole number from 1 to 3650"));
        submit(token, job("maintenance.cleanup", "{\"olderThanDays\": 3651}"))
                .andExpect(status().isBadRequest());
        submit(token, job("maintenance.cleanup", "{\"olderThanDays\": \"30\"}"))
                .andExpect(status().isBadRequest());
        submit(token, job("maintenance.cleanup", "{\"scope\": \"EVERYONE-secret-71\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("maintenance.cleanup scope must be OWNER or GLOBAL"));
        submit(token, job("maintenance.cleanup", "{\"tableName\": \"users\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(
                        "maintenance.cleanup payload has an unknown field. Allowed fields: [olderThanDays, scope]"));
        submit(token, job("maintenance.cleanup", "[]"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("maintenance.cleanup payload must be a JSON object"));

        assertThat(jobCountFor(token)).isZero();
    }

    @Test
    void theUnknownTypeMessageListsEveryHandler() throws Exception {
        String token = registerAndLogin("handler-list");

        submit(token, "{\"type\": \"no.such.type\"}")
                .andExpect(status().isBadRequest())
                .andExpect(content().string(
                        "Unknown job type. Valid types: [demo.work, http.webhook, maintenance.cleanup, tasks.daily-digest]"));
    }
}
