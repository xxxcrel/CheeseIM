package com.cheeseocean.im.postdesk.controller;

import com.cheeseocean.im.postdesk.facade.MediaFacade;
import com.cheeseocean.im.postdesk.model.request.BatchMediaDownloadRequest;
import com.cheeseocean.im.postdesk.model.request.CreateMediaUploadRequest;
import com.cheeseocean.im.postdesk.model.response.MediaDownloadGrantResponse;
import com.cheeseocean.im.postdesk.model.response.MediaUploadPlanResponse;
import com.cheeseocean.im.common.api.media.MediaCreateUploadCommand;
import com.cheeseocean.im.common.api.media.MediaDownloadGrantResult;
import com.cheeseocean.im.common.api.media.MediaService;
import com.cheeseocean.im.common.api.media.MediaType;
import com.cheeseocean.im.common.api.media.MediaUploadPlanResult;
import com.cheeseocean.im.common.api.media.MediaVariantType;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MediaControllerTest {

    @Test
    void shouldPassPrincipalIdentityAndDelegateCreateUploadAndBatchDownload() {
        MediaService mediaService = mock(MediaService.class);
        MediaController controller = new MediaController(new MediaFacade(mediaService));

        SessionPrincipal session = new SessionPrincipal();
        session.setTenantId("tenant-1");
        session.setUserId("alice");

        MediaUploadPlanResult rpcPlan = new MediaUploadPlanResult();
        rpcPlan.setMediaId("med_1");
        rpcPlan.setUploadId("upl_1");
        rpcPlan.setUploadMode("PUT");
        rpcPlan.setUploadUrl("https://upload.example/put");
        rpcPlan.setHttpMethod("PUT");
        rpcPlan.setHeaders(Map.of("Content-Type", "image/png"));
        rpcPlan.setExpiresAtMs(999999L);
        when(mediaService.createUpload(any())).thenReturn(rpcPlan);

        CreateMediaUploadRequest req = new CreateMediaUploadRequest();
        req.setMediaType("image");
        req.setFileName("pic.png");
        req.setMimeType("image/png");
        req.setFileSize(2048L);

        MediaUploadPlanResponse planResp = controller.createUpload(session, req);
        assertThat(planResp.getMediaId()).isEqualTo("med_1");
        assertThat(planResp.getUploadUrl()).isEqualTo("https://upload.example/put");

        ArgumentCaptor<MediaCreateUploadCommand> captor = ArgumentCaptor.forClass(MediaCreateUploadCommand.class);
        verify(mediaService).createUpload(captor.capture());
        assertThat(captor.getValue().getTenantId()).isEqualTo("tenant-1");
        assertThat(captor.getValue().getOwnerId()).isEqualTo("alice");
        assertThat(captor.getValue().getMediaType()).isEqualTo(MediaType.IMAGE);

        MediaDownloadGrantResult grant = new MediaDownloadGrantResult();
        grant.setMediaId("med_1");
        grant.setAllowed(true);
        grant.setDownloadUrl("https://cdn.example/get");
        grant.setExpiresAtMs(888888L);
        when(mediaService.createDownloadGrants(eq("tenant-1"), eq("alice"), eq(List.of("med_1"))))
                .thenReturn(List.of(grant));

        BatchMediaDownloadRequest batchReq = new BatchMediaDownloadRequest();
        batchReq.setMediaIds(List.of("med_1"));
        List<MediaDownloadGrantResponse> batchResp = controller.createDownloadGrants(session, batchReq);
        assertThat(batchResp).hasSize(1);
        assertThat(batchResp.get(0).isAllowed()).isTrue();
        assertThat(batchResp.get(0).getDownloadUrl()).isEqualTo("https://cdn.example/get");

        MediaDownloadGrantResult thumbGrant = new MediaDownloadGrantResult();
        thumbGrant.setMediaId("med_1");
        thumbGrant.setAllowed(true);
        thumbGrant.setDownloadUrl("https://cdn.example/get-thumb");
        thumbGrant.setExpiresAtMs(888888L);
        when(mediaService.createDownloadGrant(eq("tenant-1"), eq("alice"), eq("med_1"), eq(MediaVariantType.THUMBNAIL)))
                .thenReturn(thumbGrant);

        MediaDownloadGrantResponse thumbResp = controller.createDownloadGrant(session, "med_1", "thumbnail");
        assertThat(thumbResp.getDownloadUrl()).isEqualTo("https://cdn.example/get-thumb");

        MediaDownloadGrantResult allowedItem = MediaDownloadGrantResult.allowed(
                "med_ok", "https://cdn.example/ok", Map.of(), 777777L);
        MediaDownloadGrantResult deniedItem = MediaDownloadGrantResult.rejected(
                "med_err", com.cheeseocean.im.common.api.enums.ErrorCode.MEDIA_STORAGE_ERROR);
        when(mediaService.createDownloadGrants(eq("tenant-1"), eq("alice"), eq(List.of("med_ok", "med_err"))))
                .thenReturn(List.of(allowedItem, deniedItem));

        BatchMediaDownloadRequest mixedReq = new BatchMediaDownloadRequest();
        mixedReq.setMediaIds(List.of("med_ok", "med_err"));
        List<MediaDownloadGrantResponse> mixedResp = controller.createDownloadGrants(session, mixedReq);
        assertThat(mixedResp).hasSize(2);
        assertThat(mixedResp.get(0).isAllowed()).isTrue();
        assertThat(mixedResp.get(0).getDownloadUrl()).isEqualTo("https://cdn.example/ok");
        assertThat(mixedResp.get(1).isAllowed()).isFalse();
        assertThat(mixedResp.get(1).getErrorCode())
                .isEqualTo(com.cheeseocean.im.common.api.enums.ErrorCode.MEDIA_STORAGE_ERROR.getCode());
        assertThat(mixedResp.get(1).getErrorMessage()).isNotBlank();
        assertThat(mixedResp.get(1).getDownloadUrl()).isNull();
    }
}
