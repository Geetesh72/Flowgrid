package com.flowgrid.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.flowgrid.definition.Template;
import com.flowgrid.definition.UndoTask;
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
        run(context, task);
    }

    @Override
    public JsonNode run(TaskContext context, WorkflowTask task) throws Exception {
        if (task.http() != null) {
            try {
                return http.run(context, Template.fill(task.http(), context.inputs()));
            } catch (Template.UnusableInputException unusable) {
                throw new TaskFailedException(unusable.getMessage(), false);
            }
        }
        Thread.sleep(100); // Simulated work only. Retry delays are scheduled by PostgreSQL.
        if ("payment".equals(task.id())) {
            var receipt = payments.charge(context.idempotencyKey(), 1000);
            if (failFirstPayment && context.businessAttempt() == 1) {
                throw new RetryableTaskException("Simulated lost payment acknowledgement");
            }
            return JsonNodeFactory.instance.objectNode().put("receiptId", receipt.toString());
        }
        if (task.id().equals(UndoTask.PREFIX + "payment")) {
            var receipt = payments.refund(context.executionId() + ":payment");
            return receipt == null ? null : JsonNodeFactory.instance.objectNode().put("refundedReceiptId", receipt.toString());
        }
        return null;
    }
}
