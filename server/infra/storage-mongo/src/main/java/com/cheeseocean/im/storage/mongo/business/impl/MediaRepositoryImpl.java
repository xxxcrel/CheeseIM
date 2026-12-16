package com.cheeseocean.im.storage.mongo.business.impl;

import com.cheeseocean.im.common.api.media.MediaObjectStatus;
import com.cheeseocean.im.common.api.media.MediaTaskStatus;
import com.cheeseocean.im.common.api.media.MediaTaskType;
import com.cheeseocean.im.common.api.media.MediaType;
import com.cheeseocean.im.common.api.media.MediaUploadSessionStatus;
import com.cheeseocean.im.common.api.media.MediaVariantStatus;
import com.cheeseocean.im.common.api.media.MediaVariantType;
import com.cheeseocean.im.common.core.business.model.MediaObject;
import com.cheeseocean.im.common.core.business.model.MediaTask;
import com.cheeseocean.im.common.core.business.model.MediaUploadSession;
import com.cheeseocean.im.common.core.business.model.MediaVariant;
import com.cheeseocean.im.common.core.business.repository.MediaRepository;
import com.cheeseocean.im.common.core.objectstorage.UploadMode;
import com.cheeseocean.im.storage.mongo.business.document.MediaObjectDoc;
import com.cheeseocean.im.storage.mongo.business.document.MediaTaskDoc;
import com.cheeseocean.im.storage.mongo.business.document.MediaUploadSessionDoc;
import com.cheeseocean.im.storage.mongo.business.document.MediaVariantDoc;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * {@link MediaRepository} 的 MongoDB 扩展适配器实现。
 *
 * @author xxxcrel
 */
@Component
public class MediaRepositoryImpl implements MediaRepository {

    private final MongoTemplate mongoTemplate;

