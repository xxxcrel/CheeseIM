package com.cheeseocean.im.postdesk.controller;

import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.postdesk.facade.BotFacade;
import com.cheeseocean.im.postdesk.model.request.CreateBotRequest;
import com.cheeseocean.im.postdesk.model.request.UpdateBotRequest;
import com.cheeseocean.im.postdesk.model.response.BotResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 用户自助托管个人 Agent Bot HTTP 控制器。
 *
 * @author xxxcrel
 */
@RestController
@RequestMapping("/api/im/bots")
@RequiredArgsConstructor
public class BotController {

    private final BotFacade botFacade;

    /** 查询当前用户拥有的活跃 Bot 列表（附带在线态）。 */
    @GetMapping
    public List<BotResponse> listMyBots(SessionPrincipal session) {
        return botFacade.listMyBots(session);
    }

    /** 创建个人 Agent Bot 并一次性签发连接 Token。 */
    @PostMapping
    public BotResponse createBot(
            SessionPrincipal session,
            @RequestBody @Valid CreateBotRequest request) {
        return botFacade.createBot(session, request);
    }

    /** 更新个人 Bot 昵称、图标预设或活跃/暂停状态。 */
    @PatchMapping("/{botUserId}")
    public BotResponse updateBot(
            SessionPrincipal session,
            @PathVariable String botUserId,
            @RequestBody @Valid UpdateBotRequest request) {
        return botFacade.updateBot(session, botUserId, request);
    }

    /** 轮换个人 Bot 凭证并踢下线旧连接。 */
    @PostMapping("/{botUserId}/rotate-token")
    public BotResponse rotateBotToken(
            SessionPrincipal session,
            @PathVariable String botUserId,
            @RequestBody(required = false) Map<String, Object> body) {
        Long ttlSeconds = null;
        if (body != null && body.get("ttlSeconds") instanceof Number num) {
            ttlSeconds = num.longValue();
        }
        return botFacade.rotateBotToken(session, botUserId, ttlSeconds);
    }

    /** 永久吊销并下线个人 Bot。 */
    @DeleteMapping("/{botUserId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteBot(
            SessionPrincipal session,
            @PathVariable String botUserId) {
        botFacade.deleteBot(session, botUserId);
    }
}
