package com.flowgrid.execution;

import com.flowgrid.definition.WorkflowTask;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class BuiltInTaskHandler implements TaskHandler {
    private final HttpTaskRunner http;
    private final SimulatedPaymentProvider payments;
    private final boolean failFirstPayment;

    BuiltInTaskHandler(HttpTaskRunner http, SimulatedPaymentProvider payments,
                         @Value("${flowgrid.simulation.fail-first-payment:false}") boolean failFirstPayment) {
        this.http = http;
        this.payments = payments;
        this.failFirstPayment = failFirstPayment;
    }

    @Override
    public void execute(TaskContext context, WorkflowTask task) throws Exception {
        if (task.http() != null) {
            http.run(context, task.http());
            return;
        }
        Thread.sleep(100); // Simulated work only. Retry delays are scheduled by PostgreSQL.
        if ("payment".equals(task.id())) {
            payments.charge(context.idempotencyKey(), 1000);
            if (failFirstPayment && context.businessAttempt() == 1) {
                throw new RetryableTaskException("Simulated lost payment acknowledgement");
            }
        }
    }
}
