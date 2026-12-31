package com.flowgrid;

import com.flowgrid.security.TenantScope;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

// Direct scheduler fixtures call repositories outside HTTP, including on executor threads.
@TestConfiguration(proxyBeanMethods = false)
public class FixtureTenant {
    @Bean @Primary
    TenantScope fixtureTenant() {
        return () -> "demo-north";
    }
}
