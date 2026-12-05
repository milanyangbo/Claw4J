package io.github.claw4j.agent.session;

import java.util.Objects;

import io.github.claw4j.domain.port.SessionAdmin;

import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionRepository;

/**
 * 会话写入口的 JDBC 实现。
 *
 * <p>两件事都走框架：改名是 {@code SessionRepository#save}（契约就是"更新 metadata"），
 * 删除是 {@code SessionRepository#delete}。没有一条自己写的 SQL——框架那两张表的行由它自己管，
 * 我们绕着写等于在它的版本迁移里埋雷。
 */
public final class JdbcSessionAdmin implements SessionAdmin {

    private final SessionRepository repository;

    /**
     * @param repository 会话仓储（框架的，装配的是 JDBC 实现）
     */
    public JdbcSessionAdmin(SessionRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository");
    }

    @Override
    public boolean rename(String owner, String sessionId, String title) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(title, "title");
        Session current = repository.findById(sessionId);
        if (current == null || !owner.equals(SessionMetadata.ownerOf(current))) {
            return false;
        }
        // createdAt 与 expiresAt 原样带回：前者框架会保留，后者是这条会话的过期策略，
        // 改个名字不该顺手把它变成"永不过期"。
        repository.save(Session.builder()
                .id(current.id())
                .createdAt(current.createdAt())
                .expiresAt(current.expiresAt())
                .metadata(SessionMetadata.withTitle(current, title))
                .build());
        return true;
    }

    @Override
    public boolean remove(String owner, String sessionId) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(sessionId, "sessionId");
        Session current = repository.findById(sessionId);
        if (current == null || !owner.equals(SessionMetadata.ownerOf(current))) {
            return false;
        }
        repository.delete(sessionId);
        return true;
    }
}
