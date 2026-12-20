package com.mkalki.cloudtaskapi.worker;

import com.mkalki.cloudtaskapi.job.JobApiTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Decision: an administrator's retry does not count against cloudtask.jobs.max-active-per-user.
 * The cap limits what a user submits. The operator action must not fail with 429 because the owner is at the cap.
 */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestPropertySource(properties = "cloudtask.jobs.max-active-per-user=2")
class AdminRetryActiveLimitIntegrationTest extends JobApiTestSupport {

    @Test
    void anAdminRetryWorksWhenTheOwnerIsAtTheCapAndTheOwnerCannotSubmitMoreAfterwards() throws Exception {
        String owner = registerAndLogin("cap-owner");
        String admin = registerAndLogin("cap-admin");
        jdbc.update("update users set role = 'ADMIN' where id = ?", userIdOf(admin));

        UUID dead = UUID.fromString(submitOk(owner, DEMO_JOB));
        jdbc.update("update jobs set status = 'DEAD', attempt = 3, finished_at = now() where id = ?", dead);
        submitOk(owner, DEMO_JOB);
        submitOk(owner, DEMO_JOB);
        submit(owner, DEMO_JOB).andExpect(status().isTooManyRequests());

        mockMvc.perform(post("/api/v1/admin/jobs/" + dead + "/retry").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk());

        assertThat(jdbc.queryForObject("select status from jobs where id = ?", String.class, dead)).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject(
                "select count(*) from jobs where owner_id = ? and status = 'PENDING'", Long.class, userIdOf(owner)))
                .as("three active jobs with a cap of two").isEqualTo(3);
        submit(owner, DEMO_JOB).andExpect(status().isTooManyRequests());
    }
}
