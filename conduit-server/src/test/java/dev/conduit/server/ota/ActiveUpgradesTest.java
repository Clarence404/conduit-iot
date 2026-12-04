package dev.conduit.server.ota;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ActiveUpgrades#end} 的返回值语义：只有条件 UPDATE 确实改到行时才返回升级 id；没有进行中的升级或并发已结束时为 empty；
 * 必须在事务内、只接受可由此结束的终态。
 */
class ActiveUpgradesTest {

    private static final OffsetDateTime AT = OffsetDateTime.of(2026, 12, 4, 8, 0, 0, 0, ZoneOffset.UTC);

    private final OtaUpgradeMapper mapper = mock(OtaUpgradeMapper.class);
    private final ActiveUpgrades active = new ActiveUpgrades(mapper);

    @BeforeEach
    void inTransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
    }

    @AfterEach
    void clear() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    void endReturnsIdOnlyWhenRowChanged() {
        when(mapper.findActiveId(11L)).thenReturn("u-1");
        when(mapper.finishActive("u-1", OtaUpgrade.CANCELLED, OtaUpgrade.REASON_SUPERSEDED, AT)).thenReturn(1);
        assertThat(active.end(11L, OtaUpgrade.CANCELLED, OtaUpgrade.REASON_SUPERSEDED, AT)).contains("u-1");

        // 查到后已被别处结束（条件 UPDATE 0 行）：不报告为本次结束
        when(mapper.finishActive("u-1", OtaUpgrade.CANCELLED, OtaUpgrade.REASON_SUPERSEDED, AT)).thenReturn(0);
        assertThat(active.end(11L, OtaUpgrade.CANCELLED, OtaUpgrade.REASON_SUPERSEDED, AT)).isEmpty();
    }

    @Test
    void endWithoutActiveUpgradeDoesNotUpdate() {
        when(mapper.findActiveId(12L)).thenReturn(null);
        assertThat(active.end(12L, OtaUpgrade.CANCELLED, null, AT)).isEmpty();
        verify(mapper, never()).finishActive(anyString(), anyString(), any(), any());
    }

    @Test
    void endRejectsSucceededAndNonTransactional() {
        assertThatThrownBy(() -> active.end(11L, OtaUpgrade.SUCCEEDED, null, AT))
                .isInstanceOf(IllegalArgumentException.class);
        TransactionSynchronizationManager.setActualTransactionActive(false);
        assertThatThrownBy(() -> active.end(11L, OtaUpgrade.CANCELLED, null, AT))
                .isInstanceOf(IllegalStateException.class);
    }
}
