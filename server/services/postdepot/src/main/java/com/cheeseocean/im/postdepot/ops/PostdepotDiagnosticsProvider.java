package com.cheeseocean.im.postdepot.ops;

import com.cheeseocean.im.common.core.business.model.MediaObject;
import com.cheeseocean.im.common.core.business.repository.MediaRepository;
import com.cheeseocean.im.common.core.ops.OpsDiagnosticsProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * {@code postdepot} 只读媒体对象状态诊断提供者（不返回任何预签名 URL 或文件内容）。
 *
 * @author xxxcrel
 */
@Component
public class PostdepotDiagnosticsProvider implements OpsDiagnosticsProvider {

    private final MediaRepository mediaRepository;

    public PostdepotDiagnosticsProvider(ObjectProvider<MediaRepository> mediaRepositoryProvider) {
        this.mediaRepository = mediaRepositoryProvider.getIfAvailable();
    }

    @Override
    public Map<String, Object> diagnoseMessage(String msgId) {
        if (mediaRepository == null) {
            return Map.of();
        }
        Optional<MediaObject> opt = mediaRepository.findObjectById(msgId);
        if (opt.isEmpty()) {
            return Map.of();
        }
        MediaObject obj = opt.get();
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("mediaId", obj.getMediaId());
        info.put("mediaType", obj.getMediaType() == null ? null : obj.getMediaType().name());
        info.put("status", obj.getStatus() == null ? null : obj.getStatus().name());
        info.put("fileSize", obj.getFileSize());
        info.put("mimeType", obj.getMimeType());
        return Map.of("mediaObject", info);
    }
}
