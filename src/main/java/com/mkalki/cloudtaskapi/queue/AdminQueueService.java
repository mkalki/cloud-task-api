package com.mkalki.cloudtaskapi.queue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mkalki.cloudtaskapi.enums.AuditAction;
import com.mkalki.cloudtaskapi.enums.AuditResourceType;
import com.mkalki.cloudtaskapi.service.AuditService;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/** Reads the queue depths for administrators and records that they looked. */
@Service
@Profile("api")
public class AdminQueueService {

    private final QueueService queueService;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;

    public AdminQueueService(QueueService queueService, AuditService auditService, ObjectMapper objectMapper) {
        this.queueService = queueService;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
    }

    public QueueDepths depths() {
        QueueDepths depths = queueService.depths();

        ObjectNode changes = objectMapper.createObjectNode();
        changes.put("scheduled", depths.scheduled());
        changes.put("ready", depths.ready());
        changes.put("processing", depths.processing());
        auditService.log(AuditAction.ADMIN_QUEUES_VIEWED, AuditResourceType.QUEUE, null, changes);
        return depths;
    }
}
