package replicant.server.transport;

import static org.mockito.Mockito.*;
import static org.testng.Assert.*;

import java.io.IOException;
import java.io.Serializable;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import javax.json.Json;
import javax.json.JsonObject;
import javax.websocket.CloseReason;
import javax.websocket.RemoteEndpoint;
import javax.websocket.Session;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;
import replicant.server.ChangeSet;
import replicant.server.DatasetAddress;
import replicant.server.DatasetAddressCandidate;
import replicant.server.DatasetAddressTemplate;
import replicant.server.EntityChange;
import replicant.server.EntityChangeCandidate;
import replicant.server.ServerConstants;
import replicant.server.SubscriptionChange;
import replicant.server.SubscriptionDependencyCandidate;
import replicant.server.ee.RegistryUtil;
import replicant.server.runtime.EntityChangeCandidateCacheUtil;
import replicant.server.runtime.TransactionSynchronizationRegistryUtil;

public class ReplicantSessionManagerImplTest {
    @Test
    public void disconnectedPingDoesNotPreventRetryOfRejectedCleanup() throws IOException {
        final var manager = new ReplicantSessionManagerImpl();
        final var disconnecting = mock(Session.class);
        when(disconnecting.getId()).thenReturn("disconnecting");
        when(disconnecting.isOpen()).thenReturn(true);
        final var remote = mock(RemoteEndpoint.Basic.class);
        when(disconnecting.getBasicRemote()).thenReturn(remote);
        doThrow(new RuntimeException("Disconnected")).when(remote).sendPing(any());
        manager.createSession(disconnecting, mock(ReplicantSessionAuthorization.class), ReplicantSession::close);

        final var socket = mock(Session.class);
        when(socket.getId()).thenReturn("retired");
        when(socket.isOpen()).thenReturn(true);
        when(socket.getAsyncRemote()).thenThrow(new IllegalStateException());
        final var attempts = new AtomicInteger();
        final var session = manager.createSession(socket, mock(ReplicantSessionAuthorization.class), failed -> {
            if (1 == attempts.incrementAndGet()) {
                throw new RejectedExecutionException();
            }
            failed.close();
        });
        assertFalse(session.sendText("first"));
        assertFalse(session.isOpen());
        verify(socket, never()).close();

        manager.pingSessions();
        manager.pingSessions();

        verify(remote, times(2)).sendPing(any());
        verify(socket).close();
        assertFalse(session.isOpen());
    }

