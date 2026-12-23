package com.cheeseocean.im.postdesk.facade;

import com.cheeseocean.im.postdesk.model.request.BatchMediaDownloadRequest;
import com.cheeseocean.im.postdesk.model.request.CompleteMediaUploadRequest;
import com.cheeseocean.im.postdesk.model.request.CreateMediaUploadRequest;
import com.cheeseocean.im.postdesk.model.request.MediaUploadPartGrantsRequest;
import com.cheeseocean.im.postdesk.model.response.MediaCompleteUploadResponse;
import com.cheeseocean.im.postdesk.model.response.MediaDownloadGrantResponse;
import com.cheeseocean.im.postdesk.model.response.MediaObjectResponse;
import com.cheeseocean.im.postdesk.model.response.MediaUploadPartGrantResponse;
import com.cheeseocean.im.postdesk.model.response.MediaUploadPlanResponse;
import com.cheeseocean.im.postdesk.model.response.MediaVariantResponse;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.media.MediaCompleteUploadResult;
import com.cheeseocean.im.common.api.media.MediaCompletedPartInput;
import com.cheeseocean.im.common.api.media.MediaCreateUploadCommand;
import com.cheeseocean.im.common.api.media.MediaDownloadGrantResult;
import com.cheeseocean.im.common.api.media.MediaObjectInfo;
import com.cheeseocean.im.common.api.media.MediaService;
import com.cheeseocean.im.common.api.media.MediaType;
import com.cheeseocean.im.common.api.media.MediaUploadPartGrant;
import com.cheeseocean.im.common.api.media.MediaUploadPlanResult;
import com.cheeseocean.im.common.api.media.MediaVariantInfo;
import com.cheeseocean.im.common.api.media.MediaVariantType;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.core.i18n.ErrorMessageResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;

/**
 * 媒体控制面 HTTP Facade，负责身份上下文透传与 HTTP DTO / RPC 契约转换。
 *
 * @author xxxcrel
 */
@Component
@RequiredArgsConstructor
public class MediaFacade {

    private final MediaService mediaService;

