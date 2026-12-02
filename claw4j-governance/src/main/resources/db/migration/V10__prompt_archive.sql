-- 整份提示词的存档（ADR-0063）。
--
-- 为什么需要它：span 上的 `claw4j.prompt` 截在 4000 字符（头 1200 / 尾 2600），而开 RAG 的一轮
-- 必然超过它——8 段 800 token 的块，中间那截就没了。于是"模型当时看到了什么"只能答一半。
--
-- 只在**被截断时**写：短提示词在 span 里是全的，再存一份只是把同一段业务文本多暴露一处。
--
-- 主键是执行编号：一轮工具循环会多次调模型，最后写进去的是"给出最终答案"那一次的输入。
-- 覆盖写而不是追加，所以这张表的行数等于"超长提示词的轮数"，不会因为工具循环翻倍。
--
-- 清理与审计同口径（30 天 / 10 万行，见 JdbcPromptArchive）：这张表里存的是业务正文，
-- 只写不删迟早变成没人敢动的历史包袱。
create table if not exists claw4j_run.prompt_archive (
    -- 这一轮的编号（与 claw4j.execution.id、审计事件同一个值）。
    execution_id text        primary key,
    -- 整份提示词。含人设、历史、注入的资料与这一问，就是发出去的那份。
    prompt       text        not null,
    -- 字符数。单独一列是为了不 count 就能看出"这一轮到底有多大"。
    prompt_chars integer     not null,
    created_at   timestamptz not null default now()
);

-- 清理按时间倒序删，没有它每轮清理都要全表扫。
create index if not exists idx_prompt_archive_created_at
    on claw4j_run.prompt_archive (created_at);
