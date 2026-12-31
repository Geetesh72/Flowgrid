package com.flowgrid.security;

/** Required for user-facing queries. Workers operate on persisted execution UUIDs. */
@FunctionalInterface
public interface TenantScope {
    String id();
}
