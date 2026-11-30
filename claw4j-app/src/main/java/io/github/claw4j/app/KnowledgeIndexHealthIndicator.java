package io.github.claw4j.app;

import io.github.claw4j.rag.index.KnowledgeIndexState;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.stereotype.Component;

/**
 * 知识库同步的进度，进 readiness 组（票 17）。
 *
 * <p>为什么值一个探针：同步挪到后台之后，"进程活着"与"能回答需要资料的问题"是两件事，
 * 而编排器只看得懂探针。k8s 里这个探针不通过，Service 就不会把流量摘给它——
 * 这比任何应用层判断都准，也不用为每种客户端各写一份。
 *
 * <p>三种阶段对应三个状态，取的是"这时该不该给流量"：
 *
 * <ul>
 *   <li>{@code SYNCING} → {@code OUT_OF_SERVICE}：进程健康，但还不能服务。
 *       用 OUT_OF_SERVICE 而不是 DOWN 是刻意的——DOWN 会被看成"出故障"，触发重启；
 *       而重启只会把同步从头再来一遍。
 *   <li>{@code FAILED} → {@code DOWN}：同步失败即 fail-fast，进程本来就会被收掉；
 *       在那之前让探针说实话。
 *   <li>{@code READY} → {@code UP}。
 * </ul>
 *
 * <p>没有这个 bean（没配知识库）时固定 {@code UP}，并且不出现额外的细节——查探针的人
 * 不该因为"没开知识库"看到一条可疑的 resting 状态。
 */
@Component("knowledgeIndex")
public class KnowledgeIndexHealthIndicator implements HealthIndicator {

    /**
     * 还没落定时用这个，而不是 {@link KnowledgeIndexState#elapsed()} 里那个"已经等了多久"：
     * 排障时要的是"卡了多久"，健康检查每次都重新算，所以直接读状态对象。
     */
    private final ObjectProvider<KnowledgeIndexState> state;

    public KnowledgeIndexHealthIndicator(ObjectProvider<KnowledgeIndexState> state) {
        this.state = state;
    }

    @Override
    public Health health() {
        KnowledgeIndexState index = state.getIfAvailable();
        if (index == null) {
            return Health.up().build();
        }
        return switch (index.phase()) {
            case READY -> Health.up()
                    .withDetail("stats", index.stats().map(Object::toString).orElse("n/a"))
                    .withDetail("tookMillis", index.elapsed().toMillis())
                    .build();
            case SYNCING -> Health.status(Status.OUT_OF_SERVICE)
                    .withDetail("reason", "知识库同步中，检索可能缺文件")
                    .withDetail("elapsedMillis", index.elapsed().toMillis())
                    .build();
            case FAILED -> Health.down()
                    .withDetail("reason", index.failure().orElse("(没有消息)"))
                    .build();
        };
    }
}
