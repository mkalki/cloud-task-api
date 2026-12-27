package com.mkalki.cloudtaskapi.workflow.exception;

import java.util.List;

/** The submitted dependencies contain a cycle (422). The message names the keys on one cycle, in run order. */
public class WorkflowCycleException extends RuntimeException {

    private final List<String> cycle;

    /** @param cycle the keys on the cycle, first key repeated at the end: a, b, c, a */
    public WorkflowCycleException(List<String> cycle) {
        super("Workflow has a cycle: " + String.join(" -> ", cycle));
        this.cycle = List.copyOf(cycle);
    }

    public List<String> getCycle() {
        return cycle;
    }
}
