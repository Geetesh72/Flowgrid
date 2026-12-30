package com.flowgrid.definition.api;

import java.util.List;
import com.fasterxml.jackson.databind.JsonNode;
import com.flowgrid.definition.WorkflowTask;

record VersionRequest(String name, List<WorkflowTask> tasks, JsonNode expectedBaseVersion) {
    VersionRequest {
        tasks = List.copyOf(tasks);
    }

    int base() {
        if (expectedBaseVersion == null || !expectedBaseVersion.isIntegralNumber()
                || !expectedBaseVersion.canConvertToInt() || expectedBaseVersion.intValue() < 1) {
            throw new IllegalArgumentException("expectedBaseVersion must be a positive 32-bit integer");
        }
        return expectedBaseVersion.intValue();
    }
}
