package io.github.claw4j.app;

import io.github.claw4j.channel.dingtalk.client.DingtalkProperties;
import io.github.claw4j.channel.feishu.sdk.FeishuChannelProperties;
import io.github.claw4j.channel.slack.client.SlackProperties;
import io.github.claw4j.channel.wecom.client.WecomProperties;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 启动期自洽校验：通道凭据半配就起不来（ADR-0066 票 02）。
 *
 * <p>半配（只填了 app-id、漏了 app-secret）以前是「{@code configured()} 为 false → 整块不装配」，
 * 启动日志里一句话都没有。那种状态最像接上了：进程在跑、端口在听，而机器人根本没连。
 *
 * <p>判据必须窄：{@code enabled=true} 且凭据**全空**是本地常态，那是「这个通道没开」，不是错。
 * 只有「填了一部分又没填完」才是配置错误。
 */
@Component
class ChannelCredentialCheck implements InitializingBean {

    /** 通道名 → 缺的短键名。只有半配的通道会出现在这里。 */
    private final Map<String, List<String>> halfConfigured;

    ChannelCredentialCheck(ObjectProvider<FeishuChannelProperties> feishu,
                           ObjectProvider<WecomProperties> wecom,
                           ObjectProvider<DingtalkProperties> dingtalk,
                           ObjectProvider<SlackProperties> slack) {
        Map<String, List<String>> collected = new LinkedHashMap<>();
        FeishuChannelProperties feishuProps = feishu.getIfAvailable();
        if (feishuProps != null) {
            collect(collected, "feishu", feishuProps.isEnabled(),
                    feishuProps.missing(), FeishuChannelProperties.CREDENTIAL_KEYS);
        }
        WecomProperties wecomProps = wecom.getIfAvailable();
        if (wecomProps != null) {
            collect(collected, "wecom", wecomProps.isEnabled(),
                    wecomProps.missing(), WecomProperties.CREDENTIAL_KEYS);
        }
        DingtalkProperties dingtalkProps = dingtalk.getIfAvailable();
        if (dingtalkProps != null) {
            collect(collected, "dingtalk", dingtalkProps.isEnabled(),
                    dingtalkProps.missing(), DingtalkProperties.CREDENTIAL_KEYS);
        }
        SlackProperties slackProps = slack.getIfAvailable();
        if (slackProps != null) {
            collect(collected, "slack", slackProps.isEnabled(),
                    slackProps.missing(), SlackProperties.CREDENTIAL_KEYS);
        }
        this.halfConfigured = Map.copyOf(collected);
    }

    @Override
    public void afterPropertiesSet() {
        verify(halfConfigured);
    }

    /**
     * 判定本身。抽成静态方法是为了不靠容器也能验。
     *
     * @param halfConfigured 通道名 → 缺的短键名；只应包含半配的通道
     * @throws IllegalStateException 有通道填了一部分凭据却没填完
     */
    static void verify(Map<String, List<String>> halfConfigured) {
        if (halfConfigured.isEmpty()) {
            return;
        }
        StringBuilder message = new StringBuilder("这几条通道填了一部分凭据，但没填完：");
        halfConfigured.forEach((channel, missing) -> message
                .append("\n  - claw4j.channel.").append(channel)
                .append(" 缺 ").append(String.join("、", missing)));
        message.append("\n半配等同于没配：整个通道不会装配，日志里也不会有动静。")
                .append("要么把缺的补齐，要么把凭据全部清空（全空表示这个通道没开）。");
        throw new IllegalStateException(message.toString());
    }

    /**
     * 半配才记：全空是「这个通道没开」，填全了装配条件成立。
     *
     * @param into     收集结果
     * @param channel  通道名（与配置项前缀同名）
     * @param enabled  通道开关
     * @param missing  缺的短键名
     * @param allKeys  这个通道的必填项
     */
    private static void collect(Map<String, List<String>> into, String channel, boolean enabled,
                                List<String> missing, List<String> allKeys) {
        if (enabled && !missing.isEmpty() && missing.size() < allKeys.size()) {
            into.put(channel, missing);
        }
    }
}
