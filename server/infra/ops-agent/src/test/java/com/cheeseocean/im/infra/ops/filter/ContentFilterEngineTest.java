package com.cheeseocean.im.infra.ops.filter;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.FilterActionEnum;
import com.cheeseocean.im.common.api.enums.FilterRuleTypeEnum;
import com.cheeseocean.im.common.core.send.MessageContentFilter;
import com.cheeseocean.im.common.ops.dto.OpsFilterRuleDTO;
import com.cheeseocean.im.common.ops.dto.OpsFilterSnapshotDTO;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContentFilterEngineTest {

    @Test
    void blocksNfkcAndZeroWidthObfuscatedKeyword() {
        ContentFilterEngine engine = new ContentFilterEngine(new OpsFilterProperties(), null, null);
        OpsFilterSnapshotDTO snap = new OpsFilterSnapshotDTO();
        snap.setVersion(1L);
        snap.setRules(List.of(rule(10L, FilterRuleTypeEnum.KEYWORD, "违禁词", FilterActionEnum.BLOCK, true)));
        engine.reload(snap);

        Message msg = textMessage("测试 违\u200B禁\uFEFF词 内容");
        MessageContentFilter.FilterDecision decision = engine.evaluate(msg, "s:u1:u2");
        assertTrue(decision.isBlocked());
        assertEquals(10L, decision.matchedRuleId());
    }

    @Test
    void blockTakesPrecedenceOverMarkAcrossKeywordAndRegex() {
        ContentFilterEngine engine = new ContentFilterEngine(new OpsFilterProperties(), null, null);
        OpsFilterSnapshotDTO snap = new OpsFilterSnapshotDTO();
        snap.setVersion(2L);
        snap.setRules(List.of(
                rule(1L, FilterRuleTypeEnum.KEYWORD, "广告", FilterActionEnum.MARK, true),
                rule(2L, FilterRuleTypeEnum.REGEX, "vx[:：]?\\d{5,}", FilterActionEnum.BLOCK, true)));
        engine.reload(snap);

        MessageContentFilter.FilterDecision markOnly = engine.evaluate(textMessage("这是普通广告文案"), "g:1");
        assertFalse(markOnly.isBlocked());
        assertEquals(FilterActionEnum.MARK, markOnly.action());
        assertEquals(1L, markOnly.matchedRuleId());
        assertEquals(1, engine.status().getMarkQueueSize());

        MessageContentFilter.FilterDecision both = engine.evaluate(textMessage("广告联系 VX:123456"), "g:1");
        assertTrue(both.isBlocked());
        assertEquals(2L, both.matchedRuleId());
    }

    @Test
    void rejectsMoreThanMaxRegexRules() {
        ContentFilterEngine engine = new ContentFilterEngine(new OpsFilterProperties(), null, null);
        List<OpsFilterRuleDTO> rules = new ArrayList<>();
        for (int i = 0; i <= ContentFilterEngine.MAX_REGEX_RULES; i++) {
            rules.add(rule(i + 1L, FilterRuleTypeEnum.REGEX, "pat_" + i, FilterActionEnum.MARK, true));
        }
        OpsFilterSnapshotDTO snap = new OpsFilterSnapshotDTO();
        snap.setVersion(3L);
        snap.setRules(rules);

        assertThrows(IllegalArgumentException.class, () -> engine.reload(snap));
    }

    @Test
    void disablesFilteringWhenSwitchTurnedOff() {
        OpsFilterProperties props = new OpsFilterProperties();
        props.setEnabled(false);
        ContentFilterEngine engine = new ContentFilterEngine(props, null, null);
        OpsFilterSnapshotDTO snap = new OpsFilterSnapshotDTO();
        snap.setVersion(4L);
        snap.setRules(List.of(rule(9L, FilterRuleTypeEnum.KEYWORD, "forbidden", FilterActionEnum.BLOCK, true)));
        engine.reload(snap);

        MessageContentFilter.FilterDecision decision = engine.evaluate(textMessage("FORBIDDEN"), "s:a:b");
        assertFalse(decision.isBlocked());
        assertEquals(null, decision.action());
    }

    private static OpsFilterRuleDTO rule(
            long id,
            FilterRuleTypeEnum type,
            String pattern,
            FilterActionEnum action,
            boolean enabled) {
        OpsFilterRuleDTO dto = new OpsFilterRuleDTO();
        dto.setRuleId(id);
        dto.setRuleName("r-" + id);
        dto.setRuleType(type.getCode());
        dto.setPattern(pattern);
        dto.setAction(action.getCode());
        dto.setEnabled(enabled);
        return dto;
    }

    private static Message textMessage(String text) {
        Message msg = new Message();
        msg.setServerMsgId("msg-1");
        msg.setSenderId("u1");
        msg.setContentType(ContentType.TEXT);
        msg.setContent(text.getBytes(StandardCharsets.UTF_8));
        return msg;
    }
}
