package com.mkalki.cloudtaskapi.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mkalki.cloudtaskapi.enums.AuditAction;
import com.mkalki.cloudtaskapi.enums.AuditResourceType;
import com.mkalki.cloudtaskapi.service.AuditService;
import com.mkalki.cloudtaskapi.worker.dto.WorkerResponse;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.List;

/** Reads the live workers for administrators and records that they looked. */
@Service
@Profile("api")
public class AdminWorkerService {

    private final WorkerHeartbeats heartbeats;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;

    public AdminWorkerService(WorkerHeartbeats heartbeats, AuditService auditService, ObjectMapper objectMapper) {
        this.heartbeats = heartbeats;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
    }

    public List<WorkerResponse> listLiveWorkers() {
        List<WorkerResponse> workers = heartbeats.listLive().stream().map(WorkerResponse::from).toList();

        ObjectNode changes = objectMapper.createObjectNode();
        changes.put("workers", workers.size());
        auditService.log(AuditAction.ADMIN_WORKERS_VIEWED, AuditResourceType.WORKER, null, changes);
        return workers;
    }
}
