package com.cheeseocean.im.apiserver.controller;

import com.cheeseocean.im.apiserver.facade.MediaFacade;
import com.cheeseocean.im.apiserver.model.request.BatchMediaDownloadRequest;
import com.cheeseocean.im.apiserver.model.request.CompleteMediaUploadRequest;
import com.cheeseocean.im.apiserver.model.request.CreateMediaUploadRequest;
import com.cheeseocean.im.apiserver.model.request.MediaUploadPartGrantsRequest;
import com.cheeseocean.im.apiserver.model.response.MediaCompleteUploadResponse;
import com.cheeseocean.im.apiserver.model.response.MediaDownloadGrantResponse;
import com.cheeseocean.im.apiserver.model.response.MediaObjectResponse;
import com.cheeseocean.im.apiserver.model.response.MediaUploadPartGrantResponse;
import com.cheeseocean.im.apiserver.model.response.MediaUploadPlanResponse;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 媒体上传/下载授权与元数据控制面 HTTP 控制器，默认受 IM Token 鉴权、限流与幂等拦截器保护。
 *
 * @author xxxcrel
 */
@RestController
@RequestMapping("/api/im/media")
public class MediaController {

    private final MediaFacade mediaFacade;

    public MediaController(MediaFacade mediaFacade) {
        this.mediaFacade = mediaFacade;
    }

    @PostMapping("/uploads")
    public MediaUploadPlanResponse createUpload(
            SessionPrincipal session,
            @Valid @RequestBody CreateMediaUploadRequest request) {
        return mediaFacade.createUpload(session, request);
    }

    @PostMapping("/uploads/{uploadId}/parts")
    public List<MediaUploadPartGrantResponse> createUploadPartGrants(
            SessionPrincipal session,
            @PathVariable("uploadId") String uploadId,
            @Valid @RequestBody MediaUploadPartGrantsRequest request) {
        return mediaFacade.createUploadPartGrants(session, uploadId, request);
    }

    @PostMapping("/uploads/{uploadId}/complete")
    public MediaCompleteUploadResponse completeUpload(
            SessionPrincipal session,
            @PathVariable("uploadId") String uploadId,
            @RequestBody(required = false) CompleteMediaUploadRequest request) {
        return mediaFacade.completeUpload(session, uploadId, request);
    }

    @DeleteMapping("/uploads/{uploadId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void abortUpload(
            SessionPrincipal session,
            @PathVariable("uploadId") String uploadId) {
        mediaFacade.abortUpload(session, uploadId);
    }

    @GetMapping("/{mediaId}")
    public MediaObjectResponse getMediaObject(
            SessionPrincipal session,
            @PathVariable("mediaId") String mediaId) {
        return mediaFacade.getMediaObject(session, mediaId);
    }

    @GetMapping("/{mediaId}/download")
    public MediaDownloadGrantResponse createDownloadGrant(
            SessionPrincipal session,
            @PathVariable("mediaId") String mediaId,
            @RequestParam(value = "variant", required = false) String variant) {
        return mediaFacade.createDownloadGrant(session, mediaId, variant);
    }

    @PostMapping("/download-urls")
    public List<MediaDownloadGrantResponse> createDownloadGrants(
            SessionPrincipal session,
            @Valid @RequestBody BatchMediaDownloadRequest request) {
        return mediaFacade.createDownloadGrants(session, request);
    }

    @DeleteMapping("/{mediaId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteMedia(
            SessionPrincipal session,
            @PathVariable("mediaId") String mediaId) {
        mediaFacade.deleteMedia(session, mediaId);
    }
}
