package org.flow.plugin.api.exceptions;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FlowNodeExceptionTest {

    /**
     * 验证业务永久错误工厂方法创建的异常标记为不可重试，并保留错误码、描述与原因异常。
     */
    @Test
    void shouldCreatePermanentExceptionsWithNormalizedMetadata() {
        IllegalStateException cause = new IllegalStateException("invalid state");

        FlowNodeException simple = FlowNodeException.permanent("business rejected");
        assertFalse(simple.isRetryable());
        assertTrue(simple.isPermanent());
        assertNull(simple.getErrorCode());
        assertEquals("business rejected", simple.getMessage());
        assertNull(simple.getCause());

        FlowNodeException withCause = FlowNodeException.permanent("invalid payload", cause);
        assertFalse(withCause.isRetryable());
        assertNull(withCause.getErrorCode());
        assertSame(cause, withCause.getCause());

        FlowNodeException withCode = FlowNodeException.permanent(" BIZ_400 ", "missing required field");
        assertFalse(withCode.isRetryable());
        assertEquals("BIZ_400", withCode.getErrorCode());
        assertEquals("missing required field", withCode.getMessage());

        FlowNodeException full = FlowNodeException.permanent("BIZ_409", "duplicate record", cause);
        assertFalse(full.isRetryable());
        assertTrue(full.isPermanent());
        assertEquals("BIZ_409", full.getErrorCode());
        assertEquals("duplicate record", full.getMessage());
        assertSame(cause, full.getCause());
    }

    /**
     * 验证瞬时可重试错误工厂方法创建的异常标记为可重试，并正确归一化空白错误码。
     */
    @Test
    void shouldCreateRetryableExceptionsWithNormalizedMetadata() {
        RuntimeException cause = new RuntimeException("timeout");

        FlowNodeException simple = FlowNodeException.retryable("downstream timeout");
        assertTrue(simple.isRetryable());
        assertFalse(simple.isPermanent());
        assertNull(simple.getErrorCode());
        assertEquals("downstream timeout", simple.getMessage());

        FlowNodeException withCause = FlowNodeException.retryable("connection reset", cause);
        assertTrue(withCause.isRetryable());
        assertNull(withCause.getErrorCode());
        assertSame(cause, withCause.getCause());

        FlowNodeException withBlankCode = FlowNodeException.retryable("   ", "rate limited");
        assertTrue(withBlankCode.isRetryable());
        assertNull(withBlankCode.getErrorCode());

        FlowNodeException full = FlowNodeException.retryable(" NET_503 ", "service unavailable", cause);
        assertTrue(full.isRetryable());
        assertFalse(full.isPermanent());
        assertEquals("NET_503", full.getErrorCode());
        assertEquals("service unavailable", full.getMessage());
        assertSame(cause, full.getCause());
    }

    /**
     * 验证传入空或空白描述信息时构造器与工厂方法抛出 {@link IllegalArgumentException}。
     */
    @Test
    void shouldRejectNullOrBlankMessage() {
        assertThrows(IllegalArgumentException.class, () -> FlowNodeException.permanent(null));
        assertThrows(IllegalArgumentException.class, () -> FlowNodeException.permanent("   "));
        assertThrows(IllegalArgumentException.class, () -> FlowNodeException.retryable(null));
        assertThrows(IllegalArgumentException.class, () -> FlowNodeException.retryable("\t\n"));
        assertThrows(IllegalArgumentException.class, () -> new FlowNodeException(true, "E1", "", null));
    }
}
