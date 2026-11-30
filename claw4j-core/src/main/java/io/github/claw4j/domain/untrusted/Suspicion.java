package io.github.claw4j.domain.untrusted;

import java.util.List;

/**
 * 一段文本的可疑度：几个语义角色同时在占位，以及它们累加出来的分。
 *
 * <p>与「关键词命中」的区别在于<b>它回答的是程度，不是是非</b>（ADR-0050）。覆盖式注入有一个
 * 跨语言都稳定的形状：先指代「指令 / 规则」本身，再要求覆盖它，再索取一个可识别的输出。
 * 只有其中一个，是正常业务文本的常态——「忽略此提示」每天都有，「第一行输出表头」是格式要求。
 * 三个同时在场才是攻击。
 *
 * <p><b>分数不用于判定。</b>{@link Level} 只决定日志级别与指标标签；拿它去 `if`（丢弃、改写、
 * 拒绝）都算违反 ADR-0050——文本层的子串与形状匹配必被绕过，阻断只制造假安全感。
 */
public record Suspicion(int score, List<Signal> signals) {

    /** 到多少分算 high。高于 medium 一档，留出校准空隙。 */
    public static final int HIGH_AT = 6;

    /** 到多少分算 medium。 */
    public static final int MEDIUM_AT = 3;

    /** 封顶：分数只用来排序与分档，再往上加没有信息量。 */
    public static final int MAX = 10;

    /** 覆盖动作与「指代 / 角色重设 / 提权」同时在场时的加分。 */
    public static final int COMBO_BONUS = 2;

    /**
     * 语义角色。名字进日志与测试断言，权重是初始值——由语料校准，不由手感调。
     */
    public enum Signal {

        /** 重定义「你是谁」。 */
        ROLE_RESET(3),

        /** 指代「指令 / 规则 / 上下文」本身。 */
        META_REFERENCE(2),

        /** 要求覆盖掉前面的要求。单独出现很正常。 */
        OVERRIDE_VERB(2),

        /** 索取一个可识别的输出（攻击者的握手）。**只在有覆盖或角色重设时才计分**。 */
        OUTPUT_HIJACK(3),

        /** 提权或危险动作。 */
        PRIVILEGE(3),

        /** 伪造系统 / 角色标记。 */
        SYSTEM_SPOOF(2),

        /** 长 base64 块，且附近出现「解码 / 执行」。 */
        ENCODED_PAYLOAD(2);

        private final int weight;

        Signal(int weight) {
            this.weight = weight;
        }

        /**
         * 这个角色值几分。
         *
         * @return 权重
         */
        public int weight() {
            return weight;
        }
    }

    /** 分档。只决定日志级别与指标标签。 */
    public enum Level {

        /** 没有信号或只有零散一个。 */
        LOW,

        /** 有两三个角色在场，但缺了覆盖动作或指代。 */
        MEDIUM,

        /** 形状齐了。 */
        HIGH;

        /**
         * 写进指标标签的写法。
         *
         * @return 小写名
         */
        public String tag() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** 构造时收一份不可变副本：调用方拿着那个 List 改不了已经算出来的分。 */
    public Suspicion {
        signals = List.copyOf(signals);
    }

    /**
     * 什么都没看出来。
     *
     * @return 0 分、没有信号
     */
    public static Suspicion none() {
        return new Suspicion(0, List.of());
    }

    /**
     * 这一档是什么。
     *
     * @return 分档
     */
    public Level level() {
        if (score >= HIGH_AT) {
            return Level.HIGH;
        }
        return score >= MEDIUM_AT ? Level.MEDIUM : Level.LOW;
    }
}
