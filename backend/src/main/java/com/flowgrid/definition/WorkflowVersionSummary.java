package com.flowgrid.definition;

import java.time.Instant;

public record WorkflowVersionSummary(String id, String name, int version, Instant createdAt, int taskCount) {}
