package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.event.GroupFanoutEvent;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import com.cheeseocean.im.postmaster.service.GroupFanoutPlanner;
import com.cheeseocean.im.postmaster.service.SuperGroupSeqNudgeService;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * {@code INGRESS} 历史提交完成后的扇出派发编排协作者。
 *
 * <p>负责普通群 {@code GROUP_FANOUT} 任务分片与幂等 {@code jobId} 生成、超级大群水位提示触发，
 * 以及投递事件与扩散任务的批量发布；不参与幂等认领、权限校验、历史落盘或会话水位推进。</p>
 */
@Component
public class IngressPostCommitFanoutCoordinator {

    private static final Logger log = CommonLoggers.POSTMASTER;

    private final MessageProducer messageProducer;
    private final GroupFanoutPlanner groupFanoutPlanner;
    private final SuperGroupSeqNudgeService superGroupSeqNudgeService;

    /**
     * Spring 主注入构造器。
     */
    @Autowired
    public IngressPostCommitFanoutCoordinator(
            MessageProducer messageProducer,
            GroupFanoutPlanner groupFanoutPlanner,
            ObjectProvider<SuperGroupSeqNudgeService> superGroupSeqNudgeServiceProvider) {
        this(
                messageProducer,
                groupFanoutPlanner,
                superGroupSeqNudgeServiceProvider == null
                        ? null
                        : superGroupSeqNudgeServiceProvider.getIfAvailable());
    }

    /**
     * 无超级大群水位提示服务的显式构造器，供未装配 {@link SuperGroupSeqNudgeService} 的测试使用。
     */
    public IngressPostCommitFanoutCoordinator(
            MessageProducer messageProducer,
            GroupFanoutPlanner groupFanoutPlanner) {
        this(messageProducer, groupFanoutPlanner, (SuperGroupSeqNudgeService) null);
    }

    /**
     * 显式构造器，供测试直接注入 {@link SuperGroupSeqNudgeService}。
     */
    public IngressPostCommitFanoutCoordinator(
            MessageProducer messageProducer,
            GroupFanoutPlanner groupFanoutPlanner,
            SuperGroupSeqNudgeService superGroupSeqNudgeService) {
        this.messageProducer = messageProducer;
        this.groupFanoutPlanner = groupFanoutPlanner;
        this.superGroupSeqNudgeService = superGroupSeqNudgeService;
    }

    /**
     * 按群类型收集普通群 {@code GROUP_FANOUT} 任务，或对超级大群触发轻量水位提示。
     */
    void collectGroupFanoutJobs(
            List<KeyedMessage<GroupFanoutEvent>> target,
            String groupId,
            String conversationId,
            List<Message> groupMessages,
            GroupTypeEnum groupType,
            long membershipVersion,
            boolean createConversation) {
        Message sample = groupMessages == null || groupMessages.isEmpty() ? null : groupMessages.get(0);
        if (groupId == null || groupId.isBlank()) {
            log.warn("Group delivery skipped: groupId is missing, serverMsgId={}",
                    sample == null ? null : sample.getServerMsgId());
            return;
        }
        if (groupType == GroupTypeEnum.SUPER_GROUP) {
            log.debug("Group messages sent in read-fanout mode (SUPER_GROUP): groupId={}, messages={}",
                    groupId, groupMessages == null ? 0 : groupMessages.size());
            triggerSuperGroupNudge(groupId, conversationId, groupMessages, membershipVersion);
            return;
        }
        if (membershipVersion <= 0L) {
            throw new IllegalStateException(
                    "Group membership epoch baseline is unavailable: groupId=" + groupId);
        }
        String fanoutKey = groupFanoutPlanner.fanoutKey(groupId);
        for (List<Message> jobMessages : groupFanoutPlanner.partitionMessages(groupMessages)) {
            target.add(new KeyedMessage<>(fanoutKey, buildGroupFanoutEvent(
                    groupId, conversationId, jobMessages, membershipVersion, createConversation)));
        }
    }

    /**
     * 对超级大群按当前批次已提交的最大序号触发节流水位提示。
     */
    void triggerSuperGroupNudge(
            String groupId,
            String conversationId,
            List<Message> groupMessages,
            long membershipVersion) {
        if (superGroupSeqNudgeService == null || groupMessages == null || groupMessages.isEmpty()) {
            return;
        }
        long maxSeq = 0L;
        for (Message message : groupMessages) {
            if (message != null && message.getSeq() != null && message.getSeq() > maxSeq) {
                maxSeq = message.getSeq();
            }
        }
        if (maxSeq > 0L) {
            superGroupSeqNudgeService.nudgeIfDue(groupId, conversationId, maxSeq, membershipVersion);
        }
    }

    /**
     * 批量发布单聊/通知/瞬时投递事件与群扩散任务；单条扩散任务沿用单条发布路径。
     */
    void publishAll(
            List<KeyedMessage<Message>> allDeliveries,
            List<KeyedMessage<GroupFanoutEvent>> allFanoutJobs) {
        messageProducer.publishBatch(allDeliveries);
        if (allFanoutJobs == null || allFanoutJobs.isEmpty()) {
            return;
        }
        if (allFanoutJobs.size() == 1) {
            KeyedMessage<GroupFanoutEvent> single = allFanoutJobs.get(0);
            messageProducer.publishGroupFanout(single.key(), single.payload());
        } else {
            messageProducer.publishGroupFanoutBatch(allFanoutJobs);
        }
    }

    private GroupFanoutEvent buildGroupFanoutEvent(
            String groupId,
            String conversationId,
            List<Message> groupMessages,
            long membershipVersion,
            boolean createConversation) {
        GroupFanoutEvent event = new GroupFanoutEvent();
        event.setJobId(groupFanoutJobId(groupId, conversationId, membershipVersion, groupMessages));
        event.setGroupId(groupId);
        event.setConversationId(conversationId);
        // 群视图创建责任与 seq=1 解耦，由会话视图就绪态决定并在 fanout worker 全部成员页完成后收敛。
        event.setCreateConversation(createConversation);
        event.setMembershipVersion(membershipVersion);
        event.setMessages(groupMessages);
        return event;
    }

    String groupFanoutJobId(
            String groupId,
            String conversationId,
            long membershipVersion,
            List<Message> messages) {
        try {
            List<Message> sorted = new ArrayList<>(messages);
            sorted.sort(Comparator
                    .comparing((Message m) -> m == null || m.getSeq() == null ? 0L : m.getSeq())
                    .thenComparing(m -> m == null ? "" : Objects.toString(m.getServerMsgId(), "")));
            StringBuilder identity = new StringBuilder()
                    .append(groupId.length()).append(':').append(groupId)
                    .append('|').append(conversationId.length()).append(':').append(conversationId)
                    .append("|v:").append(membershipVersion);
            for (Message message : sorted) {
                long seq = message == null || message.getSeq() == null ? 0L : message.getSeq();
                String serverMsgId = message == null ? "" : Objects.toString(message.getServerMsgId(), "");
                identity.append('|').append(seq).append(':')
                        .append(serverMsgId.length()).append(':').append(serverMsgId);
            }
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(identity.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }
}
