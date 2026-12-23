package com.cheeseocean.im.common.core.constants;

import com.cheeseocean.im.common.core.i18n.DisplayMessageResolver;

/**
 * 离线推送展示文案常量。
 *
 * @author xxxcrel
 */
public final class MessageDisplayConstants {

    private static final DisplayMessageResolver RESOLVER = DisplayMessageResolver.defaultResolver();

    public static final String PUSH_TITLE_SYSTEM_NOTIFICATION =
            RESOLVER.resolve(DisplayMessageResolver.KEY_PUSH_TITLE_SYSTEM, "System notification");
    public static final String PUSH_TITLE_NEW_MESSAGE =
            RESOLVER.resolve(DisplayMessageResolver.KEY_PUSH_TITLE_NEW_MESSAGE, "New message");
    public static final String PUSH_TITLE_GROUP_MESSAGE =
            RESOLVER.resolve(DisplayMessageResolver.KEY_PUSH_TITLE_GROUP_MESSAGE, "Group message");
    public static final String PUSH_CONTENT_NEW_SYSTEM_NOTIFICATION =
            RESOLVER.resolve(DisplayMessageResolver.KEY_PUSH_CONTENT_SYSTEM, "You have a new system notification");
    public static final String PUSH_CONTENT_IMAGE =
            RESOLVER.resolve(DisplayMessageResolver.KEY_PREVIEW_IMAGE, "[Image]");
    public static final String PUSH_CONTENT_VOICE =
            RESOLVER.resolve(DisplayMessageResolver.KEY_PREVIEW_VOICE, "[Voice]");
    public static final String PUSH_CONTENT_VIDEO =
            RESOLVER.resolve(DisplayMessageResolver.KEY_PREVIEW_VIDEO, "[Video]");
    public static final String PUSH_CONTENT_FILE =
            RESOLVER.resolve(DisplayMessageResolver.KEY_PREVIEW_FILE, "[File]");
    public static final String PUSH_CONTENT_LOCATION =
            RESOLVER.resolve(DisplayMessageResolver.KEY_PREVIEW_LOCATION, "[Location]");

    private MessageDisplayConstants() {
    }
}
