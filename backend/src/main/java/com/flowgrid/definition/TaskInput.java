package com.flowgrid.definition;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonPointer;

/**
 * Where a named task input comes from: the output of an earlier task, or the input of the run when task is null.
 * The path is a JSON Pointer such as /receipt/id. An empty path selects the whole value.
 */
public record TaskInput(@JsonInclude(JsonInclude.Include.NON_NULL) String task, String path) {
    boolean validPath() {
        if (path == null) return false;
        try {
            JsonPointer.compile(path);
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }
}
