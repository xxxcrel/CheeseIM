package com.cheeseocean.im.postdesk.controller;

import com.cheeseocean.im.postdesk.facade.ConversationFacade;
import com.cheeseocean.im.postdesk.model.request.BatchGetConversationsRequest;
import com.cheeseocean.im.postdesk.model.request.AckReadSeqRequest;
import com.cheeseocean.im.postdesk.model.request.GetConversationRequest;
import com.cheeseocean.im.postdesk.model.request.ListConversationMessagesRequest;
import com.cheeseocean.im.postdesk.model.request.ListConversationsRequest;
import com.cheeseocean.im.postdesk.model.request.PendingSendStatusRequest;
import com.cheeseocean.im.postdesk.model.request.PullMessagesRequest;
import com.cheeseocean.im.postdesk.model.request.RevokeMessageRequest;
import com.cheeseocean.im.postdesk.model.request.SetConversationsRequest;
import com.cheeseocean.im.postdesk.model.response.ConversationIdsHashResponse;
import com.cheeseocean.im.postdesk.model.response.ConversationIdsResponse;
import com.cheeseocean.im.postdesk.model.response.ConversationIncrementalSyncResponse;
import com.cheeseocean.im.postdesk.model.response.ConversationControlEventSyncResponse;
import com.cheeseocean.im.postdesk.model.response.ConversationMaxSeqPageResponse;
import com.cheeseocean.im.postdesk.model.response.ConversationMaxSeqResponse;
import com.cheeseocean.im.postdesk.model.response.ConversationReadSnapshotPageResponse;
import com.cheeseocean.im.postdesk.model.response.ConversationReadSnapshotResponse;
import com.cheeseocean.im.postdesk.model.response.ConversationResponse;
import com.cheeseocean.im.postdesk.model.response.HistoryMessageResponse;
import com.cheeseocean.im.postdesk.model.response.MessageMutationSyncResponse;
import com.cheeseocean.im.postdesk.model.response.MessageMutationResponse;
import com.cheeseocean.im.postdesk.model.response.PendingSendStatusResponse;
import jakarta.validation.Valid;
import com.cheeseocean.im.postdesk.model.response.PullMessagesResponse;
import com.cheeseocean.im.common.api.dto.conversation.SetConversationRequest;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 会话 HTTP 入口。
 *
 * @author xxxcrel
 */
@RestController
@RequestMapping("/api/im/conversations")
@RequiredArgsConstructor
public class ConversationController {

    private final ConversationFacade conversationFacade;

    @GetMapping
    public List<ConversationResponse> list(SessionPrincipal session, ListConversationsRequest request) {
        return conversationFacade.listConversations(session, request);
    }

    @GetMapping("/all")
    public List<ConversationResponse> all(SessionPrincipal session) {
        return conversationFacade.getAllConversations(session);
    }

    @GetMapping("/{conversationId}")
    public ConversationResponse getConversation(
            SessionPrincipal session,
            @PathVariable String conversationId) {
        GetConversationRequest request = new GetConversationRequest();
        request.setConversationId(conversationId);
        return conversationFacade.getConversation(session, request);
    }

    @GetMapping("/batch")
    public List<ConversationResponse> getConversations(
            SessionPrincipal session,
            @RequestParam List<String> conversationIds) {
        BatchGetConversationsRequest request = new BatchGetConversationsRequest();
        request.setConversationIds(conversationIds);
        return conversationFacade.getConversations(session, request);
    }

    @GetMapping("/ids")
    public ConversationIdsResponse getConversationIds(SessionPrincipal session) {
        return conversationFacade.getConversationIds(session);
    }

    @GetMapping("/ids/hash")
    public ConversationIdsHashResponse getConversationIdsHash(SessionPrincipal session) {
        return conversationFacade.getConversationIdsHash(session);
    }

    @GetMapping("/sync/incremental")
    public ConversationIncrementalSyncResponse syncConversations(
            SessionPrincipal session,
            @RequestParam(required = false) String versionId,
            @RequestParam(defaultValue = "0") long version,
            @RequestParam(defaultValue = "0") long idHash) {
        return conversationFacade.syncConversations(session, versionId, version, idHash);
    }

    @GetMapping("/control-events")
    public ConversationControlEventSyncResponse syncControlEvents(
            SessionPrincipal session,
            @RequestParam(defaultValue = "0") long cursor,
            @RequestParam(defaultValue = "100") int limit) {
        return conversationFacade.syncControlEvents(session, cursor, limit);
    }

