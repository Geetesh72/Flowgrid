package com.flowgrid.definition;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * How to undo a finished task if the run fails later. Its inputs may also come from the output of that task.
 * Without an HTTP call it is simulated, which is only allowed when the task itself is.
 */
public record UndoTask(@JsonInclude(JsonInclude.Include.NON_NULL) HttpCall http,
                       @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, TaskInput> inputs) {
    public static final String PREFIX = "undo:";

    public UndoTask {
        inputs = inputs == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(inputs));
    }
}