    public MediaUploadPlanResponse createUpload(SessionPrincipal session, CreateMediaUploadRequest request) {
        MediaType mediaType;
        try {
            mediaType = MediaType.fromName(request.getMediaType());
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        MediaCreateUploadCommand command = new MediaCreateUploadCommand();
        command.setTenantId(session.getTenantId());
        command.setOwnerId(session.getUserId());
        command.setMediaType(mediaType);
        command.setFileName(request.getFileName());
        command.setMimeType(request.getMimeType());
        command.setFileSize(request.getFileSize());
        command.setChecksum(request.getChecksum());
        command.setWidth(request.getWidth());
        command.setHeight(request.getHeight());
        command.setDurationMs(request.getDurationMs());

        MediaUploadPlanResult result = mediaService.createUpload(command);
        MediaUploadPlanResponse response = new MediaUploadPlanResponse();
        response.setMediaId(result.getMediaId());
        response.setUploadId(result.getUploadId());
        response.setUploadMode(result.getUploadMode());
        response.setUploadUrl(result.getUploadUrl());
        response.setHttpMethod(result.getHttpMethod());
        response.setHeaders(result.getHeaders());
        response.setPartSize(result.getPartSize());
        response.setTotalParts(result.getTotalParts());
        response.setExpiresAtMs(result.getExpiresAtMs());
        return response;
    }

    public List<MediaUploadPartGrantResponse> createUploadPartGrants(
            SessionPrincipal session,
            String uploadId,
            MediaUploadPartGrantsRequest request) {
        List<MediaUploadPartGrant> grants = mediaService.createUploadPartGrants(
                session.getTenantId(), session.getUserId(), uploadId, request.getPartNumbers());
        return grants.stream().map(MediaFacade::toPartGrantResponse).toList();
    }

    public MediaCompleteUploadResponse completeUpload(
            SessionPrincipal session,
            String uploadId,
            CompleteMediaUploadRequest request) {
        List<MediaCompletedPartInput> parts = (request == null || request.getParts() == null)
                ? Collections.emptyList()
                : request.getParts().stream().map(item -> {
                    MediaCompletedPartInput input = new MediaCompletedPartInput();
                    input.setPartNumber(item.getPartNumber());
                    input.setEtag(item.getEtag());
                    return input;
                }).toList();

        MediaCompleteUploadResult result = mediaService.completeUpload(
                session.getTenantId(), session.getUserId(), uploadId, parts);
        MediaCompleteUploadResponse response = new MediaCompleteUploadResponse();
        response.setMedia(toMediaResponse(result.getMedia()));
        response.setAttachmentToken(result.getAttachmentToken());
        response.setAttachmentTokenExpiresAtMs(result.getAttachmentTokenExpiresAtMs());
        return response;
    }

    public void abortUpload(SessionPrincipal session, String uploadId) {
        mediaService.abortUpload(session.getTenantId(), session.getUserId(), uploadId);
    }

    public MediaObjectResponse getMediaObject(SessionPrincipal session, String mediaId) {
        MediaObjectInfo info = mediaService.getMediaObject(session.getTenantId(), session.getUserId(), mediaId);
        return toMediaResponse(info);
    }

    public MediaDownloadGrantResponse createDownloadGrant(SessionPrincipal session, String mediaId) {
        return createDownloadGrant(session, mediaId, null);
    }

    public MediaDownloadGrantResponse createDownloadGrant(SessionPrincipal session, String mediaId, String variant) {
        MediaVariantType variantType = parseVariantType(variant);
        MediaDownloadGrantResult grant = variantType == MediaVariantType.ORIGINAL
                ? mediaService.createDownloadGrant(session.getTenantId(), session.getUserId(), mediaId)
                : mediaService.createDownloadGrant(session.getTenantId(), session.getUserId(), mediaId, variantType);
        return toDownloadGrantResponse(grant);
    }

    public List<MediaDownloadGrantResponse> createDownloadGrants(
            SessionPrincipal session,
            BatchMediaDownloadRequest request) {
        MediaVariantType variantType = parseVariantType(request.getVariant());
        List<MediaDownloadGrantResult> grants = variantType == MediaVariantType.ORIGINAL
                ? mediaService.createDownloadGrants(session.getTenantId(), session.getUserId(), request.getMediaIds())
                : mediaService.createDownloadGrants(
                        session.getTenantId(), session.getUserId(), request.getMediaIds(), variantType);
        return grants.stream().map(MediaFacade::toDownloadGrantResponse).toList();
    }

    public void deleteMedia(SessionPrincipal session, String mediaId) {
        mediaService.deleteMedia(session.getTenantId(), session.getUserId(), mediaId);
    }

    private static MediaUploadPartGrantResponse toPartGrantResponse(MediaUploadPartGrant grant) {
        MediaUploadPartGrantResponse response = new MediaUploadPartGrantResponse();
        response.setPartNumber(grant.getPartNumber());
        response.setUploadUrl(grant.getUploadUrl());
        response.setHttpMethod(grant.getHttpMethod());
        response.setHeaders(grant.getHeaders());
        response.setExpiresAtMs(grant.getExpiresAtMs());
        return response;
    }

    private static MediaObjectResponse toMediaResponse(MediaObjectInfo info) {
        if (info == null) {
            return null;
        }
        MediaObjectResponse response = new MediaObjectResponse();
        response.setMediaId(info.getMediaId());
        response.setOwnerId(info.getOwnerId());
        response.setMediaType(info.getMediaType() == null ? null : info.getMediaType().name());
        response.setFileName(info.getFileName());
        response.setMimeType(info.getMimeType());
        response.setFileSize(info.getFileSize());
        response.setChecksum(info.getChecksum());
        response.setWidth(info.getWidth());
        response.setHeight(info.getHeight());
        response.setDurationMs(info.getDurationMs());
        response.setStatus(info.getStatus() == null ? null : info.getStatus().name());
        response.setCreatedAt(info.getCreatedAt());
        response.setUpdatedAt(info.getUpdatedAt());
        if (info.getVariants() != null) {
            response.setVariants(info.getVariants().stream().map(MediaFacade::toVariantResponse).toList());
        } else {
            response.setVariants(Collections.emptyList());
        }
        return response;
    }

    private static MediaVariantResponse toVariantResponse(MediaVariantInfo variant) {
        MediaVariantResponse response = new MediaVariantResponse();
        response.setVariantId(variant.getVariantId());
        response.setVariantType(variant.getVariantType() == null ? null : variant.getVariantType().getCode());
        response.setMimeType(variant.getMimeType());
        response.setFileSize(variant.getFileSize());
        response.setWidth(variant.getWidth());
        response.setHeight(variant.getHeight());
        response.setStatus(variant.getStatus() == null ? null : variant.getStatus().getCode());
        return response;
    }

    private static MediaVariantType parseVariantType(String variant) {
        if (variant == null || variant.isBlank()) {
            return MediaVariantType.ORIGINAL;
        }
        try {
            return MediaVariantType.fromCode(variant);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
    }

    private static MediaDownloadGrantResponse toDownloadGrantResponse(MediaDownloadGrantResult grant) {
        MediaDownloadGrantResponse response = new MediaDownloadGrantResponse();
        response.setMediaId(grant.getMediaId());
        response.setAllowed(grant.isAllowed());
        if (!grant.isAllowed()) {
            int safeCode = grant.getErrorCode() != null && grant.getErrorCode() > 0
                    ? grant.getErrorCode()
                    : ErrorCode.INTERNAL_ERROR.getCode();
            response.setErrorCode(safeCode);
            response.setErrorMessage(ErrorMessageResolver.defaultResolver().resolve(safeCode));
            response.setDownloadUrl(null);
            response.setHeaders(Collections.emptyMap());
            response.setExpiresAtMs(0L);
            return response;
        }
        response.setErrorCode(null);
        response.setErrorMessage(null);
        response.setDownloadUrl(grant.getDownloadUrl());
        response.setHeaders(grant.getHeaders());
        response.setExpiresAtMs(grant.getExpiresAtMs());
        return response;
    }
}
