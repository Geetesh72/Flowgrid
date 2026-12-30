package com.flowgrid.execution;

import com.flowgrid.definition.WorkflowTask;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class SimulatedTaskHandler implements TaskHandler {
    private final SimulatedPaymentProvider payments;
    private final boolean failFirstPayment;

    SimulatedTaskHandler(SimulatedPaymentProvider payments,
                         @Value("${flowgrid.simulation.fail-first-payment:false}") boolean failFirstPayment) {
        this.payments = payments;
        this.failFirstPayment = failFirstPayment;
    }

    @Override
    public void execute(TaskContext context, WorkflowTask task) throws InterruptedException, RetryableTaskException {
        Thread.sleep(100); // Simulated work only. Retry delays are scheduled by PostgreSQL.
        if ("payment".equals(task.id())) {
            payments.charge(context.idempotencyKey(), 1000);
            if (failFirstPayment && context.businessAttempt() == 1) {
                throw new RetryableTaskException("Simulated lost payment acknowledgement");
            }
        }
    }
}
