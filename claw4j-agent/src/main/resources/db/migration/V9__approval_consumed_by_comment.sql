-- 票 06：consumed_by 的注释说的是**批准人**（ADR-0053 裁决 2 落地之后的真实语义）。
--
-- 票 02 之后「用掉」这个动作就是批准本身：decide() 落 allowed 的同一条语句里
-- 写 consumed_at = now(), consumed_by = <批准人>，中间不再有第二个环节。
-- 于是这一列不再有「谁去把批准执行掉」这层含义——那个人不存在，去找只会得到空。
--
-- 执行身份另有出处：owner / principal_snapshot（当初提问的人），审计行按 approval_id
-- 回到这一行。注释里不写清这一点，补完注释反而更容易误解成"批准人就是执行人"。
--
-- 只改注释：列名、类型、ck_approval_request_consumed 都不动；V5 已应用，不回改它。
-- 这是纯文本变更，可重复执行，老库补一句 comment 即可。

comment on column claw4j_run.approval_request.consumed_by is
    '记的是批准人（点下同意的那个人）：批准那一刻即算消费（ADR-0053）。不是执行者——执行用 owner 的身份，审计按 approval_id 回到这一行';
