package com.cheeseocean.im.common.core.enums;

import com.cheeseocean.im.common.api.enums.ContentType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * @author xxxcrel
 */
class ContentTypeTest {

    @Test
    void fromCodeShouldResolveKnownContentType() {
        assertEquals(ContentType.TEXT, ContentType.fromCode(ContentType.TEXT.getCode()));
        assertEquals(ContentType.REVOKE_NOTIFY, ContentType.fromCode(ContentType.REVOKE_NOTIFY.getCode()));
    }

    @Test
    void fromCodeShouldRejectUnknownContentType() {
        assertThrows(IllegalArgumentException.class, () -> ContentType.fromCode(2004));
        assertThrows(IllegalArgumentException.class, () -> ContentType.fromCode(4002));
        assertThrows(IllegalArgumentException.class, () -> ContentType.fromCode(999999));
    }
}
