package com.cheeseocean.im.storage.jdbc.config;

import org.jooq.ExecuteContext;
import org.jooq.ExecuteListener;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.support.SQLErrorCodeSQLExceptionTranslator;
import org.springframework.jdbc.support.SQLExceptionTranslator;
import org.springframework.jdbc.support.SQLStateSQLExceptionTranslator;

import javax.sql.DataSource;
import java.sql.SQLException;

/**
 * 将 jOOQ 执行期 {@link SQLException} 统一翻译为 Spring {@link DataAccessException}
 * （含 {@code DuplicateKeyException}、{@code DeadlockLoserDataAccessException} 等），
 * 无需引入 {@code spring-boot-starter-jooq} 即可保持与 {@code JdbcTemplate} 一致的异常语义。
 *
 * @author xxxcrel
 */
public final class SpringJooqExceptionTranslator implements ExecuteListener {

    private final SQLExceptionTranslator translator;

    public SpringJooqExceptionTranslator(DataSource dataSource) {
        this.translator = dataSource != null
                ? new SQLErrorCodeSQLExceptionTranslator(dataSource)
                : new SQLStateSQLExceptionTranslator();
    }

    @Override
    public void exception(ExecuteContext context) {
        SQLException sqlException = context.sqlException();
        if (sqlException == null) {
            return;
        }
        DataAccessException translated = translator.translate("jOOQ", context.sql(), sqlException);
        if (translated != null) {
            context.exception(translated);
        }
    }
}
