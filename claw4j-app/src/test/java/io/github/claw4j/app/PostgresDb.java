package io.github.claw4j.app;

import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * 真库那一套：把迁移跑在这个容器上，交回一个指着它的 {@code JdbcTemplate}。
 *
 * <p>为什么单独一个类：这段是四张票各自抄了一遍的（审批、定时、持久化），
 * 抄的时候一字不差，改的时候只会改一处——迁移一旦有了"某个类少跑一步"的分叉，
 * 排错的成本远高于省下的四行。容器本身仍由各测试类自己声明：{@code @Container} 的语义是
 * "这个类自己起一个"，收成共享单例会让并行跑的用例互相看见对方的数据。
 *
 * <p>镜像必须是 pgvector 那个：同一批迁移里的 {@code V1__schema.sql} 要 {@code create extension vector}。
 */
final class PostgresDb {

    private PostgresDb() {
    }

    /**
     * 在本容器上跑完全部迁移，返回连它的 {@code JdbcTemplate}。
     *
     * @param postgres 已启动的容器
     * @return 指向这个库的模板
     */
    static JdbcTemplate migrate(PostgreSQLContainer<?> postgres) {
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .load()
                .migrate();
        return new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
    }
}