    @Test
    public void blockedPingAllowsRegistryReadsCreationAndRemoval()
            throws ExecutionException, IOException, InterruptedException, TimeoutException {
        final var manager = new ReplicantSessionManagerImpl();
        final var webSocket = mock(Session.class);
        final var remote = mock(RemoteEndpoint.Basic.class);
        when(webSocket.getId()).thenReturn("ping-session");
        when(webSocket.isOpen()).thenReturn(true);
        when(webSocket.getBasicRemote()).thenReturn(remote);
        final var session =
                manager.createSession(webSocket, mock(ReplicantSessionAuthorization.class), ReplicantSession::close);
        final var pingStarted = new CountDownLatch(1);
        final var releasePing = new CountDownLatch(1);
        doAnswer(invocation -> {
                    pingStarted.countDown();
                    assertTrue(releasePing.await(10, TimeUnit.SECONDS));
                    return null;
                })
                .when(remote)
                .sendPing(any());
        final var newRemote = mock(RemoteEndpoint.Basic.class);
        final var pool = Executors.newFixedThreadPool(2);
        try {
            final var ping = pool.submit(() -> {
                manager.pingSessions();
            });
            assertTrue(pingStarted.await(5, TimeUnit.SECONDS));
            final var registryWork = pool.submit(() -> {
                assertSame(manager.getSession("ping-session"), session);
                final var newWebSocket = mock(Session.class);
                when(newWebSocket.getId()).thenReturn("new-session");
                when(newWebSocket.isOpen()).thenReturn(true);
                when(newWebSocket.getBasicRemote()).thenReturn(newRemote);
                final var created = manager.createSession(
                        newWebSocket, mock(ReplicantSessionAuthorization.class), ReplicantSession::close);
                manager.invalidateSession(session);
                assertNull(manager.getSession("ping-session"));
                return created;
            });
            final var newSession = registryWork.get(5, TimeUnit.SECONDS);
            assertSame(manager.getSession("new-session"), newSession);
            releasePing.countDown();
            ping.get(5, TimeUnit.SECONDS);
            verify(remote).sendPing(any());
            verify(newRemote, never()).sendPing(any());
        } finally {
            releasePing.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @DataProvider
    public Object[][] interruptedLockHoldCounts() {
        return new Object[][] {{0}, {1}};
    }

    @Test(dataProvider = "interruptedLockHoldCounts")
    public void interruptedRequestPreservesExistingLockHolds(final int initialHolds)
            throws IllegalAccessException, InvocationTargetException, NoSuchMethodException, IOException {
        final var webSocket = mock(Session.class);
        when(webSocket.isOpen()).thenReturn(true);
        final var session = new ReplicantSession(webSocket);
        final var lock = session.getLock();
        for (var i = 0; i < initialHolds; i++) {
            lock.lock();
        }
        Thread.currentThread().interrupt();
        try {
            invokeInterruptedRequest(session);
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(lock.getHoldCount(), initialHolds);
            verify(webSocket).close(any(CloseReason.class));
        } finally {
            Thread.interrupted();
            while (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    @Test
    public void interruptedWaitingRequestDoesNotUnlockAnotherThreadsHold()
            throws ExecutionException, IOException, InterruptedException, TimeoutException {
        final var webSocket = mock(Session.class);
        when(webSocket.isOpen()).thenReturn(true);
        final var session = new ReplicantSession(webSocket);
        final var lock = session.getLock();
        final var worker = new AtomicReference<Thread>();
        final var started = new CountDownLatch(1);
        final var pool = Executors.newSingleThreadExecutor();
        lock.lock();
        try {
            final var request = pool.submit(() -> {
                worker.set(Thread.currentThread());
                started.countDown();
                invokeInterruptedRequest(session);
                assertTrue(Thread.currentThread().isInterrupted());
                return null;
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!lock.hasQueuedThread(worker.get())) {
                assertTrue(System.nanoTime() < deadline, "Request did not wait for the connection lock");
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
            worker.get().interrupt();
            request.get(5, TimeUnit.SECONDS);
            assertEquals(lock.getHoldCount(), 1);
            verify(webSocket).close(any(CloseReason.class));
        } finally {
            lock.unlock();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private static void invokeInterruptedRequest(final ReplicantSession session)
            throws IllegalAccessException, InvocationTargetException, NoSuchMethodException {
        final var method = ReplicantSessionManagerImpl.class.getDeclaredMethod(
                "sessionLockingRequest", String.class, ReplicantSession.class, Integer.class, Runnable.class);
        method.setAccessible(true);
        method.invoke(new ReplicantSessionManagerImpl(), "InterruptedTest", session, null, (Runnable)
                () -> fail("Interrupted request executed its body"));
    }

    @BeforeMethod
    public void setup() {
        RegistryUtil.bind();
    }

    @AfterMethod
    public void clearContext() {
        RegistryUtil.unbind();
    }

    @Test
    public void sendChangeSet_invalidAuthorizationDoesNotProcessPacket() throws Exception {
        final var authorization = mock(ReplicantSessionAuthorization.class);
        when(authorization.runIfValid(any())).thenReturn(false);
        final var session = new ReplicantSession(mock(Session.class), authorization, ReplicantSession::close);
        final var manager = new ReplicantSessionManagerImpl();
        final var packet = new Packet(false, null, null, null, List.of(), new ChangeSet());

        assertFalse(manager.sendChangeSet(session, packet));

        verify(authorization).runIfValid(any());
    }

    @Test
    public void sendChangeSet_filterRemovalProducesReplicaRemovalEntityChange() {
        final var dataset = new Dataset(
                0, "Filtered", null, Dataset.FilterMode.IMPLICIT, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var serverAdapter = new TestReplicantServerAdapter(new SystemSchema("Test", dataset));
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));

        final var webSocketSession = mock(Session.class);
        final var remote = mock(RemoteEndpoint.Async.class);
        when(webSocketSession.getId()).thenReturn("session-1");
        when(webSocketSession.isOpen()).thenReturn(true);
        when(webSocketSession.getAsyncRemote()).thenReturn(remote);
        when(remote.sendText(anyString())).thenReturn(CompletableFuture.completedFuture(null));
        final var session = new ReplicantSession(webSocketSession);

        final var datasetAddress = DatasetAddress.of(0);
        final var entityChangeCandidate =
                new EntityChangeCandidate(101, 2, 0L, typeRouting("Filtered"), attributes(101), null);
        final var changeSet = new ChangeSet();
        final var packet = new Packet(false, null, null, null, List.of(entityChangeCandidate), changeSet);

        session.getLock().lock();
        try {
            session.createSubscription(datasetAddress, SubscriptionMode.EXPLICIT);
            serverAdapter.removeFilterEntityChangeCandidateAtDatasetAddress(datasetAddress);

            assertTrue(manager.sendChangeSet(session, packet));
        } finally {
            session.getLock().unlock();
        }

        assertEquals(1, changeSet.getEntityChanges().size());
        final var entityChange = changeSet.getEntityChanges().iterator().next();
        assertEquals(Set.of(datasetAddress), entityChange.getDatasetAddresses());
        assertTrue(entityChange.getEntityChangeCandidate().isDelete());
    }

    @Test
    public void sendChangeSet_datasetCacheEntryReferenceRequiresCurrentSubscription() throws Exception {
        final var dataset = new Dataset(
                0, "Cacheable", null, Dataset.FilterMode.UNFILTERED, null, false, true, Dataset.Visibility.UNIVERSAL);
        final var serverAdapter = new TestReplicantServerAdapter(new SystemSchema("Test", dataset));
        final var manager = new ReplicantSessionManagerImpl();
        setField(manager, "_serverAdapter", serverAdapter);

        final var webSocketSession = mock(Session.class);
        final var remote = mock(RemoteEndpoint.Async.class);
        when(webSocketSession.getId()).thenReturn("session-1");
        when(webSocketSession.isOpen()).thenReturn(true);
        when(webSocketSession.getAsyncRemote()).thenReturn(remote);
        when(remote.sendText(anyString())).thenReturn(CompletableFuture.completedFuture(null));

        final var session = new ReplicantSession(webSocketSession);
        final var datasetAddress = DatasetAddress.of(0);
        final var packet = Packet.datasetCacheEntryReference(7, datasetAddress, "version-1");

        session.getLock().lock();
        try {
            assertFalse(manager.sendChangeSet(session, packet));
            verify(remote, never()).sendText(anyString());

            session.createSubscription(datasetAddress, SubscriptionMode.EXPLICIT);

            assertTrue(manager.sendChangeSet(session, packet));
        } finally {
            session.getLock().unlock();
        }

        verify(remote).sendText(contains("\"type\":\"use-dataset-cache-entry\""));
        assertEquals(serverAdapter.getPreSendChangeSets(), List.of(packet, packet));
    }

    @Test
    public void sendChangeSet_fixedKeyedLinkFollow_usesTargetDatasetKey() {
        final var sourceDataset = new Dataset(
                0, "Source", null, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var targetDataset = new Dataset(
                1,
                "Target",
                1,
                Dataset.FilterMode.PARAMETER_FILTERED,
                Dataset.FilterParameterMode.FIXED,
                true,
                false,
                Dataset.Visibility.UNIVERSAL);
        final var systemSchema = new SystemSchema("Test", sourceDataset, targetDataset);

        final var serverAdapter = new TestReplicantServerAdapter(systemSchema);
        final var manager = new ReplicantSessionManagerImpl();
        setField(manager, "_serverAdapter", serverAdapter);
        setField(manager, "_broker", mock(ReplicantMessageBroker.class));
        setField(manager, "_registry", TransactionSynchronizationRegistryUtil.lookup());

        final var webSocketSession = mock(Session.class);
        final var remote = mock(RemoteEndpoint.Async.class);
        when(webSocketSession.getId()).thenReturn("session-1");
        when(webSocketSession.isOpen()).thenReturn(true);
        when(webSocketSession.getAsyncRemote()).thenReturn(remote);
        when(remote.sendText(anyString())).thenReturn(CompletableFuture.completedFuture(null));

        final var session = new ReplicantSession(webSocketSession);

        final var sourceDatasetAddress = DatasetAddress.of(0);
        final var targetDatasetAddress = DatasetAddress.of(1, 7, "fi-7");
        final var subscriptionDependency =
                new SubscriptionDependencyCandidate(sourceDatasetAddress, targetDatasetAddress);

        final var routingKeys = new HashMap<String, Serializable>();
        routingKeys.put("Source", "present");
        final var attributes = new HashMap<String, Serializable>();
        attributes.put("ID", 1);
        final var entityChangeCandidate =
                new EntityChangeCandidate(1, 1, 0L, routingKeys, attributes, Set.of(subscriptionDependency));

        final var newFilterParameter = Json.createObjectBuilder().add("k", "v").build();
        final var packet = new Packet(false, null, null, null, List.of(entityChangeCandidate), new ChangeSet());

        session.getLock().lock();
        try {
            final var sourceSubscription = session.createSubscription(sourceDatasetAddress, SubscriptionMode.IMPLICIT);
            final var originalFilter =
                    Json.createObjectBuilder().add("old", "value").build();
            sourceSubscription.setFilterParameter(originalFilter);

            manager.sendChangeSet(session, packet);

            assertEquals(serverAdapter.getPreSendChangeSets(), List.of(packet));
            final var targetSubscription = Objects.requireNonNull(session.findSubscription(targetDatasetAddress));
            assertEquals(targetSubscription.getFilterParameter(), newFilterParameter);
            assertTrue(sourceSubscription.getOutwardSubscriptionDependencies().contains(targetDatasetAddress));
            assertTrue(targetSubscription.getInwardSubscriptionDependencies().contains(sourceDatasetAddress));
        } finally {
            session.getLock().unlock();
        }

        final var collectCalls = serverAdapter.getSubscriptionCollectionCalls();
        assertEquals(collectCalls.size(), 1);
        final var call = collectCalls.get(0);
        assertEquals(call.datasetAddresses(), List.of(targetDatasetAddress));
        assertEquals(call.filterParameter(), newFilterParameter);
        assertEquals(call.mode(), SubscriptionMode.IMPLICIT);
    }

    @Test
    public void sendChangeSet_datasetLinkTargetMustPermitDatasetLinkOrigin() throws Exception {
        final var sourceDataset = new Dataset(
                0, "Source", 1, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var targetDataset = new Dataset(
                1, "Target", 2, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.EXTERNAL);
        final var serverAdapter = createServerAdapter(new SystemSchema("Test", sourceDataset, targetDataset));
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));
        final var session = createOpenSession();
        final var sourceDatasetAddress = DatasetAddress.of(0, 1);
        final var targetDatasetAddress = DatasetAddress.of(1, 2);
        final var subscriptionDependency =
                new SubscriptionDependencyCandidate(sourceDatasetAddress, targetDatasetAddress);
        final var entityChangeCandidate = new EntityChangeCandidate(
                1, 1, 0L, instanceRouting("Source", 1), attributes(1), Set.of(subscriptionDependency));

        session.getLock().lock();
        try {
            session.createSubscription(sourceDatasetAddress, SubscriptionMode.EXPLICIT);
            manager.sendChangeSet(
                    session, new Packet(false, null, null, null, List.of(entityChangeCandidate), new ChangeSet()));
            assertNull(session.findSubscription(targetDatasetAddress));
            verify(session.getWebSocketSession()).close(any(javax.websocket.CloseReason.class));
        } finally {
            session.getLock().unlock();
        }
    }

    @Test
    public void sendChangeSet_deleteRemovesOnlyDeletedEntityOwnershipForSharedTarget() {
        final var sourceDataset = new Dataset(
                0, "Source", 1, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var targetDataset = new Dataset(
                1, "Target", null, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var systemSchema = new SystemSchema("Test", sourceDataset, targetDataset);
        final var serverAdapter = createServerAdapter(systemSchema);
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));

        final var webSocketSession = mock(Session.class);
        final var remote = mock(RemoteEndpoint.Async.class);
        when(webSocketSession.getId()).thenReturn("session-1");
        when(webSocketSession.isOpen()).thenReturn(true);
        when(webSocketSession.getAsyncRemote()).thenReturn(remote);
        when(remote.sendText(anyString())).thenReturn(CompletableFuture.completedFuture(null));
        final var session = new ReplicantSession(webSocketSession);

        final var sourceDatasetAddress = DatasetAddress.of(0, 10);
        final var targetDatasetAddress = DatasetAddress.of(1);
        final var subscriptionDependency =
                new SubscriptionDependencyCandidate(sourceDatasetAddress, targetDatasetAddress);
        final var routingKeys = new HashMap<String, Serializable>();
        routingKeys.put("Source", new ArrayList<>(List.of(10)));
        final var attributesA = new HashMap<String, Serializable>();
        final var attributesB = new HashMap<String, Serializable>();
        attributesA.put("ID", 100);
        attributesB.put("ID", 101);

        final var updateA =
                new EntityChangeCandidate(100, 2, 0L, routingKeys, attributesA, Set.of(subscriptionDependency));
        final var updateB =
                new EntityChangeCandidate(101, 2, 0L, routingKeys, attributesB, Set.of(subscriptionDependency));
        final var deleteA = new EntityChangeCandidate(100, 2, 1L, routingKeys, null, null);

        session.getLock().lock();
        try {
            final var sourceSubscription = session.createSubscription(sourceDatasetAddress, SubscriptionMode.IMPLICIT);
            sourceSubscription.setMode(SubscriptionMode.EXPLICIT);

            manager.sendChangeSet(
                    session, new Packet(false, null, null, null, List.of(updateA, updateB), new ChangeSet()));

            assertNotNull(session.findSubscription(targetDatasetAddress));
            assertEquals(
                    sourceSubscription.getOwnedOutwardSubscriptionDependencies(
                            SubscriptionDependencyOwner.entity(2, 100)),
                    Set.of(targetDatasetAddress));
            assertEquals(
                    sourceSubscription.getOwnedOutwardSubscriptionDependencies(
                            SubscriptionDependencyOwner.entity(2, 101)),
                    Set.of(targetDatasetAddress));

            manager.sendChangeSet(session, new Packet(false, null, null, null, List.of(deleteA), new ChangeSet()));

            final var targetSubscription = Objects.requireNonNull(session.findSubscription(targetDatasetAddress));
            assertTrue(sourceSubscription.getOutwardSubscriptionDependencies().contains(targetDatasetAddress));
            assertTrue(targetSubscription.getInwardSubscriptionDependencies().contains(sourceDatasetAddress));
            assertTrue(sourceSubscription
                    .getOwnedOutwardSubscriptionDependencies(SubscriptionDependencyOwner.entity(2, 100))
                    .isEmpty());
            assertEquals(
                    sourceSubscription.getOwnedOutwardSubscriptionDependencies(
                            SubscriptionDependencyOwner.entity(2, 101)),
                    Set.of(targetDatasetAddress));
        } finally {
            session.getLock().unlock();
        }
    }

    @Test
    public void sendChangeSet_sameTargetReplacementFromEntityChangeCandidate_preservesWithoutTargetReload() {
        final var sourceDataset = new Dataset(
                0, "Source", 1, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var targetDataset = new Dataset(
                1, "Target", null, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var systemSchema = new SystemSchema("Test", sourceDataset, targetDataset);
        final var serverAdapter = createServerAdapter(systemSchema);
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));
        final var session = createOpenSession();

        final var sourceDatasetAddress = DatasetAddress.of(0, 10);
        final var targetDatasetAddress = DatasetAddress.of(1);
        final var oldOwner = SubscriptionDependencyOwner.entity(2, 100);
        final var newOwner = SubscriptionDependencyOwner.entity(2, 101);
        final var subscriptionDependency =
                new SubscriptionDependencyCandidate(sourceDatasetAddress, targetDatasetAddress);
        final var updateNew = new EntityChangeCandidate(
                101, 2, 0L, instanceRouting("Source", 10), attributes(101), Set.of(subscriptionDependency));
        final var deleteOld = new EntityChangeCandidate(100, 2, 1L, instanceRouting("Source", 10), null, null);

        session.getLock().lock();
        try {
            final var sourceSubscription = session.createSubscription(sourceDatasetAddress, SubscriptionMode.IMPLICIT);
            sourceSubscription.setMode(SubscriptionMode.EXPLICIT);
            session.createSubscription(targetDatasetAddress, SubscriptionMode.IMPLICIT);
            session.recordEntityScopedSubscriptionDependency(sourceDatasetAddress, targetDatasetAddress, 2, 100);

            manager.sendChangeSet(
                    session, new Packet(false, null, null, null, List.of(deleteOld, updateNew), new ChangeSet()));

            final var targetSubscription = Objects.requireNonNull(session.findSubscription(targetDatasetAddress));
            assertTrue(sourceSubscription
                    .getOwnedOutwardSubscriptionDependencies(oldOwner)
                    .isEmpty());
            assertEquals(
                    sourceSubscription.getOwnedOutwardSubscriptionDependencies(newOwner), Set.of(targetDatasetAddress));
            assertTrue(sourceSubscription.getOutwardSubscriptionDependencies().contains(targetDatasetAddress));
            assertTrue(targetSubscription.getInwardSubscriptionDependencies().contains(sourceDatasetAddress));
        } finally {
            session.getLock().unlock();
        }

        assertTrue(serverAdapter.getSubscriptionCollectionCalls().isEmpty());
    }

    @Test
    public void sendChangeSet_sameTargetReplacementFromChangeSet_preservesWithoutTargetReload() {
        final var sourceDataset = new Dataset(
                0, "Source", 1, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var targetDataset = new Dataset(
                1, "Target", null, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var systemSchema = new SystemSchema("Test", sourceDataset, targetDataset);
        final var serverAdapter = createServerAdapter(systemSchema);
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));
        final var session = createOpenSession();

        final var sourceDatasetAddress = DatasetAddress.of(0, 10);
        final var targetDatasetAddress = DatasetAddress.of(1);
        final var oldOwner = SubscriptionDependencyOwner.entity(2, 100);
        final var newOwner = SubscriptionDependencyOwner.entity(2, 101);
        final var subscriptionDependency =
                new SubscriptionDependencyCandidate(sourceDatasetAddress, targetDatasetAddress);
        final var updateNew = new EntityChangeCandidate(
                101, 2, 0L, instanceRouting("Source", 10), attributes(101), Set.of(subscriptionDependency));
        final var deleteOld = new EntityChangeCandidate(100, 2, 1L, instanceRouting("Source", 10), null, null);
        final var changeSet = new ChangeSet();
        changeSet.merge(new EntityChange(updateNew, sourceDatasetAddress));

        session.getLock().lock();
        try {
            final var sourceSubscription = session.createSubscription(sourceDatasetAddress, SubscriptionMode.IMPLICIT);
            sourceSubscription.setMode(SubscriptionMode.EXPLICIT);
            session.createSubscription(targetDatasetAddress, SubscriptionMode.IMPLICIT);
            session.recordEntityScopedSubscriptionDependency(sourceDatasetAddress, targetDatasetAddress, 2, 100);

            manager.sendChangeSet(session, new Packet(false, null, null, null, List.of(deleteOld), changeSet));

            final var targetSubscription = Objects.requireNonNull(session.findSubscription(targetDatasetAddress));
            assertTrue(sourceSubscription
                    .getOwnedOutwardSubscriptionDependencies(oldOwner)
                    .isEmpty());
            assertEquals(
                    sourceSubscription.getOwnedOutwardSubscriptionDependencies(newOwner), Set.of(targetDatasetAddress));
            assertTrue(targetSubscription.getInwardSubscriptionDependencies().contains(sourceDatasetAddress));
        } finally {
            session.getLock().unlock();
        }

        assertTrue(serverAdapter.getSubscriptionCollectionCalls().isEmpty());
    }

    @Test
    public void sendChangeSet_newTargetReplacement_isCollectedByNormalExpansion() {
        final var sourceDataset = new Dataset(
                0, "Source", 1, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var targetDataset = new Dataset(
                1, "Target", 3, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var systemSchema = new SystemSchema("Test", sourceDataset, targetDataset);
        final var serverAdapter = createServerAdapter(systemSchema);
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));
        final var session = createOpenSession();

        final var sourceDatasetAddress = DatasetAddress.of(0, 10);
        final var oldTargetDatasetAddress = DatasetAddress.of(1, 20);
        final var newTargetDatasetAddress = DatasetAddress.of(1, 21);
        final var newOwner = SubscriptionDependencyOwner.entity(2, 101);
        final var subscriptionDependency =
                new SubscriptionDependencyCandidate(sourceDatasetAddress, newTargetDatasetAddress);
        final var updateNew = new EntityChangeCandidate(
                101, 2, 0L, instanceRouting("Source", 10), attributes(101), Set.of(subscriptionDependency));
        final var deleteOld = new EntityChangeCandidate(100, 2, 1L, instanceRouting("Source", 10), null, null);

        session.getLock().lock();
        try {
            final var sourceSubscription = session.createSubscription(sourceDatasetAddress, SubscriptionMode.IMPLICIT);
            sourceSubscription.setMode(SubscriptionMode.EXPLICIT);
            session.createSubscription(oldTargetDatasetAddress, SubscriptionMode.IMPLICIT);
            session.recordEntityScopedSubscriptionDependency(sourceDatasetAddress, oldTargetDatasetAddress, 2, 100);

            manager.sendChangeSet(
                    session, new Packet(false, null, null, null, List.of(deleteOld, updateNew), new ChangeSet()));

            assertNull(session.findSubscription(oldTargetDatasetAddress));
            final var newTargetEntry = Objects.requireNonNull(session.findSubscription(newTargetDatasetAddress));
            assertEquals(
                    sourceSubscription.getOwnedOutwardSubscriptionDependencies(newOwner),
                    Set.of(newTargetDatasetAddress));
            assertTrue(newTargetEntry.getInwardSubscriptionDependencies().contains(sourceDatasetAddress));
        } finally {
            session.getLock().unlock();
        }

        final var collectCalls = serverAdapter.getSubscriptionCollectionCalls();
        assertEquals(collectCalls.size(), 1);
        assertEquals(collectCalls.get(0).datasetAddresses(), List.of(newTargetDatasetAddress));
        assertNull(collectCalls.get(0).filterParameter());
        assertEquals(collectCalls.get(0).mode(), SubscriptionMode.IMPLICIT);
    }

    @Test
    public void sendChangeSet_filterMismatchReplacement_isCollectedWithNewFilterByNormalExpansion() {
        final var sourceDataset = new Dataset(
                0, "Source", 1, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var targetDataset = new Dataset(
                1,
                "Target",
                null,
                Dataset.FilterMode.PARAMETER_FILTERED,
                Dataset.FilterParameterMode.UPDATABLE,
                false,
                false,
                Dataset.Visibility.UNIVERSAL);
        final var systemSchema = new SystemSchema("Test", sourceDataset, targetDataset);
        final var serverAdapter = createServerAdapter(systemSchema);
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));
        final var session = createOpenSession();

        final var sourceDatasetAddress = DatasetAddress.of(0, 10);
        final var targetDatasetAddress = DatasetAddress.of(1);
        final var oldFilterParameter =
                Json.createObjectBuilder().add("parameter", "old").build();
        final var newFilterParameter =
                Json.createObjectBuilder().add("parameter", "new").build();
        final var newOwner = SubscriptionDependencyOwner.entity(2, 101);
        final var subscriptionDependency =
                new SubscriptionDependencyCandidate(sourceDatasetAddress, targetDatasetAddress, newFilterParameter);
        final var updateNew = new EntityChangeCandidate(
                101, 2, 0L, instanceRouting("Source", 10), attributes(101), Set.of(subscriptionDependency));
        final var deleteOld = new EntityChangeCandidate(100, 2, 1L, instanceRouting("Source", 10), null, null);

        session.getLock().lock();
        try {
            final var sourceSubscription = session.createSubscription(sourceDatasetAddress, SubscriptionMode.IMPLICIT);
            sourceSubscription.setMode(SubscriptionMode.EXPLICIT);
            final var targetSubscription = session.createSubscription(targetDatasetAddress, SubscriptionMode.IMPLICIT);
            targetSubscription.setFilterParameter(oldFilterParameter);
            session.recordEntityScopedSubscriptionDependency(sourceDatasetAddress, targetDatasetAddress, 2, 100);

            manager.sendChangeSet(
                    session, new Packet(false, null, null, null, List.of(deleteOld, updateNew), new ChangeSet()));

            final var reloadedTargetEntry = Objects.requireNonNull(session.findSubscription(targetDatasetAddress));
            assertEquals(reloadedTargetEntry.getFilterParameter(), newFilterParameter);
            assertEquals(
                    sourceSubscription.getOwnedOutwardSubscriptionDependencies(newOwner), Set.of(targetDatasetAddress));
        } finally {
            session.getLock().unlock();
        }

        final var collectCalls = serverAdapter.getSubscriptionCollectionCalls();
        assertEquals(collectCalls.size(), 1);
        assertEquals(collectCalls.get(0).datasetAddresses(), List.of(targetDatasetAddress));
        assertEquals(collectCalls.get(0).filterParameter(), newFilterParameter);
        assertEquals(collectCalls.get(0).mode(), SubscriptionMode.IMPLICIT);
    }

    @Test
    public void sendChangeSet_existingLinkedUpdatableFilterParameterRetainsTargetSubscription() {
        final var sourceDataset = new Dataset(
                0, "Source", 1, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var targetDataset = new Dataset(
                1,
                "Target",
                null,
                Dataset.FilterMode.PARAMETER_FILTERED,
                Dataset.FilterParameterMode.UPDATABLE,
                false,
                false,
                Dataset.Visibility.UNIVERSAL);
        final var serverAdapter = createServerAdapter(new SystemSchema("Test", sourceDataset, targetDataset));
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));
        final var session = createOpenSession();
        final var sourceDatasetAddress = DatasetAddress.of(0, 10);
        final var targetDatasetAddress = DatasetAddress.of(1);
        final var originalFilterParameter =
                Json.createObjectBuilder().add("parameter", "old").build();
        final var newFilterParameter =
                Json.createObjectBuilder().add("parameter", "new").build();
        final var owner = SubscriptionDependencyOwner.entity(2, 101);
        final var subscriptionDependency =
                new SubscriptionDependencyCandidate(sourceDatasetAddress, targetDatasetAddress, newFilterParameter);
        final var entityChangeCandidate = new EntityChangeCandidate(
                101, 2, 0L, instanceRouting("Source", 10), attributes(101), Set.of(subscriptionDependency));

        final Subscription originalTargetEntry;
        session.getLock().lock();
        try {
            final var sourceSubscription = session.createSubscription(sourceDatasetAddress, SubscriptionMode.IMPLICIT);
            sourceSubscription.setMode(SubscriptionMode.EXPLICIT);
            originalTargetEntry = session.createSubscription(targetDatasetAddress, SubscriptionMode.IMPLICIT);
            originalTargetEntry.setFilterParameter(originalFilterParameter);
            session.recordEntityScopedSubscriptionDependency(sourceDatasetAddress, targetDatasetAddress, 2, 101);

            manager.sendChangeSet(
                    session, new Packet(false, null, null, null, List.of(entityChangeCandidate), new ChangeSet()));

            assertSame(session.getSubscription(targetDatasetAddress), originalTargetEntry);
            assertEquals(originalTargetEntry.getFilterParameter(), newFilterParameter);
            assertEquals(
                    sourceSubscription.getOwnedOutwardSubscriptionDependencies(owner), Set.of(targetDatasetAddress));
        } finally {
            session.getLock().unlock();
        }

        assertEquals(
                serverAdapter.getFilterParameterChangeCalls(),
                List.of(new FilterParameterChangeCall(
                        List.of(targetDatasetAddress), originalFilterParameter, newFilterParameter)));
    }

    @Test
    public void sendChangeSet_existingLinkedFixedFilterParameterReplacesSubscription() throws Exception {
        final var sourceDataset = new Dataset(
                0, "Source", 1, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var targetDataset = new Dataset(
                1,
                "Target",
                null,
                Dataset.FilterMode.PARAMETER_FILTERED,
                Dataset.FilterParameterMode.FIXED,
                false,
                false,
                Dataset.Visibility.UNIVERSAL);
        final var serverAdapter = createServerAdapter(new SystemSchema("Test", sourceDataset, targetDataset));
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));
        final var session = createOpenSession();
        final var sourceDatasetAddress = DatasetAddress.of(0, 10);
        final var targetDatasetAddress = DatasetAddress.of(1);
        final var originalFilterParameter =
                Json.createObjectBuilder().add("parameter", "old").build();
        final var newFilterParameter =
                Json.createObjectBuilder().add("parameter", "new").build();
        final var subscriptionDependency =
                new SubscriptionDependencyCandidate(sourceDatasetAddress, targetDatasetAddress, newFilterParameter);
        final var entityChangeCandidate = new EntityChangeCandidate(
                101, 2, 0L, instanceRouting("Source", 10), attributes(101), Set.of(subscriptionDependency));

        session.getLock().lock();
        try {
            final var sourceSubscription = session.createSubscription(sourceDatasetAddress, SubscriptionMode.IMPLICIT);
            sourceSubscription.setMode(SubscriptionMode.EXPLICIT);
            final var originalTargetEntry = session.createSubscription(targetDatasetAddress, SubscriptionMode.IMPLICIT);
            originalTargetEntry.setFilterParameter(originalFilterParameter);
            session.recordEntityScopedSubscriptionDependency(sourceDatasetAddress, targetDatasetAddress, 2, 101);

            manager.sendChangeSet(
                    session, new Packet(false, null, null, null, List.of(entityChangeCandidate), new ChangeSet()));

            final var replacementTargetEntry = session.getSubscription(targetDatasetAddress);
            assertNotSame(replacementTargetEntry, originalTargetEntry);
            assertEquals(replacementTargetEntry.getFilterParameter(), newFilterParameter);
            assertEquals(
                    sourceSubscription.getOwnedOutwardSubscriptionDependencies(
                            SubscriptionDependencyOwner.entity(2, 101)),
                    Set.of(targetDatasetAddress));
        } finally {
            session.getLock().unlock();
        }
        verify(session.getWebSocketSession(), never()).close(any(javax.websocket.CloseReason.class));
        assertEquals(
                serverAdapter.getSubscriptionCollectionCalls(),
                List.of(new SubscriptionCollectionCall(
                        List.of(targetDatasetAddress), newFilterParameter, SubscriptionMode.IMPLICIT)));
        assertTrue(serverAdapter.getFilterParameterChangeCalls().isEmpty());
    }

    @Test
    public void sendChangeSet_existingLinkedFixedFilterParameterRejectsReplacementWhenTargetIsRetained()
            throws Exception {
        final var sourceDataset = new Dataset(
                0, "Source", 1, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var targetDataset = new Dataset(
                1,
                "Target",
                null,
                Dataset.FilterMode.PARAMETER_FILTERED,
                Dataset.FilterParameterMode.FIXED,
                false,
                false,
                Dataset.Visibility.UNIVERSAL);
        final var serverAdapter = createServerAdapter(new SystemSchema("Test", sourceDataset, targetDataset));
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));
        final var session = createOpenSession();
        final var sourceDatasetAddress = DatasetAddress.of(0, 10);
        final var targetDatasetAddress = DatasetAddress.of(1);
        final var originalFilterParameter =
                Json.createObjectBuilder().add("parameter", "old").build();
        final var newFilterParameter =
                Json.createObjectBuilder().add("parameter", "new").build();
        final var subscriptionDependency =
                new SubscriptionDependencyCandidate(sourceDatasetAddress, targetDatasetAddress, newFilterParameter);
        final var entityChangeCandidate = new EntityChangeCandidate(
                101, 2, 0L, instanceRouting("Source", 10), attributes(101), Set.of(subscriptionDependency));

        session.getLock().lock();
        try {
            final var sourceSubscription = session.createSubscription(sourceDatasetAddress, SubscriptionMode.IMPLICIT);
            sourceSubscription.setMode(SubscriptionMode.EXPLICIT);
            final var targetSubscription = session.createSubscription(targetDatasetAddress, SubscriptionMode.IMPLICIT);
            targetSubscription.setMode(SubscriptionMode.EXPLICIT);
            targetSubscription.setFilterParameter(originalFilterParameter);
            session.recordEntityScopedSubscriptionDependency(sourceDatasetAddress, targetDatasetAddress, 2, 101);

            manager.sendChangeSet(
                    session, new Packet(false, null, null, null, List.of(entityChangeCandidate), new ChangeSet()));

            assertSame(session.getSubscription(targetDatasetAddress), targetSubscription);
            assertEquals(targetSubscription.getFilterParameter(), originalFilterParameter);
        } finally {
            session.getLock().unlock();
        }
        verify(session.getWebSocketSession()).close(any(javax.websocket.CloseReason.class));
        assertTrue(serverAdapter.getSubscriptionCollectionCalls().isEmpty());
        assertTrue(serverAdapter.getFilterParameterChangeCalls().isEmpty());
    }

    @Test
    public void sendChangeSet_filteredOutSourceRoute_isNotPreserved() {
        final var sourceDataset = new Dataset(
                0,
                "Source",
                1,
                Dataset.FilterMode.PARAMETER_FILTERED,
                Dataset.FilterParameterMode.FIXED,
                true,
                false,
                Dataset.Visibility.UNIVERSAL);
        final var targetDataset = new Dataset(
                1, "Target", null, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var systemSchema = new SystemSchema("Test", sourceDataset, targetDataset);
        final var serverAdapter = createServerAdapter(systemSchema);
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));
        final var session = createOpenSession();

        final var includedSourceDatasetAddress = DatasetAddress.of(0, 10, "included");
        final var excludedSourceDatasetAddress = DatasetAddress.of(0, 10, "excluded");
        final var targetDatasetAddress = DatasetAddress.of(1);
        final var oldOwner = SubscriptionDependencyOwner.entity(2, 100);
        final var newOwner = SubscriptionDependencyOwner.entity(2, 101);
        final var subscriptionDependency =
                new SubscriptionDependencyCandidate(DatasetAddressTemplate.of(0, 10), targetDatasetAddress);
        final var updateNew = new EntityChangeCandidate(
                101, 2, 0L, instanceRouting("Source", 10), attributes(101), Set.of(subscriptionDependency));
        final var deleteOld = new EntityChangeCandidate(100, 2, 1L, instanceRouting("Source", 10), null, null);
        serverAdapter.excludeFilterEntityChangeCandidateDatasetAddress(excludedSourceDatasetAddress);

        session.getLock().lock();
        try {
            final var includedSourceSubscription =
                    session.createSubscription(includedSourceDatasetAddress, SubscriptionMode.IMPLICIT);
            final var excludedSourceSubscription =
                    session.createSubscription(excludedSourceDatasetAddress, SubscriptionMode.IMPLICIT);
            includedSourceSubscription.setMode(SubscriptionMode.EXPLICIT);
            excludedSourceSubscription.setMode(SubscriptionMode.EXPLICIT);
            session.createSubscription(targetDatasetAddress, SubscriptionMode.IMPLICIT);
            session.recordEntityScopedSubscriptionDependency(
                    includedSourceDatasetAddress, targetDatasetAddress, 2, 100);
            session.recordEntityScopedSubscriptionDependency(
                    excludedSourceDatasetAddress, targetDatasetAddress, 2, 100);

            manager.sendChangeSet(
                    session, new Packet(false, null, null, null, List.of(deleteOld, updateNew), new ChangeSet()));

            assertTrue(includedSourceSubscription
                    .getOwnedOutwardSubscriptionDependencies(oldOwner)
                    .isEmpty());
            assertEquals(
                    includedSourceSubscription.getOwnedOutwardSubscriptionDependencies(newOwner),
                    Set.of(targetDatasetAddress));
            assertEquals(
                    excludedSourceSubscription.getOwnedOutwardSubscriptionDependencies(oldOwner),
                    Set.of(targetDatasetAddress));
            assertTrue(excludedSourceSubscription
                    .getOwnedOutwardSubscriptionDependencies(newOwner)
                    .isEmpty());
        } finally {
            session.getLock().unlock();
        }

        assertTrue(serverAdapter.getSubscriptionCollectionCalls().isEmpty());
    }

    @Test
    public void sendChangeSet_implicitlyFilteredDatasetAppliesMembershipFilter() {
        final var dataset = new Dataset(
                0, "Source", 1, Dataset.FilterMode.IMPLICIT, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var serverAdapter = createServerAdapter(new SystemSchema("Test", dataset));
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));
        final var session = createOpenSession();
        final var datasetAddress = DatasetAddress.of(0, 10);
        serverAdapter.excludeFilterEntityChangeCandidateDatasetAddress(datasetAddress);
        final var entityChangeCandidate =
                new EntityChangeCandidate(101, 2, 0L, instanceRouting("Source", 10), attributes(101), null);
        final var changeSet = new ChangeSet();

        session.getLock().lock();
        try {
            final var entry = session.createSubscription(datasetAddress, SubscriptionMode.IMPLICIT);
            entry.setMode(SubscriptionMode.EXPLICIT);

            manager.sendChangeSet(
                    session, new Packet(false, null, null, null, List.of(entityChangeCandidate), changeSet));
        } finally {
            session.getLock().unlock();
        }

        assertTrue(changeSet.getEntityChanges().isEmpty());
    }

    @Test
    public void sendChangeSet_shouldFollowDatasetLinkFalse_isNotPreserved() {
        final var sourceDataset = new Dataset(
                0, "Source", 1, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var targetDataset = new Dataset(
                1,
                "Target",
                null,
                Dataset.FilterMode.PARAMETER_FILTERED,
                Dataset.FilterParameterMode.UPDATABLE,
                false,
                false,
                Dataset.Visibility.UNIVERSAL);
        final var systemSchema = new SystemSchema("Test", sourceDataset, targetDataset);
        final var serverAdapter = createServerAdapter(systemSchema);
        serverAdapter.setShouldFollowDatasetLink(false);
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));
        final var session = createOpenSession();

        final var sourceDatasetAddress = DatasetAddress.of(0, 10);
        final var targetDatasetAddress = DatasetAddress.of(1);
        final var targetFilterParameter =
                Json.createObjectBuilder().add("parameter", "current").build();
        final var newOwner = SubscriptionDependencyOwner.entity(2, 101);
        final var subscriptionDependency =
                new SubscriptionDependencyCandidate(sourceDatasetAddress, targetDatasetAddress, targetFilterParameter);
        final var updateNew = new EntityChangeCandidate(
                101, 2, 0L, instanceRouting("Source", 10), attributes(101), Set.of(subscriptionDependency));
        final var deleteOld = new EntityChangeCandidate(100, 2, 1L, instanceRouting("Source", 10), null, null);

        session.getLock().lock();
        try {
            final var sourceSubscription = session.createSubscription(sourceDatasetAddress, SubscriptionMode.IMPLICIT);
            sourceSubscription.setMode(SubscriptionMode.EXPLICIT);
            final var targetSubscription = session.createSubscription(targetDatasetAddress, SubscriptionMode.IMPLICIT);
            targetSubscription.setFilterParameter(targetFilterParameter);
            session.recordEntityScopedSubscriptionDependency(sourceDatasetAddress, targetDatasetAddress, 2, 100);

            manager.sendChangeSet(
                    session, new Packet(false, null, null, null, List.of(deleteOld, updateNew), new ChangeSet()));

            assertNull(session.findSubscription(targetDatasetAddress));
            assertTrue(sourceSubscription
                    .getOwnedOutwardSubscriptionDependencies(newOwner)
                    .isEmpty());
        } finally {
            session.getLock().unlock();
        }

        assertTrue(serverAdapter.getSubscriptionCollectionCalls().isEmpty());
    }

    @Test
    public void sendChangeSet_sourceRootDeleteWinsOverPreservation() {
        final var sourceDataset = new Dataset(
                0, "Source", 1, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var targetDataset = new Dataset(
                1, "Target", null, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var systemSchema = new SystemSchema("Test", sourceDataset, targetDataset);
        final var serverAdapter = createServerAdapter(systemSchema);
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));
        final var session = createOpenSession();

        final var sourceDatasetAddress = DatasetAddress.of(0, 10);
        final var targetDatasetAddress = DatasetAddress.of(1);
        final var subscriptionDependency =
                new SubscriptionDependencyCandidate(sourceDatasetAddress, targetDatasetAddress);
        final var updateNew = new EntityChangeCandidate(
                101, 2, 0L, instanceRouting("Source", 10), attributes(101), Set.of(subscriptionDependency));
        final var deleteSourceRoot = new EntityChangeCandidate(10, 1, 1L, instanceRouting("Source", 10), null, null);

        session.getLock().lock();
        try {
            final var sourceSubscription = session.createSubscription(sourceDatasetAddress, SubscriptionMode.IMPLICIT);
            sourceSubscription.setMode(SubscriptionMode.EXPLICIT);
            session.createSubscription(targetDatasetAddress, SubscriptionMode.IMPLICIT);
            session.recordEntityScopedSubscriptionDependency(sourceDatasetAddress, targetDatasetAddress, 1, 10);

            manager.sendChangeSet(
                    session,
                    new Packet(false, null, null, null, List.of(deleteSourceRoot, updateNew), new ChangeSet()));

            assertNull(session.findSubscription(sourceDatasetAddress));
            assertNull(session.findSubscription(targetDatasetAddress));
        } finally {
            session.getLock().unlock();
        }

        assertTrue(serverAdapter.getSubscriptionCollectionCalls().isEmpty());
    }

    @Test
    public void sendChangeSet_targetRootDeleteWinsOverPreservation() {
        final var sourceDataset = new Dataset(
                0,
                "Source",
                1,
                Dataset.FilterMode.PARAMETER_FILTERED,
                Dataset.FilterParameterMode.FIXED,
                true,
                false,
                Dataset.Visibility.UNIVERSAL);
        final var targetDataset = new Dataset(
                1, "Target", 3, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var systemSchema = new SystemSchema("Test", sourceDataset, targetDataset);
        final var serverAdapter = createServerAdapter(systemSchema);
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));
        final var session = createOpenSession();

        final var sourceDatasetAddress = DatasetAddress.of(0, 10, "fi-source");
        final var targetDatasetAddress = DatasetAddress.of(1, 20);
        final var newOwner = SubscriptionDependencyOwner.entity(2, 101);
        final var subscriptionDependency =
                new SubscriptionDependencyCandidate(sourceDatasetAddress, targetDatasetAddress);
        final var updateNew = new EntityChangeCandidate(
                101, 2, 0L, instanceRouting("Source", 10), attributes(101), Set.of(subscriptionDependency));
        final var deleteOld = new EntityChangeCandidate(100, 2, 1L, instanceRouting("Source", 10), null, null);
        final var deleteTargetRoot = new EntityChangeCandidate(20, 3, 1L, instanceRouting("Target", 20), null, null);
        session.getLock().lock();
        try {
            final var sourceSubscription = session.createSubscription(sourceDatasetAddress, SubscriptionMode.IMPLICIT);
            sourceSubscription.setMode(SubscriptionMode.EXPLICIT);
            session.createSubscription(targetDatasetAddress, SubscriptionMode.IMPLICIT);
            session.recordEntityScopedSubscriptionDependency(sourceDatasetAddress, targetDatasetAddress, 2, 100);

            manager.sendChangeSet(
                    session,
                    new Packet(
                            false, null, null, null, List.of(deleteOld, deleteTargetRoot, updateNew), new ChangeSet()));

            assertNull(session.findSubscription(targetDatasetAddress));
            assertTrue(sourceSubscription
                    .getOwnedOutwardSubscriptionDependencies(newOwner)
                    .isEmpty());
        } finally {
            session.getLock().unlock();
        }

        assertTrue(serverAdapter.getSubscriptionCollectionCalls().isEmpty());
    }

