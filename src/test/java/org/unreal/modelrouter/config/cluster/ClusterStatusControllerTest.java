package org.unreal.modelrouter.config.cluster;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import reactor.core.scheduler.Schedulers;

/**
 * 集群状态接口的线程边界验证（#1910）：
 * 成员表读取会走 Redis 的同步 block，必须离开 WebFlux 事件循环线程。
 */
class ClusterStatusControllerTest {

    @Test
    @DisplayName("集群状态接口在允许阻塞的线程读取成员表并返回成员列表")
    @SuppressWarnings("unchecked")
    void membersAreQueriedOffNonBlockingThread() {
        ClusterMemberRegistry registry = mock(ClusterMemberRegistry.class);
        ClusterProperties properties = new ClusterProperties();
        long now = System.currentTimeMillis();
        ClusterMember self = new ClusterMember(
            "self-1", "self", "http://self:8080", now - 1000L, 7, 1, 1, "3.10.0", now);
        ClusterMember remote = new ClusterMember(
            "remote-1", "remote", "http://remote:8080", now - 1000L, 7, 1, 1, "3.10.0", now);

        when(registry.isClusterMode()).thenReturn(true);
        when(registry.modeSource()).thenReturn("explicit:cluster");
        when(registry.self()).thenReturn(self);
        AtomicBoolean queriedOnNonBlockingThread = new AtomicBoolean(false);
        when(registry.members()).thenAnswer(invocation -> {
            queriedOnNonBlockingThread.set(Schedulers.isInNonBlockingThread());
            return List.of(self, remote);
        });

        ClusterStatusController controller = new ClusterStatusController(registry, properties);
        RouterResponse<Map<String, Object>> response = controller.status()
            .subscribeOn(Schedulers.parallel())
            .block(Duration.ofSeconds(5));

        assertThat(response).isNotNull();
        assertThat(response.isSuccess()).isTrue();
        assertThat(queriedOnNonBlockingThread).isFalse();
        Map<String, Object> data = response.getData();
        assertThat(data).isNotNull();
        assertThat((List<ClusterMember>) data.get("members"))
            .extracting(ClusterMember::instanceId)
            .containsExactlyInAnyOrder("self-1", "remote-1");
    }
}
