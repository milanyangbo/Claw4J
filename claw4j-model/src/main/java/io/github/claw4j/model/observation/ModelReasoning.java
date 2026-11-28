package io.github.claw4j.model.observation;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.deepseek.DeepSeekAssistantMessage;

/**
 * 从模型响应里取「思维链」。
 *
 * <p>为什么要单独有这么一处：{@code reasoning_content} 只有带思考的那几家有，而且各自落在自己的
 * 消息子类上（DeepSeek 是 {@link DeepSeekAssistantMessage#getReasoningContent()}）。观察层
 * （{@code claw4j-agent}）如果直接认这个类，就等于把「这个部署用的是哪家模型」写进了埋点代码——
 * 换一家要改埋点，而这正是 {@code claw4j-model} 存在的意义：供应商的差异都收在这一层。
 *
 * <p>所以「知道 DeepSeek」留在这里，上面只调 {@link #of(ChatResponse)}。没开观测时它一次都不会被调；
 * 取不到就是 null，不补空串——「这家不返回思维链」与「返回了空」是两件事。
 */
public final class ModelReasoning {

    private ModelReasoning() {
    }

    /**
     * 取这一轮响应的思维链。
     *
     * <p>不看 metadata、不按 key 猜：适配器把内容放在哪个字段是它自己的事，这里只认类型。
     * 将来接了第二家带思考的模型，加一个 {@code instanceof} 分支就行，调用方一个字不用改。
     *
     * @param response 模型响应，可为 null（流式汇总拿不到时就是 null）
     * @return 思维链；这家模型没有这一项时为 null
     */
    public static String of(ChatResponse response) {
        if (response == null || response.getResult() == null) {
            return null;
        }
        AssistantMessage output = response.getResult().getOutput();
        if (output instanceof DeepSeekAssistantMessage deepSeek) {
            return deepSeek.getReasoningContent();
        }
        return null;
    }
}
