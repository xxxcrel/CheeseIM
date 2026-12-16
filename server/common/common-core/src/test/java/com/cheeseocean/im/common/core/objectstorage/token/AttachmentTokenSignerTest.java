package com.cheeseocean.im.common.core.objectstorage.token;

import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageErrorCode;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AttachmentTokenSignerTest {

    private static final String SECRET_V1 = "cheeseim-attachment-token-secret-v1-32bytes-min";
    private static final String SECRET_V2 = "cheeseim-attachment-token-secret-v2-32bytes-min";

    @Test
    void shouldIssueAndVerifyForSendWithTenantNormalization() {
        AttachmentTokenProperties props = new AttachmentTokenProperties();
        props.setSecret(SECRET_V1);
        AttachmentTokenSigner signer = new AttachmentTokenSigner(props);

        String token = signer.issue("med-001", "alice", null, ContentType.IMAGE);
        AttachmentTokenClaims claims = signer.verifyForSend(token, "alice", "med-001", ContentType.IMAGE);

        assertThat(claims.mediaId()).isEqualTo("med-001");
        assertThat(claims.ownerId()).isEqualTo("alice");
        assertThat(claims.tenantId()).isEqualTo(AttachmentTokenSigner.DEFAULT_TENANT_ID);
        assertThat(claims.contentType()).isEqualTo(ContentType.IMAGE.getCode());
        assertThat(claims.expiresAtMs()).isGreaterThan(claims.issuedAtMs());
    }

    @Test
    void shouldSupportDualSecretRotationWithoutRejectingPreviousKey() {
        AttachmentTokenProperties oldProps = new AttachmentTokenProperties();
        oldProps.setSecret(SECRET_V1);
        AttachmentTokenSigner oldSigner = new AttachmentTokenSigner(oldProps);
        String oldToken = oldSigner.issue("med-rot", "bob", "tenant-a", ContentType.FILE);

        AttachmentTokenProperties rotatedProps = new AttachmentTokenProperties();
        rotatedProps.setSecret(SECRET_V2);
        rotatedProps.setPreviousSecret(SECRET_V1);
        AttachmentTokenSigner rotatedSigner = new AttachmentTokenSigner(rotatedProps);

        AttachmentTokenClaims claims = rotatedSigner.verifyForSend(oldToken, "bob", "med-rot", ContentType.FILE);
        assertThat(claims.tenantId()).isEqualTo("tenant-a");
        assertThat(claims.mediaId()).isEqualTo("med-rot");
    }

    @Test
    void shouldRejectMismatchedOwnerMediaTypeOrNonAttachmentType() {
        AttachmentTokenProperties props = new AttachmentTokenProperties();
        props.setSecret(SECRET_V1);
        AttachmentTokenSigner signer = new AttachmentTokenSigner(props);

        assertThatThrownBy(() -> signer.issue("med-text", "alice", null, ContentType.TEXT))
                .isInstanceOf(ObjectStorageException.class)
                .extracting(ex -> ((ObjectStorageException) ex).getErrorCode())
                .isEqualTo(ObjectStorageErrorCode.INVALID_ARGUMENT);

        String token = signer.issue("med-002", "alice", null, ContentType.IMAGE);

        assertThatThrownBy(() -> signer.verifyForSend(token, "bob", "med-002", ContentType.IMAGE))
                .isInstanceOf(ObjectStorageException.class)
                .extracting(ex -> ((ObjectStorageException) ex).getErrorCode())
                .isEqualTo(ObjectStorageErrorCode.INVALID_TOKEN);

        assertThatThrownBy(() -> signer.verifyForSend(token, "alice", "med-999", ContentType.IMAGE))
                .isInstanceOf(ObjectStorageException.class)
                .extracting(ex -> ((ObjectStorageException) ex).getErrorCode())
                .isEqualTo(ObjectStorageErrorCode.INVALID_TOKEN);

        assertThatThrownBy(() -> signer.verifyForSend(token, "alice", "med-002", ContentType.FILE))
                .isInstanceOf(ObjectStorageException.class)
                .extracting(ex -> ((ObjectStorageException) ex).getErrorCode())
                .isEqualTo(ObjectStorageErrorCode.INVALID_TOKEN);

        assertThatThrownBy(() -> signer.parseAndVerify(token + "tampered"))
                .isInstanceOf(ObjectStorageException.class)
                .extracting(ex -> ((ObjectStorageException) ex).getErrorCode())
                .isEqualTo(ObjectStorageErrorCode.INVALID_TOKEN);
    }

    @Test
    void shouldFailClosedWhenSecretIsUnconfigured() {
        AttachmentTokenSigner signer = new AttachmentTokenSigner(new AttachmentTokenProperties());
        assertThat(signer.isConfigured()).isFalse();

        assertThatThrownBy(() -> signer.parseAndVerify("any-token"))
                .isInstanceOf(ObjectStorageException.class)
                .extracting(ex -> ((ObjectStorageException) ex).getErrorCode())
                .isEqualTo(ObjectStorageErrorCode.INVALID_TOKEN);
    }
}
