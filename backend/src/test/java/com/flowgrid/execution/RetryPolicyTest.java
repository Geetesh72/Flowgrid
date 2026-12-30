package com.flowgrid.execution;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

class RetryPolicyTest {
    @Test
    void exponentialBackoffCapsBeforeDownwardJitter() {
        var policy = new RetryPolicy(10, 100, 2, 350, 0.2);
        assertThat(policy.delayMillis(1, 0)).isEqualTo(100);
        assertThat(policy.delayMillis(2, 0.5)).isEqualTo(180);
        assertThat(policy.delayMillis(3, 0)).isEqualTo(350);
        assertThat(policy.delayMillis(9, 1)).isEqualTo(280);
        assertThat(new RetryPolicy(1000, 1, Double.MAX_VALUE, 500, 0).delayMillis(999, 0.5)).isEqualTo(500);
        assertThat(new RetryPolicy(2, 1, 1, 1, 1).delayMillis(1, 1)).isOne();
    }

    @Test
    void invalidConfigurationIsRejected() {
        assertThatIllegalArgumentException().isThrownBy(() -> new RetryPolicy(0, 1, 1, 1, 0));
        assertThatIllegalArgumentException().isThrownBy(() -> new RetryPolicy(1001, 1, 1, 1, 0));
        assertThatIllegalArgumentException().isThrownBy(() -> new RetryPolicy(2, 0, 1, 1, 0));
        assertThatIllegalArgumentException().isThrownBy(() -> new RetryPolicy(2, 2, 1, 1, 0));
        assertThatIllegalArgumentException().isThrownBy(() -> new RetryPolicy(2, 2, 1, 86400001, 0));
        for (double value : new double[]{0.9, Double.NaN, Double.POSITIVE_INFINITY}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new RetryPolicy(2, 1, value, 1, 0));
        }
        for (double value : new double[]{-0.1, 1.1, Double.NaN, Double.POSITIVE_INFINITY}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new RetryPolicy(2, 1, 1, 1, value));
        }
    }
}