    @Test
    public void subscribe_requiredTypeDatasetPrecedesRequiringDatasetAndCleansUpWithDependency() {
        final var requiredTypeDataset = new Dataset(
                0,
                "ReferenceData",
                null,
                Dataset.FilterMode.UNFILTERED,
                null,
                false,
                false,
                Dataset.Visibility.INTERNAL);
        final var requiringDataset = new Dataset(
                1,
                "Event",
                7,
                Dataset.FilterMode.UNFILTERED,
                null,
                false,
                false,
                Dataset.Visibility.UNIVERSAL,
                requiredTypeDataset);
        final var systemSchema = new SystemSchema("Test", requiredTypeDataset, requiringDataset);
        final var serverAdapter = new TestReplicantServerAdapter(systemSchema);
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));
        final var session = createOpenSession();
        final var requiredTypeDatasetAddress = DatasetAddress.of(0);
        final var requiringDatasetAddress = DatasetAddress.of(1, 42);
        TransactionSynchronizationRegistryUtil.lookup().putResource(ServerConstants.REPLICATION_INVOCATION_KEY, null);

        manager.subscribe(session, 7, List.of(requiringDatasetAddress), null);

        final var collectCalls = serverAdapter.getSubscriptionCollectionCalls();
        assertEquals(collectCalls.size(), 2);
        assertEquals(collectCalls.get(0).datasetAddresses(), List.of(requiredTypeDatasetAddress));
        assertEquals(collectCalls.get(1).datasetAddresses(), List.of(requiringDatasetAddress));

        final var lock = session.getLock();
        lock.lock();
        try {
            session.recordDatasetScopedSubscriptionDependency(requiringDatasetAddress, requiredTypeDatasetAddress);
        } finally {
            lock.unlock();
        }

        TransactionSynchronizationRegistryUtil.lookup().putResource(ServerConstants.REPLICATION_INVOCATION_KEY, null);
        manager.unsubscribe(session, 8, List.of(requiringDatasetAddress));

        lock.lock();
        try {
            assertFalse(session.isSubscriptionPresent(requiringDatasetAddress));
            assertFalse(session.isSubscriptionPresent(requiredTypeDatasetAddress));
        } finally {
            lock.unlock();
        }
    }

    @Test
    public void subscribe_cacheableRequiredTypeDatasetRetainsRequiredDataset() {
        final var requiredTypeDataset = cacheableDataset(0, "ReferenceData");
        final var requiringDataset = cacheableDataset(1, "CommonMetaData", requiredTypeDataset);
        final var systemSchema = new SystemSchema("Test", requiredTypeDataset, requiringDataset);
        final var serverAdapter = new TestReplicantServerAdapter(systemSchema);
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));
        final var session = createOpenSession();
        final var requiredTypeDatasetAddress = DatasetAddress.of(0);
        final var requiringDatasetAddress = DatasetAddress.of(1);
        TransactionSynchronizationRegistryUtil.lookup().putResource(ServerConstants.REPLICATION_INVOCATION_KEY, null);

        manager.subscribe(session, 7, List.of(requiringDatasetAddress), null);

        final var lock = session.getLock();
        lock.lock();
        try {
            assertEquals(
                    session.getSubscription(requiringDatasetAddress).getOutwardSubscriptionDependencies(),
                    Set.of(requiredTypeDatasetAddress));
            assertEquals(
                    session.getSubscription(requiredTypeDatasetAddress).getInwardSubscriptionDependencies(),
                    Set.of(requiringDatasetAddress));
        } finally {
            lock.unlock();
        }

        TransactionSynchronizationRegistryUtil.lookup().putResource(ServerConstants.REPLICATION_INVOCATION_KEY, null);
        manager.unsubscribe(session, 8, List.of(requiringDatasetAddress));

        lock.lock();
        try {
            assertFalse(session.isSubscriptionPresent(requiringDatasetAddress));
            assertFalse(session.isSubscriptionPresent(requiredTypeDatasetAddress));
        } finally {
            lock.unlock();
        }
    }

    @Test
    public void subscribe_updatableFilterParameterChangeTransitionsImplicitToExplicitWithoutReplacingSubscription() {
        final var dataset = new Dataset(
                0,
                "Dataset",
                null,
                Dataset.FilterMode.PARAMETER_FILTERED,
                Dataset.FilterParameterMode.UPDATABLE,
                false,
                false,
                Dataset.Visibility.UNIVERSAL);
        final var serverAdapter = new TestReplicantServerAdapter(new SystemSchema("Test", dataset));
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));
        final var session = createOpenSession();
        final var datasetAddress = DatasetAddress.of(0);
        final var sourceDatasetAddress = DatasetAddress.of(1);
        final var originalFilterParameter =
                Json.createObjectBuilder().add("value", "original").build();
        final var newFilterParameter =
                Json.createObjectBuilder().add("value", "new").build();

        final Subscription originalEntry;
        session.getLock().lock();
        try {
            session.createSubscription(sourceDatasetAddress, SubscriptionMode.EXPLICIT);
            originalEntry = session.createSubscription(datasetAddress, SubscriptionMode.IMPLICIT);
            originalEntry.setFilterParameter(originalFilterParameter);
            session.recordDatasetScopedSubscriptionDependency(sourceDatasetAddress, datasetAddress);
        } finally {
            session.getLock().unlock();
        }
        TransactionSynchronizationRegistryUtil.lookup().putResource(ServerConstants.REPLICATION_INVOCATION_KEY, null);

        manager.subscribe(session, 1, List.of(datasetAddress), newFilterParameter);

        session.getLock().lock();
        try {
            assertSame(session.getSubscription(datasetAddress), originalEntry);
            assertEquals(originalEntry.getMode(), SubscriptionMode.EXPLICIT);
            assertEquals(originalEntry.getFilterParameter(), newFilterParameter);
            assertEquals(originalEntry.getInwardSubscriptionDependencies(), Set.of(sourceDatasetAddress));
        } finally {
            session.getLock().unlock();
        }
        assertEquals(
                serverAdapter.getFilterParameterChangeCalls(),
                List.of(new FilterParameterChangeCall(
                        List.of(datasetAddress), originalFilterParameter, newFilterParameter)));
    }

    @Test
    public void subscribe_fixedFilterParameterChangeRejectsUpdateWhileSubscriptionPersists() {
        final var dataset = new Dataset(
                0,
                "Dataset",
                null,
                Dataset.FilterMode.PARAMETER_FILTERED,
                Dataset.FilterParameterMode.FIXED,
                false,
                false,
                Dataset.Visibility.UNIVERSAL);
        final var serverAdapter = new TestReplicantServerAdapter(new SystemSchema("Test", dataset));
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));
        final var session = createOpenSession();
        final var datasetAddress = DatasetAddress.of(0);
        final var originalFilterParameter =
                Json.createObjectBuilder().add("value", "original").build();
        final var newFilterParameter =
                Json.createObjectBuilder().add("value", "new").build();

        TransactionSynchronizationRegistryUtil.lookup().putResource(ServerConstants.REPLICATION_INVOCATION_KEY, null);
        manager.subscribe(session, 1, List.of(datasetAddress), originalFilterParameter);
        TransactionSynchronizationRegistryUtil.lookup().putResource(ServerConstants.REPLICATION_INVOCATION_KEY, null);

        final var error = expectThrows(
                AttemptedToUpdateFixedFilterParameterException.class,
                () -> manager.subscribe(session, 2, List.of(datasetAddress), newFilterParameter));

        assertTrue(Objects.requireNonNull(error.getMessage()).contains("Fixed Filter Parameter"));
        session.getLock().lock();
        try {
            assertEquals(session.getSubscription(datasetAddress).getFilterParameter(), originalFilterParameter);
        } finally {
            session.getLock().unlock();
        }
        assertTrue(serverAdapter.getFilterParameterChangeCalls().isEmpty());
    }

    @Test
    public void subscribe_fixedFilterParameterReplacementUsesNewSubscriptionAfterUnsubscribe() {
        final var dataset = new Dataset(
                0,
                "Dataset",
                null,
                Dataset.FilterMode.PARAMETER_FILTERED,
                Dataset.FilterParameterMode.FIXED,
                false,
                false,
                Dataset.Visibility.UNIVERSAL);
        final var serverAdapter = new TestReplicantServerAdapter(new SystemSchema("Test", dataset));
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));
        final var session = createOpenSession();
        final var datasetAddress = DatasetAddress.of(0);
        final var originalFilterParameter =
                Json.createObjectBuilder().add("value", "original").build();
        final var newFilterParameter =
                Json.createObjectBuilder().add("value", "new").build();

        TransactionSynchronizationRegistryUtil.lookup().putResource(ServerConstants.REPLICATION_INVOCATION_KEY, null);
        manager.subscribe(session, 1, List.of(datasetAddress), originalFilterParameter);
        final Subscription originalEntry;
        session.getLock().lock();
        try {
            originalEntry = session.getSubscription(datasetAddress);
        } finally {
            session.getLock().unlock();
        }
        final var registry = TransactionSynchronizationRegistryUtil.lookup();
        registry.putResource(ServerConstants.REPLICATION_INVOCATION_KEY, null);
        manager.unsubscribe(session, 2, List.of(datasetAddress));
        registry.putResource(ServerConstants.REPLICATION_INVOCATION_KEY, null);

        manager.subscribe(session, 3, List.of(datasetAddress), newFilterParameter);

        session.getLock().lock();
        try {
            final var replacementEntry = session.getSubscription(datasetAddress);
            assertNotSame(replacementEntry, originalEntry);
            assertEquals(replacementEntry.getFilterParameter(), newFilterParameter);
        } finally {
            session.getLock().unlock();
        }
    }

    @Test
    public void invalidateSession_removesAndClosesExistingSession() throws Exception {
        final var systemSchema = new SystemSchema(
                "Test",
                new Dataset(
                        0,
                        "Source",
                        null,
                        Dataset.FilterMode.UNFILTERED,
                        null,
                        false,
                        false,
                        Dataset.Visibility.UNIVERSAL));
        final var serverAdapter = new TestReplicantServerAdapter(systemSchema);
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));

        final var webSocketSession = mock(Session.class);
        when(webSocketSession.getId()).thenReturn("session-1");
        when(webSocketSession.isOpen()).thenReturn(true);

        final var session = manager.createSession(
                webSocketSession, mock(ReplicantSessionAuthorization.class), ReplicantSession::close);
        assertNotNull(manager.getSession("session-1"));

        manager.invalidateSession(session);

        assertNull(manager.getSession("session-1"));
        verify(webSocketSession).close();
    }

    @Test
    public void invalidateSession_ignoresUnknownSession() throws Exception {
        final var systemSchema = new SystemSchema(
                "Test",
                new Dataset(
                        0,
                        "Source",
                        null,
                        Dataset.FilterMode.UNFILTERED,
                        null,
                        false,
                        false,
                        Dataset.Visibility.UNIVERSAL));
        final var serverAdapter = new TestReplicantServerAdapter(systemSchema);
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));

        final var webSocketSession = mock(Session.class);
        when(webSocketSession.getId()).thenReturn("unknown-session");

        final var session = new ReplicantSession(webSocketSession);
        manager.invalidateSession(session);

        verify(webSocketSession, never()).close();
    }

    @DataProvider
    public Object[][] sessionRemovalModes() {
        return new Object[][] {{false}, {true}};
    }

    @Test
    public void removeAllSessions_preservesCloseCallbackLookupAndReplacementSession() throws IOException {
        final var manager = new ReplicantSessionManagerImpl();
        final var webSocketSession = mock(Session.class);
        when(webSocketSession.getId()).thenReturn("session-1");
        when(webSocketSession.isOpen()).thenReturn(true);
        final var session = manager.createSession(
                webSocketSession, mock(ReplicantSessionAuthorization.class), ReplicantSession::close);
        final var replacementWebSocketSession = mock(Session.class);
        when(replacementWebSocketSession.getId()).thenReturn("session-1");
        final var replacementAuthorization = mock(ReplicantSessionAuthorization.class);
        doAnswer(invocation -> {
                    // The endpoint looks up the closing session before publishing its removal event.
                    assertSame(manager.getSession("session-1"), session);
                    manager.createSession(
                            replacementWebSocketSession, replacementAuthorization, ReplicantSession::close);
                    return null;
                })
                .when(webSocketSession)
                .close();

        manager.removeAllSessions();

        final var replacement = Objects.requireNonNull(manager.getSession("session-1"));
        assertSame(replacement.getWebSocketSession(), replacementWebSocketSession);
        verify(replacementAuthorization, never()).close();
    }

    @Test(dataProvider = "sessionRemovalModes")
    public void sessionRemoval_allowsRegistryAccessDuringAuthorizationClose(final boolean removeAll)
            throws ExecutionException, IOException, InterruptedException, TimeoutException {
        final var manager = new ReplicantSessionManagerImpl();
        final var webSocketSession = mock(Session.class);
        when(webSocketSession.getId()).thenReturn("session-1");
        when(webSocketSession.isOpen()).thenReturn(true);
        final var authorization = mock(ReplicantSessionAuthorization.class);
        final var closeStarted = new CountDownLatch(1);
        final var releaseClose = new CountDownLatch(1);
        doAnswer(invocation -> {
                    closeStarted.countDown();
                    assertTrue(releaseClose.await(10, TimeUnit.SECONDS));
                    return null;
                })
                .when(authorization)
                .close();
        final var session = manager.createSession(webSocketSession, authorization, ReplicantSession::close);
        final var executor = Executors.newFixedThreadPool(2);
        try {
            final var removal = executor.submit(() -> {
                if (removeAll) {
                    manager.removeAllSessions();
                } else {
                    manager.invalidateSession(session);
                }
            });
            assertTrue(closeStarted.await(5, TimeUnit.SECONDS));
            final var replacement = executor.submit(() -> {
                if (removeAll) {
                    assertSame(manager.getSession("session-1"), session);
                    assertEquals(manager.getSessions(), Set.of(session));
                } else {
                    assertNull(manager.getSession("session-1"));
                    assertTrue(manager.getSessions().isEmpty());
                }
                final var newWebSocketSession = mock(Session.class);
                when(newWebSocketSession.getId()).thenReturn("session-2");
                return manager.createSession(
                        newWebSocketSession, mock(ReplicantSessionAuthorization.class), ReplicantSession::close);
            });
            // A request holding the authentication gate must be able to read the registry before close returns.
            final var newSession = replacement.get(5, TimeUnit.SECONDS);
            releaseClose.countDown();
            removal.get(5, TimeUnit.SECONDS);

            assertNull(manager.getSession("session-1"));
            assertSame(manager.getSession("session-2"), newSession);
            manager.invalidateSession(session);
            verify(authorization).close();
            verify(webSocketSession).close();
        } finally {
            releaseClose.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    public void unsubscribe_removesSubscriptionsViaSessionLogic() {
        final var dataset = new Dataset(
                0, "Dataset", 1, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var systemSchema = new SystemSchema("Test", dataset);
        final var serverAdapter = new TestReplicantServerAdapter(systemSchema);
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));

        final var webSocketSession = mock(Session.class);
        when(webSocketSession.getId()).thenReturn("session-1");
        when(webSocketSession.isOpen()).thenReturn(true);
        final var session = new ReplicantSession(webSocketSession);

        final var datasetAddress1 = DatasetAddress.of(0, 1);
        final var datasetAddress2 = DatasetAddress.of(0, 2);
        final var datasetAddress3 = DatasetAddress.of(0, 3);

        session.getLock().lock();
        try {
            final var entry1 = session.createSubscription(datasetAddress1, SubscriptionMode.IMPLICIT);
            final var entry2 = session.createSubscription(datasetAddress2, SubscriptionMode.IMPLICIT);
            entry1.setMode(SubscriptionMode.EXPLICIT);
            entry2.setMode(SubscriptionMode.EXPLICIT);
        } finally {
            session.getLock().unlock();
        }

        final var registry = TransactionSynchronizationRegistryUtil.lookup();
        registry.putResource(ServerConstants.REPLICATION_INVOCATION_KEY, null);

        manager.unsubscribe(session, 99, List.of(datasetAddress1, datasetAddress2, datasetAddress3));

        session.getLock().lock();
        try {
            assertNull(session.findSubscription(datasetAddress1));
            assertNull(session.findSubscription(datasetAddress2));
        } finally {
            session.getLock().unlock();
        }

        final var initiatingSessionChangeSet =
                Objects.requireNonNull(EntityChangeCandidateCacheUtil.lookupInitiatingSessionChangeSet());
        assertEquals(initiatingSessionChangeSet.getSubscriptionChanges().size(), 2);
        assertEquals(
                initiatingSessionChangeSet.getSubscriptionChanges().get(0).type(), SubscriptionChange.Type.UNSUBSCRIBE);
        assertEquals(
                initiatingSessionChangeSet.getSubscriptionChanges().get(1).type(), SubscriptionChange.Type.UNSUBSCRIBE);
    }

    @Test
    public void sendChangeSet_deleteRootUnsubscribesRootAndDownstream() {
        final var sourceDataset = new Dataset(
                0, "Source", 1, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var targetDataset = new Dataset(
                1, "Target", null, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var systemSchema = new SystemSchema("Test", sourceDataset, targetDataset);
        final var serverAdapter = new TestReplicantServerAdapter(systemSchema);
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));

        final var webSocketSession = mock(Session.class);
        final var remote = mock(RemoteEndpoint.Async.class);
        when(webSocketSession.getId()).thenReturn("session-1");
        when(webSocketSession.isOpen()).thenReturn(true);
        when(webSocketSession.getAsyncRemote()).thenReturn(remote);
        when(remote.sendText(anyString())).thenReturn(CompletableFuture.completedFuture(null));
        final var session = new ReplicantSession(webSocketSession);

        final var sourceDatasetAddress = DatasetAddress.of(0, 10);
        final var targetDatasetAddress = DatasetAddress.of(1);

        final var routingKeys = new HashMap<String, Serializable>();
        routingKeys.put("Source", new ArrayList<>(List.of(10)));
        final var deletionCandidate = new EntityChangeCandidate(10, 1, 0, routingKeys, null, null);
        final var changeSet = new ChangeSet();
        final var packet = new Packet(false, null, null, null, List.of(deletionCandidate), changeSet);

        session.getLock().lock();
        try {
            final var sourceSubscription = session.createSubscription(sourceDatasetAddress, SubscriptionMode.IMPLICIT);
            sourceSubscription.setMode(SubscriptionMode.EXPLICIT);
            session.createSubscription(targetDatasetAddress, SubscriptionMode.IMPLICIT);
            session.recordDatasetScopedSubscriptionDependency(sourceDatasetAddress, targetDatasetAddress);

            manager.sendChangeSet(session, packet);

            assertNull(session.findSubscription(sourceDatasetAddress));
            assertNull(session.findSubscription(targetDatasetAddress));
        } finally {
            session.getLock().unlock();
        }

        assertEquals(changeSet.getSubscriptionChanges().size(), 2);
        final var actionByDatasetAddress = changeSet.getSubscriptionChanges().stream()
                .collect(java.util.stream.Collectors.toMap(
                        SubscriptionChange::datasetAddress, SubscriptionChange::type));
        assertEquals(
                actionByDatasetAddress.get(sourceDatasetAddress), SubscriptionChange.Type.INVALIDATE_DATASET_ADDRESS);
        assertEquals(actionByDatasetAddress.get(targetDatasetAddress), SubscriptionChange.Type.UNSUBSCRIBE);
    }

    @Test
    public void
            sendChangeSet_deleteWithKeyedSubscriptions_unsubscribesConcreteTargetsWithoutSubscriptionDependencyCandidates() {
        final var sourceDataset = new Dataset(
                0,
                "Source",
                1,
                Dataset.FilterMode.PARAMETER_FILTERED,
                Dataset.FilterParameterMode.FIXED,
                true,
                false,
                Dataset.Visibility.UNIVERSAL);
        final var targetDataset = new Dataset(
                1,
                "Target",
                null,
                Dataset.FilterMode.PARAMETER_FILTERED,
                Dataset.FilterParameterMode.FIXED,
                true,
                false,
                Dataset.Visibility.UNIVERSAL);
        final var systemSchema = new SystemSchema("Test", sourceDataset, targetDataset);
        final var serverAdapter = new TestReplicantServerAdapter(systemSchema);
        final var manager = createManager(serverAdapter, mock(ReplicantMessageBroker.class));

        final var webSocketSession = mock(Session.class);
        final var remote = mock(RemoteEndpoint.Async.class);
        when(webSocketSession.getId()).thenReturn("session-1");
        when(webSocketSession.isOpen()).thenReturn(true);
        when(webSocketSession.getAsyncRemote()).thenReturn(remote);
        when(remote.sendText(anyString())).thenReturn(CompletableFuture.completedFuture(null));
        final var session = new ReplicantSession(webSocketSession);

        final var sourceAddressA = DatasetAddress.of(0, 10, "fi-a");
        final var sourceAddressB = DatasetAddress.of(0, 10, "fi-b");
        final var targetDatasetAddressA = DatasetAddress.of(1, null, "fi-a");
        final var targetDatasetAddressB = DatasetAddress.of(1, null, "fi-b");
        final var routingKeys = new HashMap<String, Serializable>();
        routingKeys.put("Source", new ArrayList<>(List.of(10)));
        final var deletionCandidate = new EntityChangeCandidate(10, 1, 0, routingKeys, null, null);
        final var changeSet = new ChangeSet();
        final var packet = new Packet(false, null, null, null, List.of(deletionCandidate), changeSet);

        session.getLock().lock();
        try {
            final var sourceSubscriptionA = session.createSubscription(sourceAddressA, SubscriptionMode.IMPLICIT);
            final var sourceSubscriptionB = session.createSubscription(sourceAddressB, SubscriptionMode.IMPLICIT);
            sourceSubscriptionA.setMode(SubscriptionMode.EXPLICIT);
            sourceSubscriptionB.setMode(SubscriptionMode.EXPLICIT);
            session.createSubscription(targetDatasetAddressA, SubscriptionMode.IMPLICIT);
            session.createSubscription(targetDatasetAddressB, SubscriptionMode.IMPLICIT);
            session.recordDatasetScopedSubscriptionDependency(sourceAddressA, targetDatasetAddressA);
            session.recordDatasetScopedSubscriptionDependency(sourceAddressB, targetDatasetAddressB);

            manager.sendChangeSet(session, packet);

            assertNull(session.findSubscription(sourceAddressA));
            assertNull(session.findSubscription(sourceAddressB));
            assertNull(session.findSubscription(targetDatasetAddressA));
            assertNull(session.findSubscription(targetDatasetAddressB));
        } finally {
            session.getLock().unlock();
        }
    }

    @Test
    public void tryGetDatasetCacheEntry_rejectsImplicitlyFilteredDataset() throws Exception {
        final var dataset = new Dataset(
                0, "Source", null, Dataset.FilterMode.IMPLICIT, null, false, true, Dataset.Visibility.UNIVERSAL);
        final var manager = createManager(
                new TestReplicantServerAdapter(new SystemSchema("Test", dataset)), mock(ReplicantMessageBroker.class));
        final var method =
                ReplicantSessionManagerImpl.class.getDeclaredMethod("tryGetDatasetCacheEntry", DatasetAddress.class);
        method.setAccessible(true);

        final var exception =
                expectThrows(InvocationTargetException.class, () -> method.invoke(manager, DatasetAddress.of(0)));

        assertTrue(exception.getCause() instanceof AssertionError);
    }

    @SuppressWarnings("unchecked")
    @Test
    public void invalidateDatasetCacheEntry_invalidatesTransitiveDependentDatasets() throws Exception {
        final var source = cacheableDataset(0, "Source");
        final var directDependent = cacheableDataset(1, "DirectDependent", source);
        final var transitiveDependent = cacheableDataset(2, "TransitiveDependent", directDependent);
        final var unrelated = cacheableDataset(3, "Unrelated");
        final var manager = createManager(
                new TestReplicantServerAdapter(
                        new SystemSchema("Test", source, directDependent, transitiveDependent, unrelated)),
                mock(ReplicantMessageBroker.class));

        final var field = ReplicantSessionManagerImpl.class.getDeclaredField("_datasetCacheEntries");
        field.setAccessible(true);
        final var datasetCacheEntries = (HashMap<DatasetAddress, DatasetCacheEntry>) field.get(manager);
        datasetCacheEntries.put(DatasetAddress.of(0), new DatasetCacheEntry(DatasetAddress.of(0)));
        datasetCacheEntries.put(DatasetAddress.of(1), new DatasetCacheEntry(DatasetAddress.of(1)));
        datasetCacheEntries.put(DatasetAddress.of(2), new DatasetCacheEntry(DatasetAddress.of(2)));
        datasetCacheEntries.put(DatasetAddress.of(3), new DatasetCacheEntry(DatasetAddress.of(3)));

        final var method = ReplicantSessionManagerImpl.class.getDeclaredMethod(
                "invalidateDatasetCacheEntry", DatasetAddress.class);
        method.setAccessible(true);
        method.invoke(manager, DatasetAddress.of(0));

        assertEquals(datasetCacheEntries.keySet(), Set.of(DatasetAddress.of(3)));
    }

    @NonNull
    private Dataset cacheableDataset(
            final int datasetId, @NonNull final String name, @NonNull final Dataset... requiredTypeDatasets) {
        return new Dataset(
                datasetId,
                name,
                null,
                Dataset.FilterMode.UNFILTERED,
                null,
                false,
                true,
                Dataset.Visibility.UNIVERSAL,
                requiredTypeDatasets);
    }

    @NonNull
    private ReplicantSessionManagerImpl createManager(
            @NonNull final TestReplicantServerAdapter serverAdapter, @NonNull final ReplicantMessageBroker broker) {
        final var manager = new ReplicantSessionManagerImpl();
        setField(manager, "_serverAdapter", serverAdapter);
        setField(manager, "_broker", broker);
        setField(manager, "_registry", TransactionSynchronizationRegistryUtil.lookup());
        return manager;
    }

    @NonNull
    private TestReplicantServerAdapter createServerAdapter(@NonNull final SystemSchema systemSchema) {
        return new TestReplicantServerAdapter(systemSchema);
    }

    private void setField(@NonNull final Object target, @NonNull final String name, @Nullable final Object value) {
        try {
            final var field = ReplicantSessionManagerImpl.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (final Exception e) {
            throw new AssertionError(e);
        }
    }

    @NonNull
    private ReplicantSession createOpenSession() {
        final var webSocketSession = mock(Session.class);
        final var remote = mock(RemoteEndpoint.Async.class);
        when(webSocketSession.getId()).thenReturn("session-1");
        when(webSocketSession.isOpen()).thenReturn(true);
        when(webSocketSession.getAsyncRemote()).thenReturn(remote);
        when(remote.sendText(anyString())).thenReturn(CompletableFuture.completedFuture(null));
        return new ReplicantSession(webSocketSession);
    }

    @NonNull
    private HashMap<String, Serializable> instanceRouting(@NonNull final String routingKey, final int datasetRootId) {
        final var routingKeys = new HashMap<String, Serializable>();
        routingKeys.put(routingKey, new ArrayList<>(List.of(datasetRootId)));
        return routingKeys;
    }

    private HashMap<String, Serializable> typeRouting(@NonNull final String routingKey) {
        final var routingKeys = new HashMap<String, Serializable>();
        routingKeys.put(routingKey, true);
        return routingKeys;
    }

    @NonNull
    private HashMap<String, Serializable> attributes(final int id) {
        final var attributes = new HashMap<String, Serializable>();
        attributes.put("ID", id);
        return attributes;
    }

    private static final class TestReplicantServerAdapter implements ReplicantServerAdapter {
        @NonNull
        private final SystemSchema _systemSchema;

        @NonNull
        private final List<SubscriptionCollectionCall> _subscriptionCollectionCalls = new ArrayList<>();

        @NonNull
        private final List<FilterParameterChangeCall> _filterParameterChangeCalls = new ArrayList<>();

        @NonNull
        private final List<Packet> _preSendChangeSets = new ArrayList<>();

        @NonNull
        private final Set<DatasetAddress> _excludedFilterEntityChangeCandidateAddresses = new HashSet<>();

        @NonNull
        private final Set<DatasetAddress> _removeFilterEntityChangeCandidateAddresses = new HashSet<>();

        private boolean _shouldFollowDatasetLink = true;

        private TestReplicantServerAdapter(@NonNull final SystemSchema systemSchema) {
            _systemSchema = systemSchema;
        }

        @NonNull
        @Override
        public SystemSchema getSystemSchema() {
            return _systemSchema;
        }

        @Override
        public boolean isAuthorized(@NonNull final ReplicantSession session) {
            return true;
        }

        @Override
        public void preSubscribe(
                @NonNull final ReplicantSession session,
                @NonNull final DatasetAddress datasetAddress,
                @Nullable final JsonObject filterParameter) {}

        @Override
        public void preSendChangeSet(@NonNull final ReplicantSession session, @NonNull final Packet packet) {
            _preSendChangeSets.add(packet);
        }

        @NonNull
        @Override
        public JsonObject deriveTargetFilterParameter(
                @NonNull final EntityChangeCandidate entityChangeCandidate,
                @NonNull final DatasetAddress sourceDatasetAddress,
                @Nullable final JsonObject sourceFilterParameter,
                @NonNull final DatasetAddressCandidate targetDatasetAddressCandidate) {
            return Json.createObjectBuilder().add("k", "v").build();
        }

        @NonNull
        @Override
        public String deriveTargetDatasetKey(
                @NonNull final EntityChangeCandidate entityChangeCandidate,
                @NonNull final DatasetAddress sourceDatasetAddress,
                @Nullable final JsonObject sourceFilterParameter,
                @NonNull final DatasetAddressTemplate targetDatasetAddressTemplate,
                @Nullable final JsonObject targetFilterParameter) {
            final var sourceDatasetKey = sourceDatasetAddress.datasetKey();
            return null == sourceDatasetKey ? "fi-7" : sourceDatasetKey;
        }

        @Override
        public boolean flushOpenEntityManager() {
            return false;
        }

        @Override
        public void executeCommand(
                @NonNull final ReplicantSession session,
                @NonNull final String command,
                final int requestId,
                @Nullable final JsonObject payload) {}

        @Override
        public void collectSubscriptionData(
                @Nullable final ReplicantSession session,
                @NonNull final List<DatasetAddress> datasetAddresses,
                @Nullable final JsonObject filterParameter,
                @NonNull final ChangeSet changeSet,
                @NonNull final SubscriptionMode mode) {
            _subscriptionCollectionCalls.add(new SubscriptionCollectionCall(datasetAddresses, filterParameter, mode));
            if (null != session) {
                for (final var datasetAddress : datasetAddresses) {
                    final var existing = session.findSubscription(datasetAddress);
                    final var entry = null == existing ? session.createSubscription(datasetAddress, mode) : existing;
                    entry.setFilterParameter(filterParameter);
                    if (SubscriptionMode.EXPLICIT == mode) {
                        entry.setMode(SubscriptionMode.EXPLICIT);
                    }
                    changeSet.mergeSubscriptionChange(
                            datasetAddress,
                            null == existing ? SubscriptionChange.Type.SUBSCRIBE : SubscriptionChange.Type.UPDATE,
                            filterParameter);
                }
            } else {
                datasetAddresses.forEach(datasetAddress ->
                        changeSet.mergeSubscriptionChange(datasetAddress, SubscriptionChange.Type.SUBSCRIBE));
            }
        }

        @Override
        public void collectSubscriptionDataForFilterParameterChange(
                @NonNull final ReplicantSession session,
                @NonNull final List<DatasetAddress> datasetAddresses,
                @NonNull final JsonObject originalFilterParameter,
                @NonNull final JsonObject newFilterParameter,
                @NonNull final ChangeSet changeSet) {
            _filterParameterChangeCalls.add(
                    new FilterParameterChangeCall(datasetAddresses, originalFilterParameter, newFilterParameter));
            for (final var datasetAddress : datasetAddresses) {
                session.setFilterParameter(datasetAddress, newFilterParameter);
                changeSet.mergeSubscriptionChange(datasetAddress, SubscriptionChange.Type.UPDATE, newFilterParameter);
            }
        }

        @Nullable
        @Override
        public EntityChangeCandidate filterEntityChangeCandidate(
                @NonNull final ReplicantSession session,
                @NonNull final DatasetAddress datasetAddress,
                @NonNull final EntityChangeCandidate entityChangeCandidate) {
            if (_excludedFilterEntityChangeCandidateAddresses.contains(datasetAddress)) {
                return null;
            } else if (_removeFilterEntityChangeCandidateAddresses.contains(datasetAddress)) {
                return entityChangeCandidate.toReplicaRemoval();
            }
            return entityChangeCandidate;
        }

        @Override
        public boolean shouldFollowDatasetLink(
                @NonNull final DatasetAddress sourceDatasetAddress,
                @Nullable final JsonObject sourceFilterParameter,
                @NonNull final DatasetAddress targetDatasetAddress,
                @Nullable final JsonObject targetFilterParameter) {
            return _shouldFollowDatasetLink;
        }

        @NonNull
        List<SubscriptionCollectionCall> getSubscriptionCollectionCalls() {
            return _subscriptionCollectionCalls;
        }

        @NonNull
        List<FilterParameterChangeCall> getFilterParameterChangeCalls() {
            return _filterParameterChangeCalls;
        }

        @NonNull
        List<Packet> getPreSendChangeSets() {
            return _preSendChangeSets;
        }

        void excludeFilterEntityChangeCandidateDatasetAddress(@NonNull final DatasetAddress datasetAddress) {
            _excludedFilterEntityChangeCandidateAddresses.add(datasetAddress);
        }

        void removeFilterEntityChangeCandidateAtDatasetAddress(@NonNull final DatasetAddress datasetAddress) {
            _removeFilterEntityChangeCandidateAddresses.add(datasetAddress);
        }

        void setShouldFollowDatasetLink(final boolean shouldFollowDatasetLink) {
            _shouldFollowDatasetLink = shouldFollowDatasetLink;
        }
    }

    private record SubscriptionCollectionCall(
            @NonNull List<DatasetAddress> datasetAddresses,
            @Nullable JsonObject filterParameter,
            @NonNull SubscriptionMode mode) {}

    private record FilterParameterChangeCall(
            @NonNull List<DatasetAddress> datasetAddresses,
            @NonNull JsonObject originalFilterParameter,
            @NonNull JsonObject newFilterParameter) {}

    private record DeriveTargetDatasetKeyCall(
            @NonNull EntityChangeCandidate entityChangeCandidate,
            @NonNull DatasetAddress sourceDatasetAddress,
            @Nullable JsonObject sourceFilterParameter,
            @NonNull DatasetAddress targetDatasetAddress,
            @Nullable JsonObject targetFilterParameter) {}
}
