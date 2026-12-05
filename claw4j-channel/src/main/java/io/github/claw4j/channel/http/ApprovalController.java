package io.github.claw4j.channel.http;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.claw4j.domain.ApprovalChoice;
import io.github.claw4j.channel.spi.PrincipalRejectedException;
import io.github.claw4j.domain.ApprovalVerdict;
import io.github.claw4j.domain.principal.Principal;
import io.github.claw4j.domain.port.Approvals;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/**
 * 审批的 HTTP 入口（P03）：读一条待批请求，以及替它下结论。
 *
 * <p>与飞书卡片走同一条服务端逻辑：两者都只负责认出谁在点，然后把事情交给
 * {@link Approvals#decide}。资格判定（名单、不能批自己）只在那边做一次；
 * 写在两个入口上，第二个必然漏，而漏掉的表现是同一个按钮换个通道就能自己批自己。
 *
 * <p>接口必须存在，不能只靠卡片：定时任务、CI、值班脚本都可能需要批一步，而它们不在飞书里；
 * 反过来，只跑 HTTP 的部署也不该因为没配飞书就没有审批。卡片是让人顺手点一下，接口是让系统能批。
 *
 * <p>状态码回答的是这次请求该怎么处置，结论本身在 body 里（{@code verdict} 与 {@code detail}）：
 * 404 编号错了、403 没资格、409 这个按钮已经不作数（过期或被别人点过）。全用 200 会逼调用方
 * 解析文案。
 */
@RestController
@RequestMapping("/api/approvals")
public class ApprovalController {

    private static final Logger log = LoggerFactory.getLogger(ApprovalController.class);

    private final ObjectProvider<Approvals> deciders;

    private final HttpPrincipalResolver principalResolver;

    public ApprovalController(ObjectProvider<Approvals> deciders,
                              HttpPrincipalResolver principalResolver) {
        this.deciders = deciders;
        this.principalResolver = principalResolver;
    }

