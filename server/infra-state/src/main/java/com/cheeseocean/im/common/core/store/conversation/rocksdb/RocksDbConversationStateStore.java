package com.cheeseocean.im.common.core.store.conversation.rocksdb;

import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.rocksdb.RocksDbSupport;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

public class RocksDbConversationStateStore implements ConversationStateStore {

    private final RocksDbSupport support;

    public RocksDbConversationStateStore(Path dataDirectory, ObjectMapper objectMapper) {
        this.support = new RocksDbSupport(
                Objects.requireNonNull(dataDirectory, "dataDirectory"),
                Objects.requireNonNull(objectMapper, "objectMapper")
        );
    }

    @Override
    public void setConversationMaxSeq(String conversationId, long seq) {
        support.put(RedisKeys.convMaxSeq(conversationId), String.valueOf(seq), null);
    }

    @Override
    public Long getConversationMaxSeq(String conversationId) {
        return parseLong(support.get(RedisKeys.convMaxSeq(conversationId), String.class));
    }

    @Override
    public synchronized void setUserMaxSeq(String userId, String conversationId, long seq) {
        String key = RedisKeys.userMaxSeq(userId, conversationId);
        Long current = parseLong(support.get(key, String.class));
        support.put(key, String.valueOf(current == null ? seq : Math.max(current, seq)), null);
    }

    @Override
    public synchronized void advanceUserMaxSeq(String userId, String conversationId, long maxSeq, int unreadDelta) {
        String maxKey = RedisKeys.userMaxSeq(userId, conversationId);
        Long stored = parseLong(support.get(maxKey, String.class));
        long current = stored == null ? 0L : stored;
        if (maxSeq <= current) return;
        support.put(maxKey, String.valueOf(maxSeq), null);
        if (unreadDelta > 0) {
            String unreadKey = RedisKeys.userUnread(userId, conversationId);
            Long unread = parseLong(support.get(unreadKey, String.class));
            support.put(unreadKey, String.valueOf((unread == null ? 0L : unread) + unreadDelta), null);
        }
    }

    @Override
    public synchronized void advanceUserMaxSeq(
            String userId,
            String conversationId,
            long maxSeq,
            long minBatchSeq,
            List<Long> unreadSeqs) {
        String maxKey = RedisKeys.userMaxSeq(userId, conversationId);
        String unreadKey = RedisKeys.userUnread(userId, conversationId);
        Long storedMax = parseLong(support.get(maxKey, String.class));
        long current = storedMax == null ? 0L : storedMax;
        if (maxSeq <= current) {
            return;
        }
        support.put(maxKey, String.valueOf(maxSeq), null);
        int delta = 0;
        if (unreadSeqs != null) {
            for (Long seq : unreadSeqs) {
                if (seq != null && seq > current) {
                    delta++;
                }
            }
        }
        Long storedUnread = parseLong(support.get(unreadKey, String.class));
        if (storedUnread != null) {
            if (delta > 0) {
                support.put(unreadKey, String.valueOf(storedUnread + delta), null);
            }
        } else if (storedMax == null && minBatchSeq == 1L) {
            support.put(unreadKey, String.valueOf(delta), null);
        }
    }

    @Override
    public Long getUserMaxSeq(String userId, String conversationId) {
        return parseLong(support.get(RedisKeys.userMaxSeq(userId, conversationId), String.class));
    }

    @Override
    public void setUserReadSeq(String userId, String conversationId, long seq) {
        support.put(RedisKeys.userReadSeq(userId, conversationId), String.valueOf(seq), null);
    }

    @Override
    public Long getUserReadSeq(String userId, String conversationId) {
        return parseLong(support.get(RedisKeys.userReadSeq(userId, conversationId), String.class));
    }

    @Override
    public synchronized ReadState advanceReadState(
            String userId,
            String conversationId,
            long requestedReadSeq,
            long knownReadSeq,
            long knownMaxSeq) {
        return advanceReadState(userId, conversationId, requestedReadSeq, knownReadSeq, knownMaxSeq, null);
    }

