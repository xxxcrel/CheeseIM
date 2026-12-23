package com.cheeseocean.im.postoffice.delivery;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchResult;
import com.cheeseocean.im.common.api.enums.DispatchResultCode;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.dedup.DeliveryDedupStore;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link DeliveryWriteFinalizer} 单元测试，覆盖写回执异步收口、超时待决与后置提交/释放。
 *
 * @author xxxcrel
 */
class DeliveryWriteFinalizerTest {

    @Test
    void finalizeWhenCompleteShouldCommitOnSuccessAndAbortOnFailure() {
        ConnectionManager connectionManager = mock(ConnectionManager.class);
        DeliveryWriteFinalizer finalizer = new DeliveryWriteFinalizer(connectionManager, new ServerProperties());
        EmbeddedChannel channel = new EmbeddedChannel();

        DeliveryDedupStore.Claim okClaim = DeliveryDedupStore.Claim.acquired("k1", "tok1");
        when(connectionManager.commitDelivery(okClaim)).thenReturn(true);
        DefaultChannelPromise okPromise = new DefaultChannelPromise(channel);
        finalizer.finalizeWhenComplete(okPromise, okClaim);
        okPromise.setSuccess();
        verify(connectionManager, timeout(2000)).commitDelivery(okClaim);

        DeliveryDedupStore.Claim failClaim = DeliveryDedupStore.Claim.acquired("k2", "tok2");
        when(connectionManager.abortDelivery(failClaim)).thenReturn(true);
        DefaultChannelPromise failPromise = new DefaultChannelPromise(channel);
        finalizer.finalizeWhenComplete(failPromise, failClaim);
        failPromise.setFailure(new RuntimeException("write error"));
        verify(connectionManager, timeout(2000)).abortDelivery(failClaim);

        finalizer.shutdown();
        channel.close();
    }

    @Test
    void awaitAndFinalizeAsyncShouldHandleAsyncCommitFailureAndAbortPaths() throws Exception {
        ConnectionManager connectionManager = mock(ConnectionManager.class);
        DeliveryWriteFinalizer finalizer = new DeliveryWriteFinalizer(connectionManager, new ServerProperties());
        EmbeddedChannel channel = new EmbeddedChannel();

        DeliveryDedupStore.Claim okClaim = DeliveryDedupStore.Claim.acquired("k-ok", "t1");
        when(connectionManager.commitDeliveryAsync(okClaim))
                .thenReturn(CompletableFuture.completedFuture(true));
        DefaultChannelPromise okPromise = new DefaultChannelPromise(channel);
        CompletableFuture<DispatchResult> okResultFuture =
                finalizer.awaitAndFinalizeAsync(okPromise, okClaim, "conn-1", 2000);
        okPromise.setSuccess();
        DispatchResult okResult = okResultFuture.get(2, TimeUnit.SECONDS);
        assertTrue(okResult.isSuccess());
        assertEquals(DispatchResultCode.OK.getCode(), okResult.getCode());

        DeliveryDedupStore.Claim commitFailClaim = DeliveryDedupStore.Claim.acquired("k-fail", "t2");
        when(connectionManager.commitDeliveryAsync(commitFailClaim))
                .thenReturn(CompletableFuture.completedFuture(false));
        DefaultChannelPromise commitFailPromise = new DefaultChannelPromise(channel);
        CompletableFuture<DispatchResult> commitFailFuture =
                finalizer.awaitAndFinalizeAsync(commitFailPromise, commitFailClaim, "conn-2", 2000);
        commitFailPromise.setSuccess();
        DispatchResult commitFailResult = commitFailFuture.get(2, TimeUnit.SECONDS);
        assertFalse(commitFailResult.isSuccess());
        assertEquals(DispatchResultCode.DEDUP_COMMIT_FAILED.getCode(), commitFailResult.getCode());

        DeliveryDedupStore.Claim writeFailClaim = DeliveryDedupStore.Claim.acquired("k-err", "t3");
        when(connectionManager.abortDeliveryAsync(writeFailClaim))
                .thenReturn(CompletableFuture.completedFuture(true));
        DefaultChannelPromise writeFailPromise = new DefaultChannelPromise(channel);
        CompletableFuture<DispatchResult> writeFailFuture =
                finalizer.awaitAndFinalizeAsync(writeFailPromise, writeFailClaim, "conn-3", 2000);
        writeFailPromise.setFailure(new IllegalStateException("broken pipe"));
        DispatchResult writeFailResult = writeFailFuture.get(2, TimeUnit.SECONDS);
        assertFalse(writeFailResult.isSuccess());
        assertEquals(DispatchResultCode.SEND_FAILED.getCode(), writeFailResult.getCode());

        finalizer.shutdown();
        channel.close();
    }

    @Test
    void awaitAndFinalizeAsyncShouldReturnWritePendingOnTimeoutAndCommitLate() throws Exception {
        ConnectionManager connectionManager = mock(ConnectionManager.class);
        DeliveryWriteFinalizer finalizer = new DeliveryWriteFinalizer(connectionManager, new ServerProperties());
        EmbeddedChannel channel = new EmbeddedChannel();

        DeliveryDedupStore.Claim lateClaim = DeliveryDedupStore.Claim.acquired("k-late", "t4");
        when(connectionManager.commitDeliveryAsync(lateClaim))
                .thenReturn(CompletableFuture.completedFuture(true));
        DefaultChannelPromise latePromise = new DefaultChannelPromise(channel);
        CompletableFuture<DispatchResult> future =
                finalizer.awaitAndFinalizeAsync(latePromise, lateClaim, "conn-late", 10);

        Thread.sleep(30);
        channel.runPendingTasks();

        DispatchResult pending = future.get(2, TimeUnit.SECONDS);
        assertFalse(pending.isSuccess());
        assertEquals(DispatchResultCode.WRITE_PENDING.getCode(), pending.getCode());

        latePromise.setSuccess();
        verify(connectionManager, timeout(2000)).commitDeliveryAsync(lateClaim);

        finalizer.shutdown();
        channel.close();
    }
}
