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
    void fromCodeShouldResolveReadReceiptContentType() {
        assertEquals(ContentType.READ_RECEIPT, ContentType.fromCode(ContentType.READ_RECEIPT.getCode()));
    }

    @Test
    void fromCodeShouldRejectUnknownContentType() {
        assertThrows(IllegalArgumentException.class, () -> ContentType.fromCode(999999));
    }
}
