package com.flowgrid;

import com.flowgrid.execution.RetryPolicy;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@EnableConfigurationProperties(RetryPolicy.class)
@SpringBootApplication
public class FlowGridApplication {

    public static void main(String[] args) {
        SpringApplication.run(FlowGridApplication.class, args);
    }
}
