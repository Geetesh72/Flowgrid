package com.flowgrid.definition;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.*;

class RuleTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static Boolean evaluate(String rule, String inputs) throws Exception {
        var values = new HashMap<String, JsonNode>();
        JSON.readTree(inputs).properties().forEach(field -> values.put(field.getKey(), field.getValue()));
        return Rule.evaluate(rule, values);
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            "amount > 10000                           ; true",
            "amount > 10000.5                         ; true",
            "amount == 20000.0                        ; true",
            "amount <= 10000                          ; false",
            "price > 12 && price < 13                 ; true",
            "country in ['IN', 'US']                  ; true",
            "country == 'US' || amount >= 20000       ; true",
            "paid                                     ; true",
            "!paid                                    ; false",
            "nothing == null                          ; true",
            "order.items.size() == 2                  ; true",
            "order.items.exists(i, i.price > 90)      ; true",
            "has(order.coupon)                        ; false",
            "has(order.coupon) && order.coupon == 'X' ; false",
            "country.startsWith('I')                  ; true",
            "huge > 9223372036854775807               ; true"})
    void answersOverJsonValues(String rule, boolean expected) throws Exception {
        assertThat(evaluate(rule, """
                {"amount":20000,"price":12.5,"country":"IN","paid":true,"nothing":null,"huge":1e30,
                 "order":{"items":[{"price":10},{"price":99}]}}
                """)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"text > 3", "text", "1 / zero == 1", "object.missing == 1", "object.list[5] == 1"})
    void valuesWithoutAnAnswerGiveNull(String rule) throws Exception {
        assertThat(evaluate(rule, "{\"text\":\"abc\",\"zero\":0,\"object\":{\"list\":[]}}")).isNull();
    }

    @Test
    @Timeout(5)
    void expensiveRuleStopsAtALimit() {
        var list = JSON.valueToTree(IntStream.range(0, 5000).boxed().toList());
        assertThat(Rule.evaluate("l.all(a, l.all(b, l.all(c, true)))", Map.of("l", list))).isNull();
        assertThat(Rule.evaluate("l.all(a, a >= 0)", Map.of("l", list))).isTrue();
    }

    @Test
    void badRulesAreRejectedBeforeSaving() {
        Rule.validate("t", "amount > 1", Set.of("amount"));
        Rule.validate("t", "paid", Set.of("paid"));
        for (String rule : List.of("", " ", "amount >", "amount > 1; 2", "other > 1", "amount + 1", "'yes'", "1", "now() > amount",
                "x".repeat(1001), "(".repeat(400) + "true" + ")".repeat(400))) {
            assertThatIllegalArgumentException().as(rule).isThrownBy(() -> Rule.validate("check", rule, Set.of("amount")))
                    .withMessageContaining("check");
        }
        assertThatIllegalArgumentException().isThrownBy(() -> new WorkflowDefinition.Content("id", "name",
                List.of(new WorkflowTask("t", List.of(), null, null, Map.of(), "amount > 1")))).withMessageContaining("amount");
    }
}
