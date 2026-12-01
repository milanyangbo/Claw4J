-- 意图的索引与全文召回对齐 OpenClaw（ADR-0036 顶部那条修订，2026-12-01）。
--
-- V3 已经建过这两条 btree，改列只能重建：迁移已应用，回改会让 Flyway 的校验和对不上。

drop index if exists claw4j_session.standing_intents_lifecycle;

create index standing_intents_lifecycle
    on claw4j_session.standing_intents (status, expires_at, last_fired_at);

drop index if exists claw4j_session.standing_intents_scope;

-- 首列仍是 owner：一个库多租户，按人查是第一条过滤。status 是它的顺序里我们缺的那一列。
create index standing_intents_scope
    on claw4j_session.standing_intents (owner, status, channel_scope, sender_scope);

-- 全文召回：英文原话里任一实词出现在 trigger_keywords 里即算候选。
-- 查询串由 IntentMatcher#ftsQuery 拼成 (word | word | …)，AND 语义会把整句召回到零条。
-- 用单参的 to_tsvector 建不了索引（它随配置变），必须写死 'simple'。
create index standing_intents_fts
    on claw4j_session.standing_intents
    using gin (to_tsvector('simple', trigger_keywords));
