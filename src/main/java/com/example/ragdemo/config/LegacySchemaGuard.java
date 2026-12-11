package com.example.ragdemo.config;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

/**
 * Flyway 启动引导（P1-Final-A / F1）：**先判定、后迁移**，杜绝错误 baseline。
 *
 * <p>Spring Boot 自动 Flyway 已关闭（{@code spring.flyway.enabled=false}），由本类唯一执行：
 * <ol>
 *   <li>已有 {@code flyway_schema_history} ⇒ 直接 migrate（常规升级）；</li>
 *   <li>空库 ⇒ migrate（执行 V1 全量基线）；</li>
 *   <li>非空且结构匹配 V11 ⇒ 受控 {@code baseline(11)} 后再 migrate；</li>
 *   <li>其余 ⇒ 抛异常，应用启动失败（不产生部分迁移、不写 history）。</li>
 * </ol>
 */
@Slf4j
@Component
public class LegacySchemaGuard implements InitializingBean {

    static final String BASELINE_VERSION = "11";

    private final DataSource dataSource;

    public LegacySchemaGuard(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public void afterPropertiesSet() {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        Flyway flyway = Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .baselineOnMigrate(false)
                .baselineVersion(BASELINE_VERSION)
                .load();

        if (SchemaCompatibility.hasFlywayHistory(jdbc)) {
            flyway.migrate();
            log.info("[flyway] 常规迁移完成（已有 history）");
            return;
        }
        SchemaCompatibility.State state = SchemaCompatibility.decide(jdbc);
        switch (state) {
            case EMPTY -> {
                flyway.migrate();
                log.info("[flyway] 空库初始化完成（V1 baseline）");
            }
            case V11 -> {
                flyway.baseline();
                log.warn("[flyway] 检测到完整 V11 历史结构，已受控 baseline={}", BASELINE_VERSION);
                flyway.migrate();
            }
            default -> throw new IllegalStateException(
                    "UNVERIFIED_LEGACY_SCHEMA: 数据库非空但结构不匹配 V11 指纹，拒绝自动迁移。"
                            + "请人工核对后执行受控 baseline（见 P1-Final-A 实施说明）");
        }
    }
}
