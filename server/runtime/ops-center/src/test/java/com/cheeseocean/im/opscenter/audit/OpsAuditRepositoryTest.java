package com.cheeseocean.im.opscenter.audit;

import com.cheeseocean.im.common.ops.dto.OpsAuditLogDTO;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OpsAuditRepositoryTest {

    @Test
    void persistsPendingAndCompletedAuditLogInH2PostgresMode() throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:ops_audit_test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                "sa",
                "");
        Path schemaPath = Path.of("../../../distro/postgres/schema-ops.sql").toAbsolutePath().normalize();
        try (Connection connection = dataSource.getConnection()) {
            ScriptUtils.executeSqlScript(connection, new FileSystemResource(schemaPath));
        }
        JdbcClient jdbcClient = JdbcClient.create(dataSource);

        @SuppressWarnings("unchecked")
        ObjectProvider<JdbcClient> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(jdbcClient);

        OpsAuditRepository repository = new OpsAuditRepository(provider);
        String auditId = repository.recordPending(
                "alice", "runtime.log", "NODE", "gw-01", "{\"level\":\"DEBUG\"}", "trace timeout");
        repository.markCompleted(auditId, true, null);

        List<OpsAuditLogDTO> logs = repository.listRecent(10);
        assertEquals(1, logs.size());
        assertEquals(auditId, logs.get(0).getAuditId());
        assertEquals("alice", logs.get(0).getOperatorName());
        assertEquals(OpsAuditRepository.STATUS_SUCCEEDED, logs.get(0).getStatus());
        assertNotNull(logs.get(0).getCompletedAt());
    }
}
