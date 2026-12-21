package com.cheeseocean.im.postbook.ops;

import com.cheeseocean.im.common.api.session.UserSecurityState;
import com.cheeseocean.im.common.core.business.repository.UserSecurityStateRepository;
import com.cheeseocean.im.common.core.ops.OpsDiagnosticsProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * {@code postbook} 只读实体诊断提供者（用户安全水位，零明文泄漏；会话序列诊断归口 {@code postmaster} 历史域）。
 *
 * @author xxxcrel
 */
@Component
public class PostBookDiagnosticsProvider implements OpsDiagnosticsProvider {

    private final UserSecurityStateRepository userSecurityStateRepository;

    public PostBookDiagnosticsProvider(
            ObjectProvider<UserSecurityStateRepository> userSecurityStateRepositoryProvider) {
        this.userSecurityStateRepository = userSecurityStateRepositoryProvider == null
                ? null : userSecurityStateRepositoryProvider.getIfAvailable();
    }

    @Override
    public Map<String, Object> diagnoseUser(String userId) {
        if (userSecurityStateRepository == null) {
            return Map.of();
        }
        Optional<UserSecurityState> stateOpt = userSecurityStateRepository.findByUserId(userId);
        Map<String, Object> security = new LinkedHashMap<>();
        if (stateOpt.isPresent()) {
            UserSecurityState state = stateOpt.get();
            security.put("banned", state.isBanned());
            security.put("tokenVersion", state.getTokenVersion());
            security.put("revokedBeforeMs", state.getRevokedBeforeMs());
            security.put("updatedAt", state.getUpdatedAt());
        } else {
            security.put("exists", false);
        }
        return Map.of("securityState", security);
    }

    @Override
    public Map<String, Object> diagnoseConversation(String conversationId) {
        return Map.of("sequenceDiagnosticsAvailable", false, "reason", "owned_by_postmaster_history");
    }
}
