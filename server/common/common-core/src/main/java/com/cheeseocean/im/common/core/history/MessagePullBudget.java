package com.cheeseocean.im.common.core.history;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SeqRangePage;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 同步拉取与历史批量查询共用的消息估算、预算追踪与续拉游标裁剪规则。
 *
 * <p>固定字节估算公式为 {@code 256 + content.length + sum(key.length() + value.length())}，
 * 仅用于保护 Dubbo/HTTP 载荷预算，不用于精确 UTF-8 计费。</p>
 *
 * @author xxxcrel
 */
public final class MessagePullBudget {

    /** 单条消息固定估算开销（字节）。 */
    public static final int BASE_MESSAGE_BYTES = 256;
    /** 单次批量补拉默认响应总字节预算（2 MiB）。 */
    public static final int DEFAULT_MAX_TOTAL_BYTES = 2 * 1024 * 1024;
    /** 查询端批量拉取未显式指定条数预算时的默认值。 */
    public static final int DEFAULT_MAX_TOTAL_MESSAGES = 1_000;

    private MessagePullBudget() {
    }

    /**
     * 估算单条消息占用的预算字节数。
     */
    public static int estimateMessageBytes(Message msg) {
        if (msg == null) {
            return 0;
        }
        int bytes = BASE_MESSAGE_BYTES;
        if (msg.getContent() != null) {
            bytes += msg.getContent().length;
        }
        if (msg.getAttributes() != null) {
            for (Map.Entry<String, String> entry : msg.getAttributes().entrySet()) {
                if (entry.getKey() != null) {
                    bytes += entry.getKey().length();
                }
                if (entry.getValue() != null) {
                    bytes += entry.getValue().length();
                }
            }
        }
        return bytes;
    }

    /**
     * 计算本会话未纳入任何消息时的续拉锚点：{@code max(0, beginSeq - 1)}。
     */
    public static long emptyCoveredEndSeq(long beginSeq) {
        return Math.max(0L, beginSeq - 1L);
    }

    /**
     * 构造尚未处理、需要调用方后续续拉的延迟分页。
     */
    public static SeqRangePage deferredPage(long beginSeq) {
        SeqRangePage deferred = new SeqRangePage();
        deferred.setMessages(new ArrayList<>());
        deferred.setCoveredEndSeq(emptyCoveredEndSeq(beginSeq));
        deferred.setNextBeginSeq(Math.max(1L, beginSeq));
        deferred.setCompleted(false);
        return deferred;
    }

    /**
     * 同步拉取截断原因分类（优先级：字节 &gt; 消息条数 &gt; 会话数 &gt; 完成）。
     */
    public enum TruncationReason {
        NONE("completed"),
        CONVERSATIONS("truncated_conversations"),
        MESSAGES("truncated_messages"),
        BYTES("truncated_bytes");

        private final String metricOutcome;

        TruncationReason(String metricOutcome) {
            this.metricOutcome = metricOutcome;
        }

        public String metricOutcome() {
            return metricOutcome;
        }
    }

    /**
     * 单会话按预算裁剪后的结果与续拉游标。
     */
    public record FitResult(
            List<Message> messages,
            long coveredEndSeq,
            long nextBeginSeq,
            boolean completed,
            boolean truncatedByBytes) {
    }

    /**
     * 跨会话累计拉取预算追踪器（非线程安全，单次请求内使用）。
     */
    public static final class Tracker {
        private final int maxTotalMessages;
        private final long maxTotalBytes;
        private int totalMessages;
        private long totalBytes;
        private boolean truncatedByBytes;
        private boolean truncatedByMessages;

        public Tracker(int maxTotalMessages, int maxTotalBytes) {
            this.maxTotalMessages = maxTotalMessages <= 0 ? DEFAULT_MAX_TOTAL_MESSAGES : maxTotalMessages;
            this.maxTotalBytes = maxTotalBytes <= 0 ? DEFAULT_MAX_TOTAL_BYTES : maxTotalBytes;
        }

        public int totalMessages() {
            return totalMessages;
        }

        public long totalBytes() {
            return totalBytes;
        }

