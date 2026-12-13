package com.shoppilot.gateway.knowledge;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B14-SP / ADR 0092：带期望值的纪元推进（{@link KbEpoch#bumpTo(long)}）。
 *
 * <p>钉住三条：① 期望值匹配才 INCR，且返回值必须等于 target；② 期望值不符直接抛错、绝不 INCR；
 * ③ 既有 {@link KbEpoch#bump()} 的返回值与本地缓存语义不变。
 */
class KbEpochTest {

    private StringRedisTemplate redis;
    private ValueOperations<String, String> values;
    private KbEpoch epoch;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(KbEpoch.REDIS_KEY)).thenReturn("4");
        epoch = new KbEpoch(redis);
    }

    @Test
    @DisplayName("bumpTo：Redis 当前值 = expected-1 时推进恰好一步，本地缓存同步")
    void bumpToAdvancesWhenExpectedPreviousMatches() {
        when(values.increment(KbEpoch.REDIS_KEY)).thenReturn(5L);

        assertThat(epoch.bumpTo(5L)).isEqualTo(5L);
        assertThat(epoch.current()).isEqualTo(5L);
    }

    @Test
    @DisplayName("bumpTo：Redis 已被别的路径推进（current != expected-1）时抛错且不 INCR")
    void bumpToRefusesStaleExpected() {
        when(values.get(KbEpoch.REDIS_KEY)).thenReturn("7");

        assertThatThrownBy(() -> epoch.bumpTo(5L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("期望 4 不符");
        verify(values, never()).increment(KbEpoch.REDIS_KEY);
        assertThat(epoch.current()).isEqualTo(4L);
    }

    @Test
    @DisplayName("bumpTo：INCR 返回值与 target 不一致时抛错（不在错误纪元上宣布生效）")
    void bumpToRefusesUnexpectedIncrement() {
        when(values.increment(KbEpoch.REDIS_KEY)).thenReturn(9L);

        assertThatThrownBy(() -> epoch.bumpTo(5L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("与目标 5 不一致");
    }

    @Test
    @DisplayName("bumpTo：Redis 键不存在时按 1 起算，expected=2 可推进")
    void bumpToBootstrapsMissingKey() {
        when(values.get(KbEpoch.REDIS_KEY)).thenReturn(null);
        // 构造器 refresh() 已 setIfAbsent，但测试替身不模拟写入；bumpTo 以 null→1 的口径起算。
        KbEpoch fresh = new KbEpoch(redis);
        when(values.increment(KbEpoch.REDIS_KEY)).thenReturn(2L);

        assertThat(fresh.bumpTo(2L)).isEqualTo(2L);
    }

    @Test
    @DisplayName("bump()：既有语义不变——INCR 返回值即新纪元，本地缓存立即更新")
    void bumpKeepsLegacySemantics() {
        when(values.increment(KbEpoch.REDIS_KEY)).thenReturn(8L);

        assertThat(epoch.bump()).isEqualTo(8L);
        assertThat(epoch.current()).isEqualTo(8L);
    }
}
