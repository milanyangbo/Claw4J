package io.github.claw4j.exec;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 命令文本的引号感知扫描：命令怎么分段、段里真正的可执行名从哪开始、引号外有没有"只能拒绝"的记号。
 *
 * <p>它只回答"文本长什么样"，不回答"准不准跑"——后者在 {@link ExecPolicy}。分开是为了让两件事
 * 各自有名字：扫描错一次，白名单与分段会同时错，而它们的错法完全不同。
 *
 * <p><b>为什么必须认引号：</b>不认的时候 {@code grep 'a\|b' f} 会被当成两条命令，
 * 于是白名单永远不命中、分段永远拆不开（`analysisOk=false`），一次合法调用换一次审批。
 *
 * <p><b>认到什么程度：</b>单引号里一切字面（含反斜杠）；双引号里认反斜杠转义；引号外的反斜杠
 * 吃掉下一个字符（{@code \;} 是字面分号）。<b>不</b>处理 {@code $(...)} 内部、不处理 here-string、
 * 不解析 glob——那些留"宁可多问一次"。
 */
final class ShellText {

    /**
     * 会被剥掉一层的包装器。照 Claude Code 的剥离表：它们把参数当命令执行，
     * 不剥的话 {@code timeout 30 python3 x.py} 的首 token 是 {@code timeout}，
     * 于是明明在名单里的命令也要人点一次。
     *
     * <p>{@code env} / {@code npx} / {@code docker exec} 这类<b>不剥</b>：它们能换掉整棵进程环境，
     * 剥了等于替调用方决定"里面的命令才算数"。
     */
    private static final Set<String> WRAPPERS =
            Set.of("timeout", "time", "nice", "nohup", "stdbuf", "command", "builtin");

    private ShellText() {
    }

    /**
     * 引号外有没有"重定向"或"后台"记号。
     *
     * <p>这两种与分隔符不同：{@code a; b} 能切成两段各判各的，而 {@code a > out} 里的
     * {@code > out} 是这一段的一部分，白名单里的 {@code a} 一个字符都没覆盖到它。
     * 单个 {@code &} 同理——后台执行由工具自己的参数表达，不由命令尾巴上的 {@code &}。
     *
     * @param command 整条命令，可以为 {@code null}
     * @return 引号外出现 {@code >}、{@code <} 或单个 {@code &} 时为 {@code true}
     */
    static boolean redirectsOrBackgrounds(String command) {
        if (command == null) {
            return false;
        }
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (inSingle) {
                inSingle = c != '\'';
                continue;
            }
            if (inDouble) {
                if (c == '\\' && i + 1 < command.length()) {
                    i++;
                } else if (c == '"') {
                    inDouble = false;
                }
                continue;
            }
            if (c == '\'') {
                inSingle = true;
            } else if (c == '"') {
                inDouble = true;
            } else if (c == '\\' && i + 1 < command.length()) {
                i++;
            } else if (c == '>' || c == '<') {
                return true;
            } else if (c == '&') {
                if (i + 1 < command.length() && command.charAt(i + 1) == '&') {
                    i++;
                } else {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 这个字符是不是 shell 的段分隔符。
     *
     * @param c 一个字符
     * @return 是分隔符时为 {@code true}
     */
    static boolean separator(char c) {
        return c == ';' || c == '&' || c == '|' || c == '\n' || c == '\r';
    }

    /**
     * 按 shell 分隔符拆段，引号里的分隔符不算。
     *
     * <p>{@code &&} / {@code ||} / {@code ;} / {@code |} / 换行 / 单个 {@code &} 都算分隔符，
     * 空的段丢掉。引号原样留在段里——它们是命令的一部分，由调用方决定怎么读。
     *
     * @param command 整条命令
     * @return 段清单；命令为空时为空清单
     */
    static List<String> segments(String command) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (inSingle) {
                current.append(c);
                if (c == '\'') {
                    inSingle = false;
                }
                continue;
            }
            if (inDouble) {
                current.append(c);
                if (c == '\\' && i + 1 < command.length()) {
                    current.append(command.charAt(++i));
                } else if (c == '"') {
                    inDouble = false;
                }
                continue;
            }
            if (c == '\'') {
                inSingle = true;
            } else if (c == '"') {
                inDouble = true;
            } else if (c == ';' || c == '\n') {
                addSegment(out, current);
                continue;
            } else if (c == '&' || c == '|') {
                // && 与 || 当成一个分隔符，不拆出空段
                if (i + 1 < command.length() && command.charAt(i + 1) == c) {
                    i++;
                }
                addSegment(out, current);
                continue;
            }
            current.append(c);
        }
        addSegment(out, current);
        return List.copyOf(out);
    }

    /**
     * 剥掉开头的环境变量赋值与一层包装器，剩下真正要执行的那一段。
     *
     * <p>只剥一层：{@code timeout 30 nice cat a} 剥完是 {@code nice cat a}，首 token 仍不在名单里，
     * 于是走审批——比递归剥到底安全，代价是多问一次（递归剥下去，包装器可以叠无限层，
     * 每一层都要判对，判错一层就放行了一条没见过的命令）。
     *
     * <p>包装器自己的参数按形状跳：以 {@code -} 开头的选项、纯数字与时长（{@code 30} / {@code 10s}）。
     * 形状不像参数的（{@code timeout -s KILL 30 cat a} 里的 {@code KILL}）就停在它身上，
     * 后面那段自然匹配不上白名单——同样是"宁可多问一次"。
     *
     * @param segment 一段命令
     * @return 真正要执行的那一段；全是包装器/赋值时返回空串
     */
    static String withoutWrappers(String segment) {
        String text = segment == null ? "" : segment.strip();
        while (true) {
            String token = firstToken(text);
            if (token.isEmpty() || !assignment(token)) {
                break;
            }
            text = text.substring(token.length()).strip();
        }
        String head = firstToken(text);
        if (!WRAPPERS.contains(basename(head))) {
            return text;
        }
        text = text.substring(head.length()).strip();
        while (!text.isEmpty()) {
            String token = firstToken(text);
            if (!wrapperArgument(token)) {
                break;
            }
            text = text.substring(token.length()).strip();
        }
        return text;
    }

    private static String firstToken(String text) {
        int end = 0;
        while (end < text.length() && !Character.isWhitespace(text.charAt(end))) {
            end++;
        }
        return text.substring(0, end);
    }

    private static boolean assignment(String token) {
        int equals = token.indexOf('=');
        if (equals <= 0) {
            return false;
        }
        for (int i = 0; i < equals; i++) {
            char c = token.charAt(i);
            boolean legal = c == '_' || Character.isLetterOrDigit(c);
            if (!legal || (i == 0 && Character.isDigit(c))) {
                return false;
            }
        }
        return true;
    }

    private static boolean wrapperArgument(String token) {
        return token.startsWith("-") || token.matches("\\d+") || token.matches("\\d+[smhd]");
    }

    private static String basename(String token) {
        int slash = token.lastIndexOf('/');
        return slash < 0 ? token : token.substring(slash + 1);
    }

    private static void addSegment(List<String> out, StringBuilder current) {
        String text = current.toString().strip();
        if (!text.isEmpty()) {
            out.add(text);
        }
        current.setLength(0);
    }
}