        public boolean isTruncatedByBytes() {
            return truncatedByBytes;
        }

        public boolean isTruncatedByMessages() {
            return truncatedByMessages;
        }

        /**
         * 查询下一个会话前判断是否已耗尽全局条数或字节预算。
         */
        public boolean isExhaustedBeforeConversation() {
            return totalMessages >= maxTotalMessages
                    || truncatedByBytes
                    || (totalMessages > 0 && totalBytes >= maxTotalBytes);
        }

        /**
         * 计算当前会话允许请求的最大消息条数（至少为 1，保证进展）。
         */
        public int remainingMessageBudget() {
            return Math.max(1, maxTotalMessages - totalMessages);
        }

        /**
         * 按当前剩余字节预算裁剪某会话原始消息列表，并计算一致的续拉游标与完成标记。
         *
         * <p>规则：
         * <ul>
         *   <li>整批首条消息（{@code totalMessages + fitted.size() == 0}）无条件放行，避免超大单条活锁；</li>
         *   <li>发生字节截断时，{@code coveredEndSeq} 取最后纳入消息的 {@code seq}（本会话未纳入任何消息时取
         *       {@code max(0, beginSeq - 1)}），且 {@code completed=false}；</li>
         *   <li>未发生字节截断时保留底层 {@code pageCoveredEndSeq} 与 {@code pageCompleted}；</li>
         *   <li>若 {@code !completed} 且累计条数达到 {@code maxTotalMessages}，则记为消息条数截断；
         *       若收到未完成空页且累计字节已达上限，则记为字节截断。</li>
         * </ul></p>
         */
        public FitResult fit(
                List<Message> rawMessages,
                long beginSeq,
                long pageCoveredEndSeq,
                boolean pageCompleted) {
            List<Message> source = rawMessages == null ? List.of() : rawMessages;
            List<Message> fitted = new ArrayList<>(source.size());
            boolean convTruncatedByBytes = false;
            for (Message msg : source) {
                int msgBytes = estimateMessageBytes(msg);
                if ((totalMessages + fitted.size()) > 0 && (totalBytes + msgBytes) > maxTotalBytes) {
                    convTruncatedByBytes = true;
                    truncatedByBytes = true;
                    break;
                }
                fitted.add(msg);
                totalBytes += msgBytes;
            }
            totalMessages += fitted.size();
            long coveredEndSeq = convTruncatedByBytes
                    ? (fitted.isEmpty() ? emptyCoveredEndSeq(beginSeq) : fitted.get(fitted.size() - 1).getSeq())
                    : pageCoveredEndSeq;
            boolean completed = !convTruncatedByBytes && pageCompleted;
            if (!completed && !convTruncatedByBytes) {
                if (totalMessages >= maxTotalMessages) {
                    truncatedByMessages = true;
                } else if (source.isEmpty() && totalMessages > 0 && totalBytes >= maxTotalBytes) {
                    truncatedByBytes = true;
                }
            }
            return new FitResult(fitted, coveredEndSeq, coveredEndSeq + 1L, completed, convTruncatedByBytes);
        }

        /**
         * 构造未处理或缺失分页的延迟结果，保留 {@code completed=false} 与 {@code max(0, beginSeq - 1)}。
         */
        public FitResult defer(long beginSeq) {
            if (totalMessages >= maxTotalMessages) {
                truncatedByMessages = true;
            } else if (truncatedByBytes || (totalMessages > 0 && totalBytes >= maxTotalBytes)) {
                truncatedByBytes = true;
            }
            long covered = emptyCoveredEndSeq(beginSeq);
            return new FitResult(new ArrayList<>(), covered, Math.max(1L, beginSeq), false, truncatedByBytes);
        }

        /**
         * 返回本批次拉取的最终截断原因。
         */
        public TruncationReason truncationReason(boolean truncatedByConversations) {
            if (truncatedByBytes) {
                return TruncationReason.BYTES;
            }
            if (truncatedByMessages) {
                return TruncationReason.MESSAGES;
            }
            if (truncatedByConversations) {
                return TruncationReason.CONVERSATIONS;
            }
            return TruncationReason.NONE;
        }
    }
}
