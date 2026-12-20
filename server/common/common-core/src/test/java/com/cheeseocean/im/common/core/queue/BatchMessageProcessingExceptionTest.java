package com.cheeseocean.im.common.core.queue;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link BatchMessageProcessingException} 失败下标与解包边界测试。
 */
class BatchMessageProcessingExceptionTest {

    @Test
    void shouldRejectNegativeFailedIndexInsteadOfClampingToZero() {
        assertThatThrownBy(() -> new BatchMessageProcessingException(-1, "negative"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BatchMessageProcessingException(-5, "negative", new IllegalStateException("root")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BatchMessageProcessingException.nonRetryable(-1, "negative"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BatchMessageProcessingException.nonRetryable(-3, "negative", new RuntimeException("root")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldNotUnwrapStaleIndexFromWrappedExceptionCauseChain() {
        BatchMessageProcessingException stale = BatchMessageProcessingException.nonRetryable(1, "stale inner index");
        RuntimeException wrapped = new IllegalStateException("outer batch failure", stale);

        assertThat(BatchMessageProcessingException.unwrap(wrapped)).isNull();
        assertThat(BatchMessageProcessingException.unwrap(new RuntimeException("outer", wrapped))).isNull();
    }

    @Test
    void shouldReturnDirectBatchExceptionAndPreserveRetryabilityContract() {
        BatchMessageProcessingException retryable = new BatchMessageProcessingException(2, "retryable");
        assertThat(BatchMessageProcessingException.unwrap(retryable)).isSameAs(retryable);
        assertThat(retryable.getFailedIndex()).isEqualTo(2);
        assertThat(retryable.isNonRetryable()).isFalse();

        BatchMessageProcessingException terminal = BatchMessageProcessingException.nonRetryable(0, "terminal");
        assertThat(BatchMessageProcessingException.unwrap(terminal)).isSameAs(terminal);
        assertThat(terminal.getFailedIndex()).isZero();
        assertThat(terminal.isNonRetryable()).isTrue();

        NonRetryableFailure terminalCause = new NonRetryableFailure();
        BatchMessageProcessingException inherited = new BatchMessageProcessingException(1, "from cause", terminalCause);
        assertThat(inherited.getFailedIndex()).isEqualTo(1);
        assertThat(inherited.isNonRetryable()).isTrue();
    }

    private static final class NonRetryableFailure extends RuntimeException implements NonRetryableQueueFailure {

        private NonRetryableFailure() {
            super("terminal cause");
        }

        @Override
        public boolean isNonRetryable() {
            return true;
        }
    }
}