    /**
     * 读一条请求现在的样子，供卡片渲染与「我刚才批的生效了吗」这类确认。
     *
     * <p>没有装配审批时也回 404：那是能力不在场，不是这个通道坏了。
     *
     * @param id 审批编号
     * @param user 请求头里的用户标识，允许缺失
     * @return 200 加这条请求；编号不存在时 404
     */
    @GetMapping(path = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApprovalView> view(@PathVariable("id") String id,
                                             @RequestHeader(value = HttpPrincipalResolver.USER_HEADER,
                                                     required = false) String user) {
        // 认人放在最前面：未认人的请求不该知道某个编号存不存在。
        principalResolver.resolve(user);
        Approvals decider = deciders.getIfAvailable();
        if (decider == null) {
            log.debug("没有装配审批，/api/approvals 一律 404：id={}", id);
            return ResponseEntity.notFound().build();
        }
        return decider.find(id).map(ApprovalView::of).map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * 列还挂着的请求：这是「这一轮有哪些在等」的出口。
     *
     * <p>按编号读那条路要求调用方先有编号，而编号只在待批那一轮里出现过。看板、值班脚本、
     * 以及"我刚发起的那些卡在哪一步"都拿不到它，只能直连数据库——那等于把表结构当成接口。
     *
     * <p>{@code chat} 与 {@code sessionKey} 是两个粒度：前者是通道内的地址（HTTP 会拼成
     * {@code http:<chatId>}），后者是完整会话键。只传 {@code chat} 时按当前用户与这个地址找，
     * 于是"这段对话里还在等什么"一句话就能问出来；跨通道的场景才需要 {@code sessionKey}。
     *
     * @param owner 只要这个发起人的，可空
     * @param chat 通道内的地址，可空
     * @param sessionKey 完整会话键，可空
     * @param limit 最多几条；超出上限按上限算
     * @param user 请求头里的用户标识，允许缺失
     * @return 200 加待批列表；没有装配审批时 404
     */
    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<List<ApprovalView>> pending(
            @RequestParam(value = "owner", required = false) String owner,
            @RequestParam(value = "chat", required = false) String chat,
            @RequestParam(value = "sessionKey", required = false) String sessionKey,
            @RequestParam(value = "limit", defaultValue = "50") int limit,
            @RequestHeader(value = HttpPrincipalResolver.USER_HEADER, required = false) String user) {
        // 认人放在最前面，与按编号读那条同一口径：未认人的请求不该知道这里有东西在等着被批。
        Principal principal = principalResolver.resolve(user);
        Approvals decider = deciders.getIfAvailable();
        if (decider == null) {
            log.debug("没有装配审批，/api/approvals 一律 404");
            return ResponseEntity.notFound().build();
        }
        String chatRef = chat == null || chat.isBlank()
                ? null
                : principalResolver.chatId(principal.userId(), chat);
        List<ApprovalView> views =
                decider.pending(new Approvals.PendingQuery(owner, chatRef, sessionKey, limit))
                        .stream().map(ApprovalView::of).toList();
        return ResponseEntity.ok(views);
    }

    /**
     * 替一条请求下结论。
     *
     * <p>请求体里只有两件事：批还是拒、以及理由（拒绝时回灌给模型）。没有「谁」：
     * 点按钮的人由通道认出来（HTTP 是请求头，飞书是卡片事件的 operator），
     * 让调用方自己报身份的话，自批那一条就只是一句口头约定。
     *
     * @param id 审批编号
     * @param request 决定与理由
     * @param user 请求头里的用户标识，允许缺失
     * @return 状态码由 {@link #statusOf} 决定，body 是状态名与一句话
     */
    @PostMapping(path = "/{id}", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<DecisionResponse> decide(@PathVariable("id") String id,
                                                   @RequestBody DecisionRequest request,
                                                   @RequestHeader(value = HttpPrincipalResolver.USER_HEADER,
                                                           required = false) String user) {
        Principal approver = principalResolver.resolve(user);
        Approvals decider = deciders.getIfAvailable();
        if (decider == null) {
            log.debug("没有装配审批，/api/approvals 一律 404：id={}", id);
            return ResponseEntity.notFound().build();
        }
        Approvals.Result result =
                decider.decide(id, approver.userId(), request.choice(), request.reason());
        return ResponseEntity.status(statusOf(result.verdict()))
                .body(new DecisionResponse(result.verdict().name().toLowerCase(),
                        result.detail()));
    }

    /** 结论到 HTTP 状态码的映射。只在这一处，卡片那一侧用的是同一张表的 toast 文案。 */
    static HttpStatus statusOf(ApprovalVerdict verdict) {
        return switch (verdict) {
            case GRANTED, DENIED -> HttpStatus.OK;
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case NOT_APPROVER, SELF_APPROVAL -> HttpStatus.FORBIDDEN;
            case EXPIRED, ALREADY_DECIDED -> HttpStatus.CONFLICT;
            // 不适用也是"这个按钮别点"：那条请求仍然挂着，换一档再来。
            case NOT_APPLICABLE -> HttpStatus.CONFLICT;
        };
    }

    /** 认人失败是"不该进来"，回 401；与聊天那一侧同一个口径。 */
    @ExceptionHandler(PrincipalRejectedException.class)
    public ResponseEntity<ErrorResponse> onPrincipalRejected(PrincipalRejectedException exception) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(new ErrorResponse(exception.reason()));
    }

    /**
     * 一次决定的请求体。
     *
     * <p>三档：{@code approved} 是"批这一次"，{@code always} 是"以后都放行"（带上它时
     * {@code approved} 也要为真），两者都假是拒绝。与卡片上的三个按钮一一对应——两个入口
     * 传的是同一件事，否则"同一张请求在飞书里批不了长期、在接口里能批"这种差异没人查得出来。
     *
     * @param approved true 批准（至少这一次），false 拒绝
     * @param always true 表示"以后都放行"，只在 {@code approved} 为真时有意义
     * @param reason 拒绝的理由，批准时可以不给
     */
    public record DecisionRequest(boolean approved, boolean always, String reason) {

        /**
         * 反序列化的入口。缺的字段按"没有"处理。
         *
         * <p>三个组件都是原始类型，而 JSON 里完全可能只写 {@code {"approved": true}}：这时
         * {@code always} 与 {@code reason} 都是缺的。直接让 Jackson 走规范构造器，缺的原始类型会被
         * 当成 {@code null} 填进去，报的是 {@code Cannot map null into type boolean}——一条 400，
         * 而调用方传的东西完全合法。
         *
         * <p>所以显式声明一个 creator，先用包装类型接住，再由这里收窄。
         *
         * @param approved true 批准，缺省为 false
         * @param always true 表示"以后都放行"，缺省为 false
         * @param reason 拒绝的理由，可以不给
         * @return 一次决定的请求体
         */
        @JsonCreator
        static DecisionRequest of(@JsonProperty("approved") Boolean approved,
                                  @JsonProperty("always") Boolean always,
                                  @JsonProperty("reason") String reason) {
            return new DecisionRequest(Boolean.TRUE.equals(approved), Boolean.TRUE.equals(always), reason);
        }

        /**
         * 两档那一版（兼容只有批/拒的调用方）。
         *
         * @param approved true 批准，false 拒绝
         * @param reason 拒绝的理由
         */
        public DecisionRequest(boolean approved, String reason) {
            this(approved, false, reason);
        }

        /**
         * 这个请求体说的是哪一档。
         *
         * @return 结论档位
         */
        ApprovalChoice choice() {
            if (!approved) {
                return ApprovalChoice.DENY;
            }
            return always ? ApprovalChoice.ALLOW_ALWAYS : ApprovalChoice.ALLOW_ONCE;
        }
    }

    /**
     * 一次决定的结果。
     *
     * @param verdict 小写档位名（{@code granted}、{@code denied}、{@code expired}、
     *                {@code not_found} 等），与库里 {@code approval_request.status} 不是一回事：
     *                那个只有三种
     * @param detail 给人看的一句话
     */
    public record DecisionResponse(String verdict, String detail) {
    }

    /**
     * 一条请求对外露出的样子。字段与 {@link Approvals.Pending} 一一对应，
     * 只少 {@code argsDigest}：指纹是给机器比的，人要看 {@code argsSummary}。
     *
     * @param allowAlways 这一条接不接受"以后都放行"；为 false 时调用方不该给那个按钮
     */
    public record ApprovalView(String id, String executionId, String owner, String toolName,
                               String argsSummary, String status, boolean expired, Instant expiresAt,
                               boolean allowAlways) {

        static ApprovalView of(Approvals.Pending pending) {
            return new ApprovalView(pending.id(), pending.executionId(), pending.owner(), pending.toolName(),
                    pending.argsSummary(), pending.status(), pending.expired(), pending.expiresAt(),
                    pending.allowAlways());
        }
    }

    /**
     * 认人失败时的响应体。
     *
     * @param error 拒绝原因
     */
    public record ErrorResponse(String error) {
    }
}
