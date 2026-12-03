-- 提权切换要落在同一个账本里（ADR-0068 裁决二）。
--
-- 这张表三处 check 都是**闭合词表**，扩漏一处，第一行 elevated.changed 就写不进去，
-- 而症状是"切换成功、审计没有"——不报错，最容易漏。

-- 1. kind
alter table claw4j_run.audit_event drop constraint ck_audit_event_kind;
alter table claw4j_run.audit_event add constraint ck_audit_event_kind check (
    kind in ('agent_run', 'tool_action', 'message', 'elevated'));

-- 2. action
alter table claw4j_run.audit_event drop constraint ck_audit_event_action;
alter table claw4j_run.audit_event add constraint ck_audit_event_action check (action in (
    'agent.run.started', 'agent.run.finished',
    'tool.action.started', 'tool.action.finished',
    -- 消息只做终态：queued / platform-started 那种进度行在 OpenClaw 里也不进活动清单。
    'message.inbound.processed', 'message.outbound.finished',
    'elevated.changed'));

-- 3. action_status：elevated.changed 既不是 *.started 也不是 *.finished，
--    前面四支都会把它判失败，所以必须单独一支。
alter table claw4j_run.audit_event drop constraint ck_audit_event_action_status;
alter table claw4j_run.audit_event add constraint ck_audit_event_action_status check (
    (action like '%.started' and status = 'started')
    or (action like '%.finished' and status <> 'started')
    or (action = 'message.inbound.processed'
        and status in ('succeeded', 'blocked', 'failed'))
    or (action = 'message.outbound.finished'
        and status in ('succeeded', 'blocked', 'failed', 'unknown'))
    or (action = 'elevated.changed' and status = 'succeeded'));

-- 4. 变更详情。为什么不挤进已有的列：reason_code 是消息行的闭集（只允许那四个组的词），
--    args_digest 是参数指纹（sha256 形状），塞 "full->off" 进去会让两列同时变得不可信。
--    格式：<from>-><to> until <ISO-8601>，只给 elevated.changed 用。
alter table claw4j_run.audit_event add column detail varchar(200);

comment on column claw4j_run.audit_event.detail is
    '变更详情，目前只有 elevated.changed 用：<from>-><to> until <ISO-8601>';
