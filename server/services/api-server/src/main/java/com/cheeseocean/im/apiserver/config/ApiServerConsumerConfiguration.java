package com.cheeseocean.im.apiserver.config;

import com.cheeseocean.im.common.api.connection.KickoffCommandService;
import com.cheeseocean.im.common.api.conversation.ConversationControlEventQueryService;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.ConversationSyncService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.friend.FriendRelationService;
import com.cheeseocean.im.common.api.group.GroupMembershipCommandService;
import com.cheeseocean.im.common.api.group.GroupMembershipQueryService;
import com.cheeseocean.im.common.api.media.MediaService;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.api.message.MessageMutationService;
import com.cheeseocean.im.common.api.rpc.MessageSender;
import com.cheeseocean.im.common.api.user.UserInfoService;
import com.cheeseocean.im.common.api.user.UserSecurityService;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.spring.ReferenceBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * HTTP adapter 的远程契约装配，每种契约只声明一个共享引用。
 *
 * <p>Dubbo 在 Bean 工厂方法上解析引用配置，Controller/Facade 只需构造器注入契约，
 * 独立进程无需本地 provider。Primary 保证 all-in-one 中存在本地 provider 时，
 * HTTP 入口仍使用同一引用及重试策略；是否走 injvm 由部署配置决定。
 * 含写操作的混合契约整体禁重试，避免后续新增写调用继承查询的自动重试。</p>
 *
 * @author xxxcrel
 */
@Configuration(proxyBeanMethods = false)
public class ApiServerConsumerConfiguration {

    /** 好友与黑名单入口共享含写操作的契约。 */
    @Bean
    @Primary
    @DubboReference(check = false, retries = 0, actives = 100)
    public ReferenceBean<FriendRelationService> friendRelationService() {
        return new ReferenceBean<>();
    }

    /** 用户设置、资料同步与会话展示共享用户契约，契约包含资料写操作。 */
    @Bean
    @Primary
    @DubboReference(check = false, retries = 0, actives = 100)
    public ReferenceBean<UserInfoService> userInfoService() {
        return new ReferenceBean<>();
    }

    /** 用户安全状态（封禁与全端撤销水位）写操作禁重试。 */
    @Bean
    @Primary
    @DubboReference(check = false, retries = 0, actives = 50)
    public ReferenceBean<UserSecurityService> userSecurityService() {
        return new ReferenceBean<>();
    }

    /** 群列表与会话入口共享契约，会话设置及删除禁重试。 */
    @Bean
    @Primary
    @DubboReference(check = false, retries = 0, actives = 100)
    public ReferenceBean<ConversationService> conversationService() {
        return new ReferenceBean<>();
    }

    /** 同步契约还包含已读确认，因此整体禁重试。 */
    @Bean
    @Primary
    @DubboReference(check = false, retries = 0, actives = 100)
    public ReferenceBean<ConversationSyncService> conversationSyncService() {
        return new ReferenceBean<>();
    }

    /** 已读状态更新不自动重试。 */
    @Bean
    @Primary
    @DubboReference(check = false, retries = 0, actives = 100)
    public ReferenceBean<ReadStateService> readStateService() {
        return new ReferenceBean<>();
    }

    /** 控制事件补拉禁重试并限制并发，防止超时放大拖垮网关线程。 */
    @Bean
    @Primary
    @DubboReference(check = false, retries = 0, actives = 100)
    public ReferenceBean<ConversationControlEventQueryService> conversationControlEventQueryService() {
        return new ReferenceBean<>();
    }

    /** 历史查询经 common-api 公共契约消费 postmaster，禁自动重试防止重连风暴 3x 放大。 */
    @Bean
    @Primary
    @DubboReference(check = false, retries = 0, actives = 100)
    public ReferenceBean<MessageHistoryQueryService> messageHistoryQueryService() {
        return new ReferenceBean<>();
    }

    /** 撤回等 mutation 写操作不自动重试。 */
    @Bean
    @Primary
    @DubboReference(check = false, retries = 0)
    public ReferenceBean<MessageMutationService> messageMutationService() {
        return new ReferenceBean<>();
    }

    /** 群资料与成员资格查询禁自动重试并限制并发。 */
    @Bean
    @Primary
    @DubboReference(check = false, retries = 0, actives = 100)
    public ReferenceBean<GroupMembershipQueryService> groupMembershipQueryService() {
        return new ReferenceBean<>();
    }

    /** 业务后端建群、加减成员与解散群写操作禁重试。 */
    @Bean
    @Primary
    @DubboReference(check = false, retries = 0)
    public ReferenceBean<GroupMembershipCommandService> groupMembershipCommandService() {
        return new ReferenceBean<>();
    }

    /** 媒体管理控制面契约（上传/完成/删除含写操作），整体禁自动重试并限制并发。 */
    @Bean
    @Primary
    @DubboReference(check = false, retries = 0, actives = 100)
    public ReferenceBean<MediaService> mediaService() {
        return new ReferenceBean<>();
    }

    /** 业务后端代发系统通知/机器人消息写操作禁重试。 */
    @Bean
    @Primary
    @DubboReference(check = false, retries = 0)
    public ReferenceBean<MessageSender> messageSender() {
        return new ReferenceBean<>();
    }

    /** 登出、设备踢线与封禁强踢禁重试。 */
    @Bean
    @Primary
    @DubboReference(check = false, retries = 0)
    public ReferenceBean<KickoffCommandService> kickoffCommandService() {
        return new ReferenceBean<>();
    }
}
