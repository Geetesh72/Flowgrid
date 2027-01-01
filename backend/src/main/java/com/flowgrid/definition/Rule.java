package com.flowgrid.definition;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.protobuf.NullValue;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.CelOptions;
import dev.cel.common.CelValidationException;
import dev.cel.common.types.SimpleType;
import dev.cel.compiler.CelCompilerFactory;
import dev.cel.parser.CelStandardMacro;
import dev.cel.runtime.CelEvaluationException;
import dev.cel.runtime.CelRuntime;
import dev.cel.runtime.CelRuntimeFactory;

/**
 * A condition in Common Expression Language over the named inputs of a task, such as amount > 10000.
 * CEL has no clock, no I/O and no unbounded loops, so a rule is safe to run and gives the same answer on a retry.
 */
public final class Rule {
    private static final int MAX_LENGTH = 1000;
    // Limits macros such as items.exists(i, ...), which visit every element of an input.
    private static final CelOptions OPTIONS = CelOptions.current().comprehensionMaxIterations(10_000).build();
    private static final CelRuntime RUNTIME = CelRuntimeFactory.standardCelRuntimeBuilder().setOptions(OPTIONS).build();

    private Rule() {}

    /** Finds syntax errors, unknown names and results that cannot be true or false before a version is saved. */
    static void validate(String task, String rule, Set<String> names) {
        if (rule.isBlank() || rule.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("Rule must have 1 to " + MAX_LENGTH + " characters in task: " + task);
        }
        try {
            var type = compile(rule, names).getResultType();
            if (!type.equals(SimpleType.BOOL) && !type.equals(SimpleType.DYN)) {
                throw new IllegalArgumentException("Rule must be true or false in task: " + task);
            }
        } catch (CelValidationException invalid) {
            throw new IllegalArgumentException("Invalid rule in task " + task + ": " + invalid.getErrors().getFirst().getMessage()
                    + ". Rules can only use the inputs of their task.");
        }
    }

    /** Evaluates a rule whose inputs are all present. Returns null if it has no true or false answer for these values. */
    public static Boolean evaluate(String rule, Map<String, JsonNode> inputs) {
        var values = new HashMap<String, Object>();
        inputs.forEach((name, value) -> values.put(name, value(value)));
        try {
            return RUNTIME.createProgram(compile(rule, inputs.keySet())).eval(values) instanceof Boolean answer ? answer : null;
        } catch (CelValidationException | CelEvaluationException unusable) {
            return null;
        }
    }

    private static CelAbstractSyntaxTree compile(String rule, Set<String> names) throws CelValidationException {
        var compiler = CelCompilerFactory.standardCelCompilerBuilder().setOptions(OPTIONS)
                .setStandardMacros(CelStandardMacro.STANDARD_MACROS);
        names.forEach(name -> compiler.addVar(name, SimpleType.DYN));
        return compiler.build().compile(rule).getAst();
    }

    private static Object value(JsonNode node) {
        if (node.isTextual()) return node.textValue();
        if (node.isBoolean()) return node.booleanValue();
        if (node.isNumber()) {
            if (node.isIntegralNumber() && node.canConvertToLong()) return node.longValue();
            return node.doubleValue();
        }
        if (node.isArray()) {
            List<Object> list = new ArrayList<>();
            node.forEach(child -> list.add(value(child)));
            return list;
        }
        if (node.isObject()) {
            var map = new HashMap<String, Object>();
            node.properties().forEach(field -> map.put(field.getKey(), value(field.getValue())));
            return map;
        }
        return NullValue.NULL_VALUE;
    }
}
