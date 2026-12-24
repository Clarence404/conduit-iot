package dev.conduit.server.device;

import dev.conduit.server.alarm.DeviceScopeCache;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.device.DeviceDtos.BatchAssignRequest;
import dev.conduit.server.organization.AssetMapper;
import dev.conduit.server.organization.SiteMapper;
import dev.conduit.server.web.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 批量调整归属的加锁冲突映射（V0.6-A 审查修复）：死锁被选为回滚方或锁等待失败时 409 ASSIGNMENT_CONFLICT，不失效缓存。 */
class DeviceAssignmentServiceTest {

    private final TransactionTemplate tx = mock(TransactionTemplate.class);
    private final DeviceScopeCache scopeCache = mock(DeviceScopeCache.class);
    private final DeviceAssignmentService service = new DeviceAssignmentService(mock(DeviceMapper.class),
            mock(SiteMapper.class), mock(AssetMapper.class), tx, scopeCache, Clock.systemUTC());
    private final AuthPrincipal actor = new AuthPrincipal(1L, 1L, "ops", "TENANT_ADMIN", null, false);
    private final BatchAssignRequest request = new BatchAssignRequest(List.of("dk-1", "dk-2"), "site-1", null);

    @Test
    void deadlockLoserMapsToConflict() {
        when(tx.execute(any())).thenThrow(new DeadlockLoserDataAccessException("deadlock detected", null));
        assertConflict();
    }

    @Test
    void cannotAcquireLockMapsToConflict() {
        when(tx.execute(any())).thenThrow(new CannotAcquireLockException("lock timeout"));
        assertConflict();
    }

    private void assertConflict() {
        assertThatThrownBy(() -> service.assign(actor, request))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    org.assertj.core.api.Assertions.assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT);
                    org.assertj.core.api.Assertions.assertThat(e.code()).isEqualTo("ASSIGNMENT_CONFLICT");
                    org.assertj.core.api.Assertions.assertThat(e.messageKey()).isEqualTo("error.ASSIGNMENT_CONFLICT");
                });
        verifyNoInteractions(scopeCache);
    }
}
