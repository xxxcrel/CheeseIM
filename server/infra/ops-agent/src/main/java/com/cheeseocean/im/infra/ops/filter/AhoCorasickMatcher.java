package com.cheeseocean.im.infra.ops.filter;

import java.text.Normalizer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;

/**
 * 不可变 Aho-Corasick 多模关键词自动机。
 *
 * <p>构建期一次性完成 Trie 与失配指针（failure link）编译，运行期完全无锁、线性时间 {@code O(n)} 扫描；
 * 文本与关键词统一经 NFKC 归一化、转小写与去零宽字符处理。</p>
 *
 * @author xxxcrel
 */
public final class AhoCorasickMatcher {

    /**
     * 单条关键词命中记录。
     */
    public record KeywordHit(long ruleId, boolean blocking) {
    }

    /**
     * 关键词输入条目。
     */
    public record KeywordEntry(long ruleId, String pattern, boolean blocking) {
    }

    private static final AhoCorasickMatcher EMPTY = new AhoCorasickMatcher(List.of(new Node()));

    private final List<Node> nodes;

    private AhoCorasickMatcher(List<Node> nodes) {
        this.nodes = nodes;
    }

    public static AhoCorasickMatcher empty() {
        return EMPTY;
    }

    /**
     * 编译不可变自动机。
     */
    public static AhoCorasickMatcher compile(List<KeywordEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return EMPTY;
        }
        List<Node> nodes = new ArrayList<>();
        nodes.add(new Node());
        for (KeywordEntry entry : entries) {
            String normalized = normalize(entry.pattern());
            if (normalized.isEmpty()) {
                continue;
            }
            int current = 0;
            for (int i = 0; i < normalized.length(); i++) {
                char ch = normalized.charAt(i);
                Node node = nodes.get(current);
                Integer next = node.children.get(ch);
                if (next == null) {
                    next = nodes.size();
                    nodes.add(new Node());
                    node.children.put(ch, next);
                }
                current = next;
            }
            nodes.get(current).hits.add(new KeywordHit(entry.ruleId(), entry.blocking()));
        }

        // BFS 构建失配指针并聚合输出命中集合
        Queue<Integer> queue = new ArrayDeque<>();
        for (int child : nodes.get(0).children.values()) {
            nodes.get(child).fail = 0;
            queue.offer(child);
        }
        while (!queue.isEmpty()) {
            int state = queue.poll();
            Node stateNode = nodes.get(state);
            for (Map.Entry<Character, Integer> edge : stateNode.children.entrySet()) {
                char ch = edge.getKey();
                int nextState = edge.getValue();
                int failState = stateNode.fail;
                while (failState != 0 && !nodes.get(failState).children.containsKey(ch)) {
                    failState = nodes.get(failState).fail;
                }
                int resolvedFail = nodes.get(failState).children.getOrDefault(ch, 0);
                Node nextNode = nodes.get(nextState);
                nextNode.fail = resolvedFail;
                if (!nodes.get(resolvedFail).hits.isEmpty()) {
                    nextNode.hits.addAll(nodes.get(resolvedFail).hits);
                }
                queue.offer(nextState);
            }
        }
        return new AhoCorasickMatcher(nodes);
    }

    /**
     * 扫描已归一化文本；一旦命中 {@code BLOCK} 规则立即短路返回，否则返回首个 {@code MARK} 命中或 {@code null}。
     */
    public KeywordHit matchNormalized(String normalizedText) {
        if (normalizedText == null || normalizedText.isEmpty() || nodes.size() <= 1) {
            return null;
        }
        int state = 0;
        KeywordHit firstMark = null;
        for (int i = 0; i < normalizedText.length(); i++) {
            char ch = normalizedText.charAt(i);
            while (state != 0 && !nodes.get(state).children.containsKey(ch)) {
                state = nodes.get(state).fail;
            }
            state = nodes.get(state).children.getOrDefault(ch, 0);
            List<KeywordHit> hits = nodes.get(state).hits;
            if (!hits.isEmpty()) {
                for (KeywordHit hit : hits) {
                    if (hit.blocking()) {
                        return hit;
                    }
                    if (firstMark == null) {
                        firstMark = hit;
                    }
                }
            }
        }
        return firstMark;
    }

    /**
     * 统一执行 NFKC 归一化、转小写与去除零宽字符，抵御全角/零宽插字绕过。
     */
    public static String normalize(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(nfkc.length());
        for (int i = 0; i < nfkc.length(); i++) {
            char ch = nfkc.charAt(i);
            if (isZeroWidth(ch)) {
                continue;
            }
            sb.append(ch);
        }
        return sb.toString();
    }

    private static boolean isZeroWidth(char ch) {
        return ch == '\u200B' || ch == '\u200C' || ch == '\u200D'
                || ch == '\u200E' || ch == '\u200F' || ch == '\uFEFF'
                || ch == '\u00AD';
    }

    private static final class Node {
        private final Map<Character, Integer> children = new HashMap<>();
        private final List<KeywordHit> hits = new ArrayList<>();
        private int fail;
    }
}
