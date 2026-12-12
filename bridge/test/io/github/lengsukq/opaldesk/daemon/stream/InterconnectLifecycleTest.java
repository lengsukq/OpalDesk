package io.github.lengsukq.opaldesk.daemon.stream;

import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;

public class InterconnectLifecycleTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void pullHoldsBudgetUntilMatchingFinalReceipt() throws Exception {
        RemoteFileManager manager = new RemoteFileManager();
        RemoteFileManager.PullLease lease = manager.acquirePull(1, 77, "peer");
        assertNotNull(lease);
        manager.completePull(1, 77);
        assertNull(manager.acquireUpload(1, 78, "peer"));
        CountDownLatch end = new CountDownLatch(1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            OpalCastProtocol.FileOpRequestMsg request = new OpalCastProtocol.FileOpRequestMsg(10, "pull",
                    "/sdcard/test.txt", "", 77, 0);
            var future = worker.submit(() -> {
                try {
                    return manager.pullSource(request, request.path, "test.txt", 3,
                            () -> new ByteArrayInputStream(new byte[]{1, 2, 3}), () -> true,
                            response -> assertTrue(response.ok), chunk -> {
                                end.countDown(); return true;
                            }, () -> false, lease);
                } finally { manager.releasePull(lease); }
            });
            assertTrue(end.await(2, TimeUnit.SECONDS));
            manager.completePull(2, 77);
            manager.completePull(1, 78);
            assertFalse(future.isDone());
            assertNull(manager.acquireUpload(2, 78, "peer"));
            manager.completePull(1, 77);
            assertTrue(future.get(2, TimeUnit.SECONDS).ok);
            assertNotNull(manager.acquireUpload(2, 78, "peer"));
        } finally { manager.cancelAllPulls(); worker.shutdownNow(); }
    }

    @Test public void abandonedAndIdleUploadCannotKeepHostBudget() throws Exception {
        File dir = tmp.newFolder();
        RemoteFileManager manager = new RemoteFileManager();
        List<Integer> statuses = new ArrayList<>();
        FileTransferReceiver receiver = new FileTransferReceiver((id, status, message) -> statuses.add(status), dir, false);
        receiver.bindSessionBudget(manager, 1, "peer");
        String descriptor = String.format("%064x", 892831) + ":3:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        OpalCastProtocol.FileOpRequestMsg request = new OpalCastProtocol.FileOpRequestMsg(1, "upload_prepare",
                "file.txt", descriptor, 101, 0);
        assertTrue(receiver.registerPreparation(request));
        receiver.handleFileTransferChunk(new OpalCastProtocol.FileTransferChunkMsg(101,
                OpalCastProtocol.FILE_FLAG_ABORT, null, 0, null));
        assertFalse(receiver.prepareRegisteredUpload(request).ok);
        assertTrue(receiver.registerPreparation(request));
        assertTrue(receiver.prepareRegisteredUpload(request).ok);
        assertNull(manager.acquirePull(2, 102, "peer"));
        receiver.expireIdleUploads(System.nanoTime(), 0);
        assertEquals(Integer.valueOf(OpalCastProtocol.FILE_ACK_ERR), statuses.get(statuses.size() - 1));
        RemoteFileManager.PullLease pull = manager.acquirePull(2, 102, "peer");
        assertNotNull(pull);
        manager.releasePull(pull);
        assertTrue(receiver.prepareResumableUpload(request).ok);
        receiver.onSessionEnded();
    }

    @Test public void productionOrdinaryStartRejectedAndRolePolicyIsExplicit() throws Exception {
        List<Integer> statuses = new ArrayList<>();
        FileTransferReceiver receiver = new FileTransferReceiver((id, status, message) -> statuses.add(status), tmp.newFolder(), false);
        receiver.bindSessionBudget(new RemoteFileManager(), 1, "peer");
        receiver.handleFileTransferChunk(new OpalCastProtocol.FileTransferChunkMsg(3,
                OpalCastProtocol.FILE_FLAG_START, "not-prepared.txt", 3, null));
        assertEquals(List.of(OpalCastProtocol.FILE_ACK_ERR), statuses);
        assertFalse(RemoteUplinkFrameDispatcher.permits("companion", OpalCastProtocol.TYPE_INPUT_TOUCH));
        assertFalse(RemoteUplinkFrameDispatcher.permits("companion", OpalCastProtocol.TYPE_WINDOW_ACTION));
        assertTrue(RemoteUplinkFrameDispatcher.permits("companion", OpalCastProtocol.TYPE_FILE_OP_REQUEST));
        assertFalse(RemoteUplinkFrameDispatcher.permits("app_catalog", OpalCastProtocol.TYPE_FILE_OP_REQUEST));
        assertTrue(RemoteUplinkFrameDispatcher.permits("app_catalog", OpalCastProtocol.TYPE_LIST_APPS));
        assertTrue(RemoteUplinkFrameDispatcher.permits("desktop", OpalCastProtocol.TYPE_INPUT_TOUCH));
        receiver.onSessionEnded();
    }
}