    @GetMapping("/max-seqs")
    public List<ConversationMaxSeqResponse> getConversationMaxSeqs(
            SessionPrincipal session,
            @RequestParam(required = false) List<String> conversationIds) {
        return conversationFacade.getConversationMaxSeqs(session, conversationIds);
    }

    @GetMapping("/max-seqs/page")
    public ConversationMaxSeqPageResponse getConversationMaxSeqsPage(
            SessionPrincipal session,
            @RequestParam(required = false) List<String> conversationIds,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "50") int limit) {
        return conversationFacade.getConversationMaxSeqsPage(session, conversationIds, cursor, limit);
    }

    @GetMapping("/read-snapshots")
    public List<ConversationReadSnapshotResponse> getConversationReadSnapshots(
            SessionPrincipal session,
            @RequestParam(required = false) List<String> conversationIds) {
        return conversationFacade.getConversationReadSnapshots(session, conversationIds);
    }

    @GetMapping("/read-snapshots/page")
    public ConversationReadSnapshotPageResponse getConversationReadSnapshotsPage(
            SessionPrincipal session,
            @RequestParam(required = false) List<String> conversationIds,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "50") int limit) {
        return conversationFacade.getConversationReadSnapshotsPage(session, conversationIds, cursor, limit);
    }

    @GetMapping("/not-notify")
    public ConversationIdsResponse getNotNotifyConversationIds(SessionPrincipal session) {
        return conversationFacade.getNotNotifyConversationIds(session);
    }

    @GetMapping("/pinned")
    public ConversationIdsResponse getPinnedConversationIds(SessionPrincipal session) {
        return conversationFacade.getPinnedConversationIds(session);
    }

    @PutMapping
    public void setConversations(
            SessionPrincipal session,
            @RequestBody SetConversationRequest payload) {
        SetConversationsRequest request = new SetConversationsRequest();
        request.setPayload(payload);
        conversationFacade.setConversations(session, request);
    }

    @DeleteMapping("/{conversationId}")
    public void deleteConversation(
            SessionPrincipal session,
            @PathVariable String conversationId) {
        conversationFacade.deleteConversation(session, conversationId);
    }

    @PostMapping("/sync/pull")
    public PullMessagesResponse pullMessages(
            SessionPrincipal session,
            @RequestBody PullMessagesRequest request) {
        return conversationFacade.pullMessages(session, request);
    }

    @PutMapping("/{conversationId}/read-seq")
    public void ackReadSeq(
            SessionPrincipal session,
            @PathVariable String conversationId,
            @RequestBody AckReadSeqRequest request) {
        conversationFacade.ackReadSeq(session, conversationId, request);
    }

    @PostMapping("/{conversationId}/messages/revoke")
    public MessageMutationResponse revokeMessage(
            SessionPrincipal session,
            @PathVariable String conversationId,
            @Valid @RequestBody RevokeMessageRequest request) {
        return conversationFacade.revokeMessage(session, conversationId, request);
    }

    @PostMapping("/{conversationId}/send-status")
    public PendingSendStatusResponse checkPendingSendStatus(
            SessionPrincipal session,
            @PathVariable String conversationId,
            @Valid @RequestBody PendingSendStatusRequest request) {
        return conversationFacade.checkPendingSendStatus(session, conversationId, request);
    }

    @GetMapping("/{conversationId}/messages")
    public List<HistoryMessageResponse> messages(
            SessionPrincipal session,
            @PathVariable String conversationId,
            @RequestParam(defaultValue = "50") int limit) {
        ListConversationMessagesRequest request = new ListConversationMessagesRequest();
        request.setConversationId(conversationId);
        request.setLimit(limit);
        return conversationFacade.getConversationMessages(session, request);
    }

    @GetMapping("/{conversationId}/mutations")
    public MessageMutationSyncResponse syncMutations(
            SessionPrincipal session,
            @PathVariable String conversationId,
            @RequestParam(defaultValue = "0") long afterCreatedAt,
            @RequestParam(required = false) String afterMutationId,
            @RequestParam(defaultValue = "100") int limit) {
        return conversationFacade.syncMessageMutations(
                session, conversationId, afterCreatedAt, afterMutationId, limit);
    }
}