    @Override
    public synchronized ReadState advanceReadState(
            String userId,
            String conversationId,
            long requestedReadSeq,
            long knownReadSeq,
            long knownMaxSeq,
            Integer exactUnreadAfterRead) {
        String readKey = RedisKeys.userReadSeq(userId, conversationId);
        String maxKey = RedisKeys.userMaxSeq(userId, conversationId);
        String unreadKey = RedisKeys.userUnread(userId, conversationId);
        Long storedReadSeq = parseLong(support.get(readKey, String.class));
        Long storedMaxSeq = parseLong(support.get(maxKey, String.class));
        Long storedUnread = parseLong(support.get(unreadKey, String.class));
        long currentReadSeq = Math.max(storedReadSeq == null ? 0L : storedReadSeq, Math.max(knownReadSeq, 0L));
        long currentMaxSeq = Math.max(storedMaxSeq == null ? 0L : storedMaxSeq, Math.max(knownMaxSeq, 0L));
        long nextReadSeq = Math.max(currentReadSeq, Math.min(requestedReadSeq, currentMaxSeq));
        boolean changed = nextReadSeq > currentReadSeq;

        int unread = storedUnread == null ? 0 : (int) Math.min(Integer.MAX_VALUE, Math.max(0L, storedUnread));
        boolean writeUnread = false;
        boolean deleteUnread = false;
        if (changed) {
            if (nextReadSeq >= currentMaxSeq) {
                unread = 0;
                writeUnread = true;
            } else if (exactUnreadAfterRead != null && exactUnreadAfterRead >= 0 && currentMaxSeq <= knownMaxSeq) {
                unread = exactUnreadAfterRead;
                writeUnread = true;
            } else {
                unread = 0;
                deleteUnread = true;
            }
        } else if (storedUnread == null) {
            if (nextReadSeq >= currentMaxSeq) {
                unread = 0;
                writeUnread = true;
            } else if (exactUnreadAfterRead != null && exactUnreadAfterRead >= 0 && currentMaxSeq <= knownMaxSeq) {
                unread = exactUnreadAfterRead;
                writeUnread = true;
            }
        }

        support.put(readKey, String.valueOf(nextReadSeq), null);
        support.put(maxKey, String.valueOf(currentMaxSeq), null);
        if (deleteUnread) {
            support.delete(unreadKey);
        } else if (writeUnread) {
            support.put(unreadKey, String.valueOf(unread), null);
        }
        return new ReadState(nextReadSeq, unread, changed);
    }

    @Override
    public synchronized void incrementUnread(String userId, String conversationId) {
        String key = RedisKeys.userUnread(userId, conversationId);
        Long current = parseLong(support.get(key, String.class));
        long next = current == null ? 1L : current + 1L;
        support.put(key, String.valueOf(next), null);
    }

    @Override
    public int getUnread(String userId, String conversationId) {
        Integer value = getUnreadOrNull(userId, conversationId);
        return value == null ? 0 : value;
    }

    @Override
    public Integer getUnreadOrNull(String userId, String conversationId) {
        Long value = parseLong(support.get(RedisKeys.userUnread(userId, conversationId), String.class));
        return value == null ? null : (int) Math.min(Integer.MAX_VALUE, Math.max(0L, value));
    }

    @Override
    public synchronized void warmUnreadState(
            String userId,
            String conversationId,
            long expectedMaxSeq,
            long expectedReadSeq,
            int exactUnread) {
        String readKey = RedisKeys.userReadSeq(userId, conversationId);
        String maxKey = RedisKeys.userMaxSeq(userId, conversationId);
        String unreadKey = RedisKeys.userUnread(userId, conversationId);
        Long storedRead = parseLong(support.get(readKey, String.class));
        Long storedMax = parseLong(support.get(maxKey, String.class));
        long currentRead = storedRead == null ? 0L : storedRead;
        long currentMax = storedMax == null ? 0L : storedMax;
        if (currentMax > expectedMaxSeq || currentRead > expectedReadSeq) {
            return;
        }
        if (expectedReadSeq > currentRead) {
            support.put(readKey, String.valueOf(expectedReadSeq), null);
        }
        if (expectedMaxSeq > currentMax) {
            support.put(maxKey, String.valueOf(expectedMaxSeq), null);
        }
        support.put(unreadKey, String.valueOf(Math.max(0, exactUnread)), null);
    }

    @Override
    public synchronized void invalidateUnread(String userId, String conversationId) {
        support.delete(RedisKeys.userUnread(userId, conversationId));
    }

    @Override
    public synchronized void setUnread(String userId, String conversationId, int unreadCount) {
        support.put(RedisKeys.userUnread(userId, conversationId), String.valueOf(Math.max(unreadCount, 0)), null);
    }

    private Long parseLong(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
