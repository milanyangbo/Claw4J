package io.github.claw4j.governance;

import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 真库那一套：把仓库里那份真实迁移跑在容器上，交回一个指着它的 {@code JdbcTemplate}。
 *
 * <p>为什么本模块要起容器（ADR-0057 代价一）：这里被测的东西有一半是 SQL 本身——
 * 「只在还挂着且没过期的那一行上落得下来」「按 seq 而不是按时间翻页」「假名密钥 on conflict 只留一把」。
 * 拿假的 {@code JdbcTemplate} 去测，断言只能落在「传了几个参数」上，而那行 where 改坏了它照样绿。
 *
 * <p>迁移目录由 surefire 传进来（见 pom 里 {@code claw4j.migrations.dir}），指向
 * {@code claw4j-agent/src/main/resources/db/migration} 的**真实文件**，不复制。本模块自己没有迁移：
 * V5__run.sql 里的六张表早就执行过，迁移不能拆（拆了已部署的库 checksum 对不上）。
 *
 * <p>镜像必须是 pgvector 那个：整条迁移链里的 {@code V4__rag.sql} 要 {@code create extension vector}。
 */
public final class PostgresDb {

    /** 与 app 侧同一个镜像：整条迁移链要能一次跑完，就不该为了「只用到一张表」换一个瘦镜像。 */
    public static final String IMAGE = "pgvector/pgvector:pg16";

    private PostgresDb() {
    }

    /**
     * 起一个空库、跑完全部迁移，返回连它的模板。
     *
     * @return 指向这个库的模板
     */
    public static JdbcTemplate fresh() {
        PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(IMAGE);
        postgres.start();
        return migrate(postgres);
    }

    /**
     * 在已启动的容器上跑迁移。
     *
     * @param postgres 已启动的容器
     * @return 指向这个库的模板
     */
    public static JdbcTemplate migrate(PostgreSQLContainer<?> postgres) {
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("filesystem:" + migrationsDir())
                .load()
                .migrate();
        return new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
    }

    /**
     * 迁移目录。
     *
     * <p>取不到时直接抛：这条路只在「pom 里的系统属性没生效」时走到，而那时候所有用例都会红在
     * 「表不存在」上——那是一条指向 SQL 的假线索，不如在这里说清是哪一格配置没了。
     *
     * @return 迁移目录的绝对路径
     */
    private static String migrationsDir() {
        String configured = System.getProperty("claw4j.migrations.dir");
        Path dir = configured == null
                ? Path.of("..", "claw4j-agent", "src", "main", "resources", "db", "migration")
                : Path.of(configured);
        if (!Files.isDirectory(dir)) {
            throw new IllegalStateException("找不到迁移目录 " + dir.toAbsolutePath()
                    + "：检查 pom 里 surefire 的 claw4j.migrations.dir");
        }
        return dir.toAbsolutePath().toString();
    }
}
