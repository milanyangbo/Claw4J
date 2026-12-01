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
 * {@code claw4j-agent/src/main/resources/db/migration} 的**真实文件**，不复制——V5__run.sql 里的
 * 六张表早就执行过，迁移不能拆（拆了已部署的库 checksum 对不上）。本模块自己那一份
 * （{@code V9__usage_quota.sql}，ADR-0059 的额度账本）也在仓库里，两条一起跑。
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
                .locations(migrationsDirs())
                .load()
                .migrate();
        return new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
    }

    /**
     * 迁移目录：agent 的那份（V3–V6）+ 本模块自己那份（V9）。
     *
     * <p>两条都要：本模块的表（`V9__usage_quota.sql`）在自己的资源里，而它依赖 agent 的
     * `V5__run.sql` 建好的 `claw4j_run` schema；只跑一条，另一半就会红在"表不存在"上。
     * 都不复制，指向仓库里的真实文件——复制一份会让"测试用的是旧 DDL"这种错静默很久。
     *
     * <p>取不到时直接抛：这条路只在「pom 里的系统属性没生效」时走到，而那时候所有用例都会红在
     * 「表不存在」上——那是一条指向 SQL 的假线索，不如在这里说清是哪一格配置没了。
     *
     * @return 迁移目录的绝对路径，按 Flyway 的 locations 形式
     */
    private static String[] migrationsDirs() {
        String configured = System.getProperty("claw4j.migrations.dir");
        Path agent = configured == null
                ? Path.of("..", "claw4j-agent", "src", "main", "resources", "db", "migration")
                : Path.of(configured);
        if (!Files.isDirectory(agent)) {
            throw new IllegalStateException("找不到迁移目录 " + agent.toAbsolutePath()
                    + "：检查 pom 里 surefire 的 claw4j.migrations.dir");
        }
        Path own = Path.of("src", "main", "resources", "db", "migration");
        if (!Files.isDirectory(own)) {
            throw new IllegalStateException("找不到本模块的迁移目录 " + own.toAbsolutePath()
                    + "：V9__usage_quota.sql 应该在这里");
        }
        return new String[] {
                "filesystem:" + agent.toAbsolutePath(),
                "filesystem:" + own.toAbsolutePath()};
    }
}