    public MediaRepositoryImpl(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    @Override
    public void saveObject(MediaObject mediaObject) {
        if (mediaObject == null || mediaObject.getMediaId() == null || mediaObject.getMediaId().isBlank()) {
            return;
        }
        mongoTemplate.save(toObjectDoc(mediaObject));
    }

    @Override
    public Optional<MediaObject> findObjectById(String mediaId) {
        if (mediaId == null || mediaId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(mongoTemplate.findById(mediaId, MediaObjectDoc.class))
                .map(MediaRepositoryImpl::toObjectDomain);
    }

    @Override
    public List<MediaObject> findObjectsByIds(Collection<String> mediaIds) {
        if (mediaIds == null || mediaIds.isEmpty()) {
            return new ArrayList<>();
        }
        Query query = Query.query(Criteria.where("_id").in(mediaIds));
        return mongoTemplate.find(query, MediaObjectDoc.class).stream()
                .map(MediaRepositoryImpl::toObjectDomain)
                .toList();
    }

    @Override
    public void updateObject(MediaObject mediaObject) {
        saveObject(mediaObject);
    }

    @Override
    public List<MediaObject> findObjectsByStatusesUpdatedBefore(
            Collection<MediaObjectStatus> statuses,
            long updatedBeforeMs,
            int limit) {
        if (statuses == null || statuses.isEmpty() || limit <= 0) {
            return new ArrayList<>();
        }
        List<String> names = statuses.stream().map(Enum::name).toList();
        Query query = Query.query(Criteria.where("status").in(names).and("updatedAt").lt(updatedBeforeMs))
                .with(Sort.by(Sort.Direction.ASC, "updatedAt"))
                .limit(limit);
        return mongoTemplate.find(query, MediaObjectDoc.class).stream()
                .map(MediaRepositoryImpl::toObjectDomain)
                .toList();
    }

    @Override
    public void saveUploadSession(MediaUploadSession session) {
        if (session == null || session.getUploadId() == null || session.getUploadId().isBlank()) {
            return;
        }
        mongoTemplate.save(toSessionDoc(session));
    }

    @Override
    public Optional<MediaUploadSession> findUploadSessionById(String uploadId) {
        if (uploadId == null || uploadId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(mongoTemplate.findById(uploadId, MediaUploadSessionDoc.class))
                .map(MediaRepositoryImpl::toSessionDomain);
    }

    @Override
    public Optional<MediaUploadSession> findUploadSessionByMediaId(String mediaId) {
        if (mediaId == null || mediaId.isBlank()) {
            return Optional.empty();
        }
        Query query = Query.query(Criteria.where("mediaId").is(mediaId));
        return Optional.ofNullable(mongoTemplate.findOne(query, MediaUploadSessionDoc.class))
                .map(MediaRepositoryImpl::toSessionDomain);
    }

    @Override
    public void updateUploadSession(MediaUploadSession session) {
        saveUploadSession(session);
    }

    @Override
    public List<MediaUploadSession> findExpiredOpenSessions(long nowMillis, int limit) {
        if (limit <= 0) {
            return new ArrayList<>();
        }
        Query query = Query.query(Criteria.where("status").is(MediaUploadSessionStatus.OPEN.name())
                        .and("expiresAt").lt(nowMillis))
                .with(Sort.by(Sort.Direction.ASC, "expiresAt"))
                .limit(limit);
        return mongoTemplate.find(query, MediaUploadSessionDoc.class).stream()
                .map(MediaRepositoryImpl::toSessionDomain)
                .toList();
    }

    @Override
    public void saveVariant(MediaVariant variant) {
        if (variant == null || variant.getVariantId() == null || variant.getVariantId().isBlank()) {
            return;
        }
        mongoTemplate.save(toVariantDoc(variant));
    }

    @Override
    public Optional<MediaVariant> findVariant(String mediaId, MediaVariantType variantType) {
        if (mediaId == null || mediaId.isBlank() || variantType == null) {
            return Optional.empty();
        }
        Query query = Query.query(Criteria.where("mediaId").is(mediaId)
                .and("variantType").is(variantType.getCode()));
        return Optional.ofNullable(mongoTemplate.findOne(query, MediaVariantDoc.class))
                .map(MediaRepositoryImpl::toVariantDomain);
    }

    @Override
    public List<MediaVariant> findVariantsByMediaIds(Collection<String> mediaIds) {
        if (mediaIds == null || mediaIds.isEmpty()) {
            return new ArrayList<>();
        }
        Query query = Query.query(Criteria.where("mediaId").in(mediaIds))
                .with(Sort.by(Sort.Direction.ASC, "createdAt"));
        return mongoTemplate.find(query, MediaVariantDoc.class).stream()
                .map(MediaRepositoryImpl::toVariantDomain)
                .toList();
    }

    @Override
    public void updateVariant(MediaVariant variant) {
        saveVariant(variant);
    }

    @Override
    public boolean saveTaskIfAbsent(MediaTask task) {
        if (task == null || task.getTaskId() == null || task.getTaskId().isBlank()
                || task.getMediaId() == null || task.getTaskType() == null) {
            return false;
        }
        if (findTaskByMediaIdAndType(task.getMediaId(), task.getTaskType()).isPresent()) {
            return false;
        }
        try {
            mongoTemplate.insert(toTaskDoc(task));
            return true;
        } catch (DuplicateKeyException ignored) {
            return false;
        }
    }

    @Override
    public Optional<MediaTask> findTaskByMediaIdAndType(String mediaId, MediaTaskType taskType) {
        if (mediaId == null || mediaId.isBlank() || taskType == null) {
            return Optional.empty();
        }
        Query query = Query.query(Criteria.where("mediaId").is(mediaId)
                .and("taskType").is(taskType.getCode()));
        return Optional.ofNullable(mongoTemplate.findOne(query, MediaTaskDoc.class))
                .map(MediaRepositoryImpl::toTaskDomain);
    }

    @Override
    public List<MediaTask> claimDueTasks(long nowMillis, String leaseOwner, long leaseExpiresAt, int limit) {
        if (limit <= 0 || leaseOwner == null || leaseOwner.isBlank()) {
            return new ArrayList<>();
        }
        Criteria claimable = new Criteria().orOperator(
                Criteria.where("status").in(MediaTaskStatus.PENDING.getCode(), MediaTaskStatus.FAILED.getCode())
                        .and("nextRetryAt").lte(nowMillis),
                Criteria.where("status").is(MediaTaskStatus.RUNNING.getCode())
                        .and("leaseExpiresAt").lte(nowMillis));
        List<MediaTask> claimed = new ArrayList<>();
        for (int i = 0; i < limit; i++) {
            Query query = Query.query(claimable)
                    .with(Sort.by(Sort.Direction.ASC, "nextRetryAt", "createdAt"));
            Update update = new Update()
                    .set("status", MediaTaskStatus.RUNNING.getCode())
                    .set("leaseOwner", leaseOwner)
                    .set("leaseExpiresAt", leaseExpiresAt)
                    .set("updatedAt", nowMillis);
            MediaTaskDoc doc = mongoTemplate.findAndModify(
                    query,
                    update,
                    FindAndModifyOptions.options().returnNew(true),
                    MediaTaskDoc.class);
            if (doc == null) {
                break;
            }
            claimed.add(toTaskDomain(doc));
        }
        return claimed;
    }

    @Override
    public void updateTask(MediaTask task) {
        if (task == null || task.getTaskId() == null || task.getTaskId().isBlank()) {
            return;
        }
        mongoTemplate.save(toTaskDoc(task));
    }

    private static MediaObjectDoc toObjectDoc(MediaObject obj) {
        MediaObjectDoc doc = new MediaObjectDoc();
        doc.setMediaId(obj.getMediaId());
        doc.setTenantId(obj.getTenantId() == null || obj.getTenantId().isBlank() ? "default" : obj.getTenantId());
        doc.setOwnerId(obj.getOwnerId());
        doc.setMediaType(obj.getMediaType().name());
        doc.setFileName(obj.getFileName());
        doc.setMimeType(obj.getMimeType());
        doc.setFileSize(obj.getFileSize());
        doc.setChecksum(obj.getChecksum());
        doc.setWidth(obj.getWidth());
        doc.setHeight(obj.getHeight());
        doc.setDurationMs(obj.getDurationMs());
        doc.setStorageProfile(obj.getStorageProfile());
        doc.setBucket(obj.getBucket());
        doc.setObjectKey(obj.getObjectKey());
        doc.setStatus(obj.getStatus().name());
        doc.setCreatedAt(obj.getCreatedAt());
        doc.setUpdatedAt(obj.getUpdatedAt());
        return doc;
    }

    private static MediaObject toObjectDomain(MediaObjectDoc doc) {
        MediaObject obj = new MediaObject();
        obj.setMediaId(doc.getMediaId());
        obj.setTenantId(doc.getTenantId());
        obj.setOwnerId(doc.getOwnerId());
        obj.setMediaType(MediaType.fromName(doc.getMediaType()));
        obj.setFileName(doc.getFileName());
        obj.setMimeType(doc.getMimeType());
        obj.setFileSize(doc.getFileSize());
        obj.setChecksum(doc.getChecksum());
        obj.setWidth(doc.getWidth());
        obj.setHeight(doc.getHeight());
        obj.setDurationMs(doc.getDurationMs());
        obj.setStorageProfile(doc.getStorageProfile());
        obj.setBucket(doc.getBucket());
        obj.setObjectKey(doc.getObjectKey());
        obj.setStatus(MediaObjectStatus.fromName(doc.getStatus()));
        obj.setCreatedAt(doc.getCreatedAt());
        obj.setUpdatedAt(doc.getUpdatedAt());
        return obj;
    }

    private static MediaUploadSessionDoc toSessionDoc(MediaUploadSession session) {
        MediaUploadSessionDoc doc = new MediaUploadSessionDoc();
        doc.setUploadId(session.getUploadId());
        doc.setMediaId(session.getMediaId());
        doc.setTenantId(session.getTenantId() == null || session.getTenantId().isBlank() ? "default" : session.getTenantId());
        doc.setOwnerId(session.getOwnerId());
        doc.setProviderUploadId(session.getProviderUploadId());
        doc.setUploadMode(session.getUploadMode().name());
        doc.setExpectedSize(session.getExpectedSize());
        doc.setExpectedChecksum(session.getExpectedChecksum());
        doc.setPartSize(session.getPartSize());
        doc.setStatus(session.getStatus().name());
        doc.setExpiresAt(session.getExpiresAt());
        doc.setCreatedAt(session.getCreatedAt());
        doc.setUpdatedAt(session.getUpdatedAt());
        return doc;
    }

    private static MediaUploadSession toSessionDomain(MediaUploadSessionDoc doc) {
        MediaUploadSession session = new MediaUploadSession();
        session.setUploadId(doc.getUploadId());
        session.setMediaId(doc.getMediaId());
        session.setTenantId(doc.getTenantId());
        session.setOwnerId(doc.getOwnerId());
        session.setProviderUploadId(doc.getProviderUploadId());
        session.setUploadMode(UploadMode.valueOf(doc.getUploadMode()));
        session.setExpectedSize(doc.getExpectedSize());
        session.setExpectedChecksum(doc.getExpectedChecksum());
        session.setPartSize(doc.getPartSize());
        session.setStatus(MediaUploadSessionStatus.fromName(doc.getStatus()));
        session.setExpiresAt(doc.getExpiresAt());
        session.setCreatedAt(doc.getCreatedAt());
        session.setUpdatedAt(doc.getUpdatedAt());
        return session;
    }

    private static MediaVariantDoc toVariantDoc(MediaVariant variant) {
        MediaVariantDoc doc = new MediaVariantDoc();
        doc.setVariantId(variant.getVariantId());
        doc.setMediaId(variant.getMediaId());
        doc.setTenantId(variant.getTenantId() == null || variant.getTenantId().isBlank() ? "default" : variant.getTenantId());
        doc.setVariantType(variant.getVariantType().getCode());
        doc.setStorageProfile(variant.getStorageProfile());
        doc.setBucket(variant.getBucket());
        doc.setObjectKey(variant.getObjectKey());
        doc.setMimeType(variant.getMimeType());
        doc.setFileSize(variant.getFileSize());
        doc.setWidth(variant.getWidth());
        doc.setHeight(variant.getHeight());
        doc.setStatus(variant.getStatus().getCode());
        doc.setCreatedAt(variant.getCreatedAt());
        doc.setUpdatedAt(variant.getUpdatedAt());
        return doc;
    }

    private static MediaVariant toVariantDomain(MediaVariantDoc doc) {
        MediaVariant variant = new MediaVariant();
        variant.setVariantId(doc.getVariantId());
        variant.setMediaId(doc.getMediaId());
        variant.setTenantId(doc.getTenantId());
        variant.setVariantType(MediaVariantType.fromCode(doc.getVariantType()));
        variant.setStorageProfile(doc.getStorageProfile());
        variant.setBucket(doc.getBucket());
        variant.setObjectKey(doc.getObjectKey());
        variant.setMimeType(doc.getMimeType());
        variant.setFileSize(doc.getFileSize());
        variant.setWidth(doc.getWidth());
        variant.setHeight(doc.getHeight());
        variant.setStatus(MediaVariantStatus.fromCode(doc.getStatus()));
        variant.setCreatedAt(doc.getCreatedAt());
        variant.setUpdatedAt(doc.getUpdatedAt());
        return variant;
    }

    private static MediaTaskDoc toTaskDoc(MediaTask task) {
        MediaTaskDoc doc = new MediaTaskDoc();
        doc.setTaskId(task.getTaskId());
        doc.setMediaId(task.getMediaId());
        doc.setTenantId(task.getTenantId() == null || task.getTenantId().isBlank() ? "default" : task.getTenantId());
        doc.setTaskType(task.getTaskType().getCode());
        doc.setStatus(task.getStatus().getCode());
        doc.setRetryCount(task.getRetryCount());
        doc.setMaxRetries(task.getMaxRetries());
        doc.setNextRetryAt(task.getNextRetryAt());
        doc.setLeaseOwner(task.getLeaseOwner());
        doc.setLeaseExpiresAt(task.getLeaseExpiresAt());
        doc.setLastError(task.getLastError());
        doc.setCreatedAt(task.getCreatedAt());
        doc.setUpdatedAt(task.getUpdatedAt());
        return doc;
    }

    private static MediaTask toTaskDomain(MediaTaskDoc doc) {
        MediaTask task = new MediaTask();
        task.setTaskId(doc.getTaskId());
        task.setMediaId(doc.getMediaId());
        task.setTenantId(doc.getTenantId());
        task.setTaskType(MediaTaskType.fromCode(doc.getTaskType()));
        task.setStatus(MediaTaskStatus.fromCode(doc.getStatus()));
        task.setRetryCount(doc.getRetryCount());
        task.setMaxRetries(doc.getMaxRetries());
        task.setNextRetryAt(doc.getNextRetryAt());
        task.setLeaseOwner(doc.getLeaseOwner());
        task.setLeaseExpiresAt(doc.getLeaseExpiresAt());
        task.setLastError(doc.getLastError());
        task.setCreatedAt(doc.getCreatedAt());
        task.setUpdatedAt(doc.getUpdatedAt());
        return task;
    }
}
