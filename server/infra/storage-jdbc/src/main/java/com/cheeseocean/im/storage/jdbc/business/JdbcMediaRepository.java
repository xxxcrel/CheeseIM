package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.media.MediaObjectStatus;
import com.cheeseocean.im.common.api.media.MediaType;
import com.cheeseocean.im.common.api.media.MediaUploadSessionStatus;
import com.cheeseocean.im.common.core.business.model.MediaObject;
import com.cheeseocean.im.common.core.business.model.MediaUploadSession;
import com.cheeseocean.im.common.core.business.repository.MediaRepository;
import com.cheeseocean.im.common.core.objectstorage.UploadMode;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImMediaObjectRecord;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImMediaUploadSessionRecord;
import org.jooq.DSLContext;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_MEDIA_OBJECT;
import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_MEDIA_UPLOAD_SESSION;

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
}
