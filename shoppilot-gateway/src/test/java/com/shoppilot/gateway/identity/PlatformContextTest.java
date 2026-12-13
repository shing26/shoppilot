package com.shoppilot.gateway.identity;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B15-SP / ADR 0093 / D1：平台身份的 ThreadLocal 上下文。
 *
 * <p>与 {@link TenantContext} 同族：虚拟线程下必须在 finally 显式 clear；
 * 平台身份没有 tenant，因此绝不写 TenantContext。
 */
class PlatformContextTest {

    private final PlatformContext.Identity identity =
            new PlatformContext.Identity("OP-1", "platform-admin", "conv-p1", 3);

    @AfterEach
    void wipe() {
        PlatformContext.clear();
    }

    @Test
    @DisplayName("未设置时 present=false，current() 抛错而不是返回 null")
    void absentContextIsRejected() {
        assertThat(PlatformContext.present()).isFalse();
        assertThatThrownBy(PlatformContext::current)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("缺少平台身份");
    }

    @Test
    @DisplayName("set 后 present=true，current() 返回同一身份（含 pv）")
    void setAndReadRoundTrip() {
        PlatformContext.set(identity);

        assertThat(PlatformContext.present()).isTrue();
        assertThat(PlatformContext.current()).isSameAs(identity);
        assertThat(PlatformContext.current().operatorId()).isEqualTo("OP-1");
        assertThat(PlatformContext.current().username()).isEqualTo("platform-admin");
        assertThat(PlatformContext.current().conversationId()).isEqualTo("conv-p1");
        assertThat(PlatformContext.current().passwordVersion()).isEqualTo(3);
    }

    @Test
    @DisplayName("clear 后回到未设置状态，可重复 clear")
    void clearRestoresAbsentState() {
        PlatformContext.set(identity);
        assertThat(PlatformContext.present()).isTrue();

        PlatformContext.clear();
        assertThat(PlatformContext.present()).isFalse();
        PlatformContext.clear();
        assertThat(PlatformContext.present()).isFalse();
    }

    @Test
    @DisplayName("set 覆盖上一个身份；clear 不影响 TenantContext（两条上下文互不替代）")
    void overwriteAndNoCrossContaminationWithTenantContext() {
        TenantContext.set(new TenantContext.Identity("T001", "C001", "conv-t"));
        PlatformContext.set(identity);
        PlatformContext.set(new PlatformContext.Identity("OP-2", "platform-2", "conv-p2", 0));

        assertThat(PlatformContext.current().username()).isEqualTo("platform-2");
        assertThat(TenantContext.tenantId()).isEqualTo("T001");

        PlatformContext.clear();
        assertThat(PlatformContext.present()).isFalse();
        assertThat(TenantContext.tenantId()).isEqualTo("T001");
        TenantContext.clear();
    }

    @Test
    @DisplayName("线程隔离：一条线程设的身份不会串到另一条线程")
    void contextsAreThreadIsolated() throws Exception {
        PlatformContext.set(identity);
        CountDownLatch otherDone = new CountDownLatch(1);
        AtomicReference<Boolean> otherPresent = new AtomicReference<>();
        Thread other = new Thread(() -> {
            otherPresent.set(PlatformContext.present());
            otherDone.countDown();
        });
        other.start();
        assertThat(otherDone.await(3, TimeUnit.SECONDS)).isTrue();

        assertThat(otherPresent.get()).isFalse();
        assertThat(PlatformContext.current()).isSameAs(identity);
    }
}
