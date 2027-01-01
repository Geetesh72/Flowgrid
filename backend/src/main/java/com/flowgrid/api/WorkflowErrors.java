package com.flowgrid.api;

import com.flowgrid.definition.api.WorkflowController;

import com.flowgrid.execution.ExecutionService.CannotCancelException;
import com.flowgrid.execution.ExecutionService.CapacityExceededException;
import com.flowgrid.execution.ExecutionService.ExecutionNotFoundException;
import com.flowgrid.execution.ExecutionService.StartKeyReusedException;
import com.flowgrid.execution.api.ExecutionController;
import com.flowgrid.definition.WorkflowDefinitionService.StaleVersionException;
import com.flowgrid.definition.WorkflowDefinitionService.DuplicateWorkflowException;
import com.flowgrid.definition.WorkflowDefinitionService.WorkflowNotFoundException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice(assignableTypes = {WorkflowController.class, ExecutionController.class})
class WorkflowErrors {
    @ExceptionHandler(IllegalArgumentException.class)
    ProblemDetail invalid(IllegalArgumentException error) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, error.getMessage());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ProblemDetail malformed(jakarta.servlet.http.HttpServletRequest request) {
        if (request.getRequestURI().endsWith("/executions")) {
            return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Expected JSON with a retryPolicy object, an input object or both.");
        }
        if (request.getRequestURI().endsWith("/versions")) {
            return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                    "Expected name, tasks and an integer expectedBaseVersion.");
        }
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                "Expected a JSON workflow with id, name and tasks containing id, dependsOn, an optional integer timeoutMs, optional http, inputs and undo objects, and an optional when rule.");
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ProblemDetail invalidPath(MethodArgumentTypeMismatchException error) {
        if ("executionId".equals(error.getName())) {
            return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Execution ID must be a UUID.");
        }
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Version must be a positive integer.");
    }

    @ExceptionHandler(StaleVersionException.class)
    ProblemDetail staleVersion() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                "Workflow version conflict. Reload the latest definition before editing.");
    }

    @ExceptionHandler(DuplicateWorkflowException.class)
    ProblemDetail duplicate() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "Workflow ID already registered.");
    }

    @ExceptionHandler(WorkflowNotFoundException.class)
    ProblemDetail missing() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "Workflow version not found.");
    }

    @ExceptionHandler(ExecutionNotFoundException.class)
    ProblemDetail missingExecution() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "Execution not found.");
    }

    @ExceptionHandler(CannotCancelException.class)
    ProblemDetail cannotCancel(CannotCancelException error) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, error.getMessage());
    }

    @ExceptionHandler(StartKeyReusedException.class)
    ProblemDetail reusedKey() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_ENTITY,
                "This Idempotency-Key was already used for a different start request.");
    }

    @ExceptionHandler(CapacityExceededException.class)
    ProblemDetail overloaded() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "Execution capacity exhausted.");
    }
}
