package com.flowgrid.execution;

import com.flowgrid.monitoring.RuntimeMetrics;
import com.flowgrid.monitoring.TraceScope;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.flowgrid.definition.JdbcWorkflowRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ImportAutoConfiguration(JacksonAutoConfiguration.class)
@Import({RuntimeMetrics.class, SimpleMeterRegistry.class, TraceScope.class, com.flowgrid.FixtureTenant.class, JdbcWorkflowRepository.class, JdbcExecutionRepository.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
abstract class PostgresExecutionFixture {
    @Autowired RuntimeMetrics metrics;
    @Autowired SimpleMeterRegistry meters;
    @Autowired TraceScope traces;
    @Autowired JdbcTemplate jdbc;
    @Autowired JdbcWorkflowRepository workflows;
    @Autowired JdbcExecutionRepository executions;
}
