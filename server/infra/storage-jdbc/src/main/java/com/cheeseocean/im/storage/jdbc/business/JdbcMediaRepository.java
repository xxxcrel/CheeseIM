package com.cheeseocean.im.storage.jdbc.business;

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
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImMediaObjectRecord;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImMediaTaskRecord;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImMediaUploadSessionRecord;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImMediaVariantRecord;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.exception.DataAccessException;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_MEDIA_OBJECT;
import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_MEDIA_TASK;
import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_MEDIA_UPLOAD_SESSION;
import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_MEDIA_VARIANT;

/**
 * {@link MediaRepository} 的 jOOQ 关系型共享实现（PostgreSQL / MySQL 通用）。
 *
 * @author xxxcrel
 */
public class JdbcMediaRepository implements MediaRepository {

    private final DSLContext dsl;

    public JdbcMediaRepository(DSLContext dsl) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
    }

    @Override
    public void saveObject(MediaObject mediaObject) {
        if (mediaObject == null || JdbcSqlSupport.isBlank(mediaObject.getMediaId())) {
            return;
        }
        JooqCrudSupport.upsert(dsl, toObjectRecord(mediaObject));
    }

    @Override
    public Optional<MediaObject> findObjectById(String mediaId) {
        if (JdbcSqlSupport.isBlank(mediaId)) {
            return Optional.empty();
        }
        ImMediaObjectRecord record = dsl.selectFrom(IM_MEDIA_OBJECT)
                .where(IM_MEDIA_OBJECT.MEDIA_ID.eq(mediaId))
                .fetchOne();
        return Optional.ofNullable(record).map(JdbcMediaRepository::toObjectDomain);
    }

    @Override
    public List<MediaObject> findObjectsByIds(Collection<String> mediaIds) {
        if (mediaIds == null || mediaIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> valid = mediaIds.stream()
                .filter(id -> !JdbcSqlSupport.isBlank(id))
                .distinct()
                .toList();
        if (valid.isEmpty()) {
            return new ArrayList<>();
        }
        return new ArrayList<>(dsl.selectFrom(IM_MEDIA_OBJECT)
                .where(IM_MEDIA_OBJECT.MEDIA_ID.in(valid))
                .fetch(JdbcMediaRepository::toObjectDomain));
    }

    @Override
    public void updateObject(MediaObject mediaObject) {
        if (mediaObject == null || JdbcSqlSupport.isBlank(mediaObject.getMediaId())) {
            return;
        }
        dsl.update(IM_MEDIA_OBJECT)
                .set(IM_MEDIA_OBJECT.FILE_NAME, mediaObject.getFileName())
                .set(IM_MEDIA_OBJECT.MIME_TYPE, mediaObject.getMimeType())
                .set(IM_MEDIA_OBJECT.FILE_SIZE, mediaObject.getFileSize())
                .set(IM_MEDIA_OBJECT.CHECKSUM, mediaObject.getChecksum())
                .set(IM_MEDIA_OBJECT.WIDTH, mediaObject.getWidth())
                .set(IM_MEDIA_OBJECT.HEIGHT, mediaObject.getHeight())
                .set(IM_MEDIA_OBJECT.DURATION_MS, mediaObject.getDurationMs())
                .set(IM_MEDIA_OBJECT.STATUS, mediaObject.getStatus().name())
                .set(IM_MEDIA_OBJECT.UPDATED_AT, mediaObject.getUpdatedAt())
                .where(IM_MEDIA_OBJECT.MEDIA_ID.eq(mediaObject.getMediaId()))
                .execute();
    }

    @Override
    public List<MediaObject> findObjectsByStatusesUpdatedBefore(
            Collection<MediaObjectStatus> statuses,
            long updatedBeforeMs,
            int limit) {
        if (statuses == null || statuses.isEmpty() || limit <= 0) {
            return new ArrayList<>();
        }
        List<String> statusNames = statuses.stream().map(Enum::name).toList();
        return new ArrayList<>(dsl.selectFrom(IM_MEDIA_OBJECT)
                .where(IM_MEDIA_OBJECT.STATUS.in(statusNames))
                .and(IM_MEDIA_OBJECT.UPDATED_AT.lt(updatedBeforeMs))
                .orderBy(IM_MEDIA_OBJECT.UPDATED_AT.asc())
                .limit(limit)
                .fetch(JdbcMediaRepository::toObjectDomain));
    }

    @Override
    public void saveUploadSession(MediaUploadSession session) {
        if (session == null || JdbcSqlSupport.isBlank(session.getUploadId())) {
            return;
        }
        JooqCrudSupport.upsert(dsl, toSessionRecord(session));
    }

    @Override
    public Optional<MediaUploadSession> findUploadSessionById(String uploadId) {
        if (JdbcSqlSupport.isBlank(uploadId)) {
            return Optional.empty();
        }
        ImMediaUploadSessionRecord record = dsl.selectFrom(IM_MEDIA_UPLOAD_SESSION)
                .where(IM_MEDIA_UPLOAD_SESSION.UPLOAD_ID.eq(uploadId))
                .fetchOne();
        return Optional.ofNullable(record).map(JdbcMediaRepository::toSessionDomain);
    }

    @Override
    public Optional<MediaUploadSession> findUploadSessionByMediaId(String mediaId) {
        if (JdbcSqlSupport.isBlank(mediaId)) {
            return Optional.empty();
        }
        ImMediaUploadSessionRecord record = dsl.selectFrom(IM_MEDIA_UPLOAD_SESSION)
                .where(IM_MEDIA_UPLOAD_SESSION.MEDIA_ID.eq(mediaId))
                .fetchOne();
        return Optional.ofNullable(record).map(JdbcMediaRepository::toSessionDomain);
    }

    @Override
    public void updateUploadSession(MediaUploadSession session) {
        if (session == null || JdbcSqlSupport.isBlank(session.getUploadId())) {
            return;
        }
        dsl.update(IM_MEDIA_UPLOAD_SESSION)
                .set(IM_MEDIA_UPLOAD_SESSION.PROVIDER_UPLOAD_ID, session.getProviderUploadId())
                .set(IM_MEDIA_UPLOAD_SESSION.STATUS, session.getStatus().name())
                .set(IM_MEDIA_UPLOAD_SESSION.UPDATED_AT, session.getUpdatedAt())
                .where(IM_MEDIA_UPLOAD_SESSION.UPLOAD_ID.eq(session.getUploadId()))
                .execute();
    }

    @Override
    public List<MediaUploadSession> findExpiredOpenSessions(long nowMillis, int limit) {
        if (limit <= 0) {
            return new ArrayList<>();
        }
        return new ArrayList<>(dsl.selectFrom(IM_MEDIA_UPLOAD_SESSION)
                .where(IM_MEDIA_UPLOAD_SESSION.STATUS.eq(MediaUploadSessionStatus.OPEN.name()))
                .and(IM_MEDIA_UPLOAD_SESSION.EXPIRES_AT.lt(nowMillis))
                .orderBy(IM_MEDIA_UPLOAD_SESSION.EXPIRES_AT.asc())
                .limit(limit)
                .fetch(JdbcMediaRepository::toSessionDomain));
    }

    @Override
    public void saveVariant(MediaVariant variant) {
        if (variant == null || JdbcSqlSupport.isBlank(variant.getVariantId())) {
            return;
        }
        JooqCrudSupport.upsert(dsl, toVariantRecord(variant));
    }

    @Override
    public Optional<MediaVariant> findVariant(String mediaId, MediaVariantType variantType) {
        if (JdbcSqlSupport.isBlank(mediaId) || variantType == null) {
            return Optional.empty();
        }
        ImMediaVariantRecord record = dsl.selectFrom(IM_MEDIA_VARIANT)
                .where(IM_MEDIA_VARIANT.MEDIA_ID.eq(mediaId))
                .and(IM_MEDIA_VARIANT.VARIANT_TYPE.eq(variantType.getCode()))
                .fetchOne();
        return Optional.ofNullable(record).map(JdbcMediaRepository::toVariantDomain);
    }

    @Override
    public List<MediaVariant> findVariantsByMediaIds(Collection<String> mediaIds) {
        if (mediaIds == null || mediaIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> valid = mediaIds.stream()
                .filter(id -> !JdbcSqlSupport.isBlank(id))
                .distinct()
                .toList();
        if (valid.isEmpty()) {
            return new ArrayList<>();
        }
        return new ArrayList<>(dsl.selectFrom(IM_MEDIA_VARIANT)
                .where(IM_MEDIA_VARIANT.MEDIA_ID.in(valid))
                .orderBy(IM_MEDIA_VARIANT.CREATED_AT.asc())
                .fetch(JdbcMediaRepository::toVariantDomain));
    }

    @Override
    public void updateVariant(MediaVariant variant) {
        if (variant == null || JdbcSqlSupport.isBlank(variant.getVariantId())) {
            return;
        }
        dsl.update(IM_MEDIA_VARIANT)
                .set(IM_MEDIA_VARIANT.MIME_TYPE, variant.getMimeType())
                .set(IM_MEDIA_VARIANT.FILE_SIZE, variant.getFileSize())
                .set(IM_MEDIA_VARIANT.WIDTH, variant.getWidth())
                .set(IM_MEDIA_VARIANT.HEIGHT, variant.getHeight())
                .set(IM_MEDIA_VARIANT.STATUS, variant.getStatus().getCode())
                .set(IM_MEDIA_VARIANT.UPDATED_AT, variant.getUpdatedAt())
                .where(IM_MEDIA_VARIANT.VARIANT_ID.eq(variant.getVariantId()))
                .execute();
    }

    @Override
    public boolean saveTaskIfAbsent(MediaTask task) {
        if (task == null || JdbcSqlSupport.isBlank(task.getTaskId())
                || JdbcSqlSupport.isBlank(task.getMediaId()) || task.getTaskType() == null) {
            return false;
        }
        if (findTaskByMediaIdAndType(task.getMediaId(), task.getTaskType()).isPresent()) {
            return false;
        }
        try {
            ImMediaTaskRecord rec = toTaskRecord(task);
            dsl.insertInto(IM_MEDIA_TASK)
                    .set(rec)
                    .execute();
            return true;
        } catch (DataAccessException ex) {
            if (findTaskByMediaIdAndType(task.getMediaId(), task.getTaskType()).isPresent()) {
                return false;
            }
            throw ex;
        }
    }

    @Override
    public Optional<MediaTask> findTaskByMediaIdAndType(String mediaId, MediaTaskType taskType) {
        if (JdbcSqlSupport.isBlank(mediaId) || taskType == null) {
            return Optional.empty();
        }
        ImMediaTaskRecord record = dsl.selectFrom(IM_MEDIA_TASK)
                .where(IM_MEDIA_TASK.MEDIA_ID.eq(mediaId))
                .and(IM_MEDIA_TASK.TASK_TYPE.eq(taskType.getCode()))
                .fetchOne();
        return Optional.ofNullable(record).map(JdbcMediaRepository::toTaskDomain);
    }

    @Override
    public List<MediaTask> claimDueTasks(long nowMillis, String leaseOwner, long leaseExpiresAt, int limit) {
        if (limit <= 0 || JdbcSqlSupport.isBlank(leaseOwner)) {
            return new ArrayList<>();
        }
        Condition claimableCondition = IM_MEDIA_TASK.STATUS.in(
                        MediaTaskStatus.PENDING.getCode(),
                        MediaTaskStatus.FAILED.getCode())
                .and(IM_MEDIA_TASK.NEXT_RETRY_AT.le(nowMillis))
                .or(IM_MEDIA_TASK.STATUS.eq(MediaTaskStatus.RUNNING.getCode())
                        .and(IM_MEDIA_TASK.LEASE_EXPIRES_AT.le(nowMillis)));

        List<ImMediaTaskRecord> candidates = dsl.selectFrom(IM_MEDIA_TASK)
                .where(claimableCondition)
                .orderBy(IM_MEDIA_TASK.NEXT_RETRY_AT.asc(), IM_MEDIA_TASK.CREATED_AT.asc())
                .limit(limit)
                .fetch();

        List<MediaTask> claimed = new ArrayList<>(candidates.size());
        for (ImMediaTaskRecord candidate : candidates) {
            int updated = dsl.update(IM_MEDIA_TASK)
                    .set(IM_MEDIA_TASK.STATUS, MediaTaskStatus.RUNNING.getCode())
                    .set(IM_MEDIA_TASK.LEASE_OWNER, leaseOwner)
                    .set(IM_MEDIA_TASK.LEASE_EXPIRES_AT, leaseExpiresAt)
                    .set(IM_MEDIA_TASK.UPDATED_AT, nowMillis)
                    .where(IM_MEDIA_TASK.TASK_ID.eq(candidate.getTaskId()))
                    .and(claimableCondition)
                    .execute();
            if (updated == 1) {
                MediaTask task = toTaskDomain(candidate);
                task.setStatus(MediaTaskStatus.RUNNING);
                task.setLeaseOwner(leaseOwner);
                task.setLeaseExpiresAt(leaseExpiresAt);
                task.setUpdatedAt(nowMillis);
                claimed.add(task);
            }
        }
        return claimed;
    }

    @Override
    public void updateTask(MediaTask task) {
        if (task == null || JdbcSqlSupport.isBlank(task.getTaskId())) {
            return;
        }
        dsl.update(IM_MEDIA_TASK)
                .set(IM_MEDIA_TASK.STATUS, task.getStatus().getCode())
                .set(IM_MEDIA_TASK.RETRY_COUNT, task.getRetryCount())
                .set(IM_MEDIA_TASK.MAX_RETRIES, task.getMaxRetries())
                .set(IM_MEDIA_TASK.NEXT_RETRY_AT, task.getNextRetryAt())
                .set(IM_MEDIA_TASK.LEASE_OWNER, task.getLeaseOwner())
                .set(IM_MEDIA_TASK.LEASE_EXPIRES_AT, task.getLeaseExpiresAt())
                .set(IM_MEDIA_TASK.LAST_ERROR, task.getLastError())
                .set(IM_MEDIA_TASK.UPDATED_AT, task.getUpdatedAt())
                .where(IM_MEDIA_TASK.TASK_ID.eq(task.getTaskId()))
                .execute();
    }

    private static ImMediaObjectRecord toObjectRecord(MediaObject obj) {
        ImMediaObjectRecord rec = new ImMediaObjectRecord();
        rec.setMediaId(obj.getMediaId());
        rec.setTenantId(JdbcSqlSupport.isBlank(obj.getTenantId()) ? "default" : obj.getTenantId());
        rec.setOwnerId(obj.getOwnerId());
        rec.setMediaType(obj.getMediaType().name());
        rec.setFileName(obj.getFileName());
        rec.setMimeType(obj.getMimeType());
        rec.setFileSize(obj.getFileSize());
        rec.setChecksum(obj.getChecksum());
        rec.setWidth(obj.getWidth());
        rec.setHeight(obj.getHeight());
        rec.setDurationMs(obj.getDurationMs());
        rec.setStorageProfile(obj.getStorageProfile());
        rec.setBucket(obj.getBucket());
        rec.setObjectKey(obj.getObjectKey());
        rec.setStatus(obj.getStatus().name());
        rec.setCreatedAt(obj.getCreatedAt());
        rec.setUpdatedAt(obj.getUpdatedAt());
        return rec;
    }

    private static MediaObject toObjectDomain(ImMediaObjectRecord rec) {
        MediaObject obj = new MediaObject();
        obj.setMediaId(rec.getMediaId());
        obj.setTenantId(rec.getTenantId());
        obj.setOwnerId(rec.getOwnerId());
        obj.setMediaType(MediaType.fromName(rec.getMediaType()));
        obj.setFileName(rec.getFileName());
        obj.setMimeType(rec.getMimeType());
        obj.setFileSize(rec.getFileSize() == null ? 0L : rec.getFileSize());
        obj.setChecksum(rec.getChecksum());
        obj.setWidth(rec.getWidth());
        obj.setHeight(rec.getHeight());
        obj.setDurationMs(rec.getDurationMs());
        obj.setStorageProfile(rec.getStorageProfile());
        obj.setBucket(rec.getBucket());
        obj.setObjectKey(rec.getObjectKey());
        obj.setStatus(MediaObjectStatus.fromName(rec.getStatus()));
        obj.setCreatedAt(rec.getCreatedAt() == null ? 0L : rec.getCreatedAt());
        obj.setUpdatedAt(rec.getUpdatedAt() == null ? 0L : rec.getUpdatedAt());
        return obj;
    }

    private static ImMediaUploadSessionRecord toSessionRecord(MediaUploadSession session) {
        ImMediaUploadSessionRecord rec = new ImMediaUploadSessionRecord();
        rec.setUploadId(session.getUploadId());
        rec.setMediaId(session.getMediaId());
        rec.setTenantId(JdbcSqlSupport.isBlank(session.getTenantId()) ? "default" : session.getTenantId());
        rec.setOwnerId(session.getOwnerId());
        rec.setProviderUploadId(session.getProviderUploadId());
        rec.setUploadMode(session.getUploadMode().name());
        rec.setExpectedSize(session.getExpectedSize());
        rec.setExpectedChecksum(session.getExpectedChecksum());
        rec.setPartSize(session.getPartSize());
        rec.setStatus(session.getStatus().name());
        rec.setExpiresAt(session.getExpiresAt());
        rec.setCreatedAt(session.getCreatedAt());
        rec.setUpdatedAt(session.getUpdatedAt());
        return rec;
    }

    private static MediaUploadSession toSessionDomain(ImMediaUploadSessionRecord rec) {
        MediaUploadSession session = new MediaUploadSession();
        session.setUploadId(rec.getUploadId());
        session.setMediaId(rec.getMediaId());
        session.setTenantId(rec.getTenantId());
        session.setOwnerId(rec.getOwnerId());
        session.setProviderUploadId(rec.getProviderUploadId());
        session.setUploadMode(UploadMode.valueOf(rec.getUploadMode()));
        session.setExpectedSize(rec.getExpectedSize() == null ? 0L : rec.getExpectedSize());
        session.setExpectedChecksum(rec.getExpectedChecksum());
        session.setPartSize(rec.getPartSize() == null ? 0L : rec.getPartSize());
        session.setStatus(MediaUploadSessionStatus.fromName(rec.getStatus()));
        session.setExpiresAt(rec.getExpiresAt() == null ? 0L : rec.getExpiresAt());
        session.setCreatedAt(rec.getCreatedAt() == null ? 0L : rec.getCreatedAt());
        session.setUpdatedAt(rec.getUpdatedAt() == null ? 0L : rec.getUpdatedAt());
        return session;
    }

    private static ImMediaVariantRecord toVariantRecord(MediaVariant variant) {
        ImMediaVariantRecord rec = new ImMediaVariantRecord();
        rec.setVariantId(variant.getVariantId());
        rec.setMediaId(variant.getMediaId());
        rec.setTenantId(JdbcSqlSupport.isBlank(variant.getTenantId()) ? "default" : variant.getTenantId());
        rec.setVariantType(variant.getVariantType().getCode());
        rec.setStorageProfile(variant.getStorageProfile());
        rec.setBucket(variant.getBucket());
        rec.setObjectKey(variant.getObjectKey());
        rec.setMimeType(variant.getMimeType());
        rec.setFileSize(variant.getFileSize());
        rec.setWidth(variant.getWidth());
        rec.setHeight(variant.getHeight());
        rec.setStatus(variant.getStatus().getCode());
        rec.setCreatedAt(variant.getCreatedAt());
        rec.setUpdatedAt(variant.getUpdatedAt());
        return rec;
    }

    private static MediaVariant toVariantDomain(ImMediaVariantRecord rec) {
        MediaVariant variant = new MediaVariant();
        variant.setVariantId(rec.getVariantId());
        variant.setMediaId(rec.getMediaId());
        variant.setTenantId(rec.getTenantId());
        variant.setVariantType(MediaVariantType.fromCode(rec.getVariantType()));
        variant.setStorageProfile(rec.getStorageProfile());
        variant.setBucket(rec.getBucket());
        variant.setObjectKey(rec.getObjectKey());
        variant.setMimeType(rec.getMimeType());
        variant.setFileSize(rec.getFileSize() == null ? 0L : rec.getFileSize());
        variant.setWidth(rec.getWidth());
        variant.setHeight(rec.getHeight());
        variant.setStatus(MediaVariantStatus.fromCode(rec.getStatus()));
        variant.setCreatedAt(rec.getCreatedAt() == null ? 0L : rec.getCreatedAt());
        variant.setUpdatedAt(rec.getUpdatedAt() == null ? 0L : rec.getUpdatedAt());
        return variant;
    }

    private static ImMediaTaskRecord toTaskRecord(MediaTask task) {
        ImMediaTaskRecord rec = new ImMediaTaskRecord();
        rec.setTaskId(task.getTaskId());
        rec.setMediaId(task.getMediaId());
        rec.setTenantId(JdbcSqlSupport.isBlank(task.getTenantId()) ? "default" : task.getTenantId());
        rec.setTaskType(task.getTaskType().getCode());
        rec.setStatus(task.getStatus().getCode());
        rec.setRetryCount(task.getRetryCount());
        rec.setMaxRetries(task.getMaxRetries());
        rec.setNextRetryAt(task.getNextRetryAt());
        rec.setLeaseOwner(task.getLeaseOwner());
        rec.setLeaseExpiresAt(task.getLeaseExpiresAt());
        rec.setLastError(task.getLastError());
        rec.setCreatedAt(task.getCreatedAt());
        rec.setUpdatedAt(task.getUpdatedAt());
        return rec;
    }

    private static MediaTask toTaskDomain(ImMediaTaskRecord rec) {
        MediaTask task = new MediaTask();
        task.setTaskId(rec.getTaskId());
        task.setMediaId(rec.getMediaId());
        task.setTenantId(rec.getTenantId());
        task.setTaskType(MediaTaskType.fromCode(rec.getTaskType()));
        task.setStatus(MediaTaskStatus.fromCode(rec.getStatus()));
        task.setRetryCount(rec.getRetryCount() == null ? 0 : rec.getRetryCount());
        task.setMaxRetries(rec.getMaxRetries() == null ? 5 : rec.getMaxRetries());
        task.setNextRetryAt(rec.getNextRetryAt() == null ? 0L : rec.getNextRetryAt());
        task.setLeaseOwner(rec.getLeaseOwner());
        task.setLeaseExpiresAt(rec.getLeaseExpiresAt() == null ? 0L : rec.getLeaseExpiresAt());
        task.setLastError(rec.getLastError());
        task.setCreatedAt(rec.getCreatedAt() == null ? 0L : rec.getCreatedAt());
        task.setUpdatedAt(rec.getUpdatedAt() == null ? 0L : rec.getUpdatedAt());
        return task;
    }
}
