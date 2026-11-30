package io.github.claw4j.app;

import tools.jackson.databind.ObjectMapper;
import io.github.claw4j.channel.http.HttpChatController;
import io.github.claw4j.rag.config.RagProperties;
import io.github.claw4j.rag.index.KnowledgeIndexState;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 知识库还没同步完时，问答请求先等一会儿；等不到就回 503（票 17）。
 *
 * <p>为什么需要这一层：同步挪到后台之后，"进程起来了"不再等于"能回答需要资料的问题"。
 * 全量重建期间索引是半截的（按文件先删后插），放行会让用户拿到"没有相关资料"——
 * 那是<b>错误答案</b>，比错误状态码更难排。
 *
 * <p>为什么只拦 {@code /api/chat} 两处：审计、审批、会话这些接口不读知识库，拦它们只会
 * 让人在冷启动时连排障都做不了。
 *
 * <p>为什么等待而不是直接拒（默认）：单机与本地没有负载均衡替我们挡流量，直接拒等于
 * "冷启动那几分钟谁都别用"；等 30 秒覆盖的是"索引基本没变、只差最后几份"的常见情形，
 * 那时同步通常 1–2 秒就完，等待方感觉不到。集群部署可以把 {@code on-not-ready} 设成
 * {@code reject}，交给 readiness 探针挡流量。
 *
 * <p>写在 app 而不是 channel：{@code claw4j-channel} 只依赖 core，让它认识 rag 是反向依赖。
 * 与 {@link ModelFailureAdvice} 同一个理由——只有 app 同时认识两边。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class KnowledgeReadinessFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeReadinessFilter.class);

    /** 问答的两条入口。别的路径不看知识库，不该被拦。 */
    private static final String[] GATED_PATHS = {"/api/chat", "/api/chat/stream"};

    /** 给调用方看的那句话。 {@code Retry-After} 已经说了"多久之后"，这里只说"为什么"。 */
    static final String SYNCING = "知识库正在同步，稍后重试";

    /** 与 {@code Retry-After} 对齐：等不到就建议 5 秒后再来，而不是原样重试。 */
    private static final String RETRY_AFTER_SECONDS = "5";

    private final ObjectProvider<KnowledgeIndexState> state;

    /**
     * 关掉知识库（{@code claw4j.rag.enabled=false}）时连这份配置都没有——
     * 那时没有任何东西要等，过滤器整条直通。
     */
    private final ObjectProvider<RagProperties> properties;

    private final ObjectMapper json;

    public KnowledgeReadinessFilter(ObjectProvider<KnowledgeIndexState> state,
                                    ObjectProvider<RagProperties> properties,
                                    ObjectMapper json) {
        this.state = state;
        this.properties = properties;
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        for (String gated : GATED_PATHS) {
            if (gated.equals(path)) {
                return false;
            }
        }
        return true;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws java.io.IOException, ServletException {
        KnowledgeIndexState index = state.getIfAvailable();
        RagProperties config = properties.getIfAvailable();
        if (index == null || config == null || index.isReady()) {
            // 没配知识库（没有这两个 bean）或已经同步完：这条链跟改动前完全一样。
            chain.doFilter(request, response);
            return;
        }
        if (index.phase() == KnowledgeIndexState.Phase.SYNCING && config.sync().isWait()) {
            if (await(index, config)) {
                chain.doFilter(request, response);
                return;
            }
        }
        reject(request, response, index);
    }

    /**
     * 等到落定。
     *
     * <p>中断按"没等到"处理并把中断标志还回去：客户端断开会中断这条线程，
     * 那不是我们的失败，但也不该继续处理这个请求。
     *
     * @param index  同步状态
     * @param config 知识库配置，取等待上限
     * @return 落定返回 true
     */
    private boolean await(KnowledgeIndexState index, RagProperties config) {
        try {
            return index.awaitSettled(config.sync().waitTimeout());
        }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 回 503。
     *
     * <p>失败时不说"正在同步"：那是假话，而且会让人一直重试。失败时给的是原因，
     * 与健康检查的口径一致。
     *
     * @param request  请求，只用来记日志
     * @param response 响应
     * @param index    同步状态
     */
    private void reject(HttpServletRequest request, HttpServletResponse response,
                        KnowledgeIndexState index) throws java.io.IOException {
        String reason = index.failure().orElse(SYNCING);
        log.warn("知识库未就绪，拒绝 {} {}：阶段 {}，已等 {}", request.getMethod(), request.getRequestURI(),
                index.phase(), index.elapsed());
        response.setStatus(HttpStatus.SERVICE_UNAVAILABLE.value());
        response.setHeader(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        json.writeValue(response.getWriter(), new HttpChatController.ErrorResponse(reason));
    }
}
