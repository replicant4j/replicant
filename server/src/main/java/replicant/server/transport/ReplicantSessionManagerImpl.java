package replicant.server.transport;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.enterprise.context.ApplicationScoped;
import javax.enterprise.inject.Typed;
import javax.inject.Inject;
import javax.json.JsonObject;
import javax.json.JsonValue;
import javax.transaction.Status;
import javax.transaction.TransactionSynchronizationRegistry;
import javax.transaction.Transactional;
import javax.websocket.CloseReason;
import javax.websocket.Session;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import replicant.server.ChangeSet;
import replicant.server.DatasetAddress;
import replicant.server.DatasetAddressCandidate;
import replicant.server.DatasetAddressTemplate;
import replicant.server.EntityChange;
import replicant.server.EntityChangeCandidate;
import replicant.server.FilterParameterUtil;
import replicant.server.ServerConstants;
import replicant.server.SubscriptionChange;
import replicant.server.SubscriptionDependencyCandidate;
import replicant.server.json.JsonEncoder;
import replicant.server.runtime.EntityChangeCandidateCacheUtil;
import replicant.server.runtime.ReplicantRequestContextHolder;
import replicant.server.runtime.ReplicantSystem;

@SuppressWarnings("DuplicatedCode")
@ApplicationScoped
@Transactional
@Typed(ReplicantSessionManager.class)
public class ReplicantSessionManagerImpl implements ReplicantSessionManager {
    @NonNull
    private static final Logger LOG = Logger.getLogger(ReplicantSessionManagerImpl.class.getName());

    @NonNull
    private final ReadWriteLock _lock = new ReentrantReadWriteLock();

    @NonNull
    private final Map<String, ReplicantSession> _sessions = new HashMap<>();

    @NonNull
    private final ReadWriteLock _datasetCacheEntriesLock = new ReentrantReadWriteLock();

    @NonNull
    private final Map<DatasetAddress, DatasetCacheEntry> _datasetCacheEntries = new HashMap<>();

    @SuppressWarnings("CdiInjectionPointsInspection")
    @Inject
    private ReplicantServerAdapter _serverAdapter;

    @Inject
    @ReplicantSystem
    private TransactionSynchronizationRegistry _registry;

    @Inject
    private ReplicantMessageBroker _broker;

    @Inject
    @ReplicantSystem("ScheduledExecutorService")
    private ScheduledExecutorService _scheduledExecutorService;

    @Nullable
    private ScheduledFuture<?> _removeClosedSessionsFuture;

    @Nullable
    private ScheduledFuture<?> _pingSessionsFuture;

    @PostConstruct
    void postConstruct() {
        _removeClosedSessionsFuture =
                _scheduledExecutorService.scheduleAtFixedRate(this::removeClosedSessions, 2, 1, TimeUnit.MINUTES);
        _pingSessionsFuture = _scheduledExecutorService.scheduleAtFixedRate(this::pingSessions, 2, 1, TimeUnit.MINUTES);
    }

    @PreDestroy
    void preDestroy() {
        if (LOG.isLoggable(Level.INFO)) {
            LOG.log(
                    Level.INFO,
                    "event=session.manager.stop sessionCount=" + getSessions().size());
        }
        if (null != _removeClosedSessionsFuture) {
            _removeClosedSessionsFuture.cancel(true);
            _removeClosedSessionsFuture = null;
        }
        if (null != _pingSessionsFuture) {
            _pingSessionsFuture.cancel(true);
            _pingSessionsFuture = null;
        }
        removeAllSessions();
    }

    @Override
    public <T> T runReplicationInvocation(
            @NonNull final String invocationKey,
            @Nullable final ReplicantSession session,
            @Nullable final Integer requestId,
            @NonNull final Callable<T> action)
            throws Exception {
        startReplicationInvocation(invocationKey, session, requestId);
        try {
            return action.call();
        } finally {
            completeReplicationInvocation(invocationKey);
        }
    }

    private void sessionLockingRequest(
            @NonNull final String invocationKey,
            @NonNull final ReplicantSession session,
            @Nullable final Integer requestId,
            @NonNull final Runnable action) {
        final var lock = session.getLock();
        try {
            lock.lockInterruptibly();
        } catch (final InterruptedException ie) {
            try {
                session.closeDueToInterrupt();
            } finally {
                Thread.currentThread().interrupt();
            }
            return;
        }
        try {
            startReplicationInvocation(invocationKey, session, requestId);
            try {
                action.run();
            } finally {
                completeReplicationInvocation(invocationKey);
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean isAuthorized(@NonNull final ReplicantSession session) {
        return _serverAdapter.isAuthorized(session);
    }

    @Override
    public void executeCommand(
            @NonNull final ReplicantSession session,
            @NonNull final String commandName,
            final int requestId,
            @Nullable final JsonObject payload) {
        _serverAdapter.executeCommand(session, commandName, requestId, payload);
    }

    private void sessionUpdateRequest(
            @NonNull final String invocationKey,
            @NonNull final ReplicantSession session,
            final int requestId,
            @NonNull final Runnable action) {
        sessionLockingRequest(invocationKey, session, requestId, () -> {
            _registry.putResource(ServerConstants.SUBSCRIPTION_REQUEST_KEY, "1");
            action.run();
        });
    }

    /**
     * Start a Replication Invocation.
     *
     * @param invocationKey the identifier of the element that is initiating replication. (i.e. Method name).
     * @param session       the session that initiated change if any.
     * @param requestId     the id of the request in the session that initiated change..
     */
    @SuppressWarnings({"deprecation", "RedundantSuppression"})
    private void startReplicationInvocation(
            @NonNull final String invocationKey,
            @Nullable final ReplicantSession session,
            @Nullable final Integer requestId) {
        // Clear the context completely, in case the caller is not a GwtRpcServlet or does not reset the state.
        final var existingKey = _registry.getResource(ServerConstants.REPLICATION_INVOCATION_KEY);
        if (null != existingKey) {
            final var message = "Attempted to start Replication Invocation '" + invocationKey
                    + "' while Replication Invocation '" + existingKey + "' is active";
            throw new IllegalStateException(message);
        }

        _registry.putResource(ServerConstants.REPLICATION_INVOCATION_KEY, invocationKey);
        if (null != session) {
            _registry.putResource(ServerConstants.REPLICANT_SESSION_ID_KEY, session.getReplicantSessionId());
        } else {
            _registry.putResource(ServerConstants.REPLICANT_SESSION_ID_KEY, null);
        }
        _registry.putResource(ServerConstants.REQUEST_ID_KEY, requestId);
        if (LOG.isLoggable(Level.FINE)) {
            LOG.fine("Starting Replication Invocation " + invocationKey + " Thread: "
                    + Thread.currentThread().getId());
        }
    }

    /**
     * Complete a Replication Invocation and submit changes for replication.
     */
    @SuppressWarnings({"deprecation", "RedundantSuppression"})
    private void completeReplicationInvocation(@NonNull final String invocationKey) {
        if (Status.STATUS_ACTIVE == _registry.getTransactionStatus()
                && !_registry.getRollbackOnly()
                && _serverAdapter.flushOpenEntityManager()) {
            final var replicantSessionId = (String) _registry.getResource(ServerConstants.REPLICANT_SESSION_ID_KEY);
            final var requestId = (Integer) _registry.getResource(ServerConstants.REQUEST_ID_KEY);
            final var commandResult = (JsonValue) _registry.getResource(ServerConstants.COMMAND_RESULT_KEY);
            var requestComplete = true;
            final var entityChangeCandidateSet =
                    EntityChangeCandidateCacheUtil.removeEntityChangeCandidateSet(_registry);
            final var initiatingSessionChangeSet =
                    EntityChangeCandidateCacheUtil.removeInitiatingSessionChangeSet(_registry);
            if (null != entityChangeCandidateSet || null != initiatingSessionChangeSet || null != requestId) {
                final var entityChangeCandidates = null == entityChangeCandidateSet
                        ? Collections.<EntityChangeCandidate>emptySet()
                        : entityChangeCandidateSet.getEntityChangeCandidates();
                if (null != initiatingSessionChangeSet || !entityChangeCandidates.isEmpty() || null != requestId) {
                    requestComplete = !saveEntityChangeCandidates(
                            replicantSessionId,
                            requestId,
                            commandResult,
                            entityChangeCandidates,
                            initiatingSessionChangeSet);
                }
            }
            final var complete = (String) _registry.getResource(ServerConstants.REQUEST_COMPLETE_KEY);
            // Clear all state in case multiple Replication Invocations started in one transaction.
            _registry.putResource(ServerConstants.REPLICATION_INVOCATION_KEY, null);
            _registry.putResource(ServerConstants.REPLICANT_SESSION_ID_KEY, null);
            _registry.putResource(ServerConstants.REQUEST_ID_KEY, null);
            _registry.putResource(ServerConstants.REQUEST_COMPLETE_KEY, null);
            _registry.putResource(ServerConstants.COMMAND_RESULT_KEY, null);
            _registry.putResource(ServerConstants.DATASET_CACHE_ENTRY_HANDLED_KEY, null);
            _registry.putResource(ServerConstants.SUBSCRIPTION_REQUEST_KEY, null);

            final var isComplete = !(null != complete && !"1".equals(complete)) && requestComplete;
            ReplicantRequestContextHolder.put(ServerConstants.REQUEST_COMPLETE_KEY, isComplete ? "1" : "0");
            ReplicantRequestContextHolder.put(ServerConstants.COMMAND_RESULT_KEY, commandResult);
        } else {
            ReplicantRequestContextHolder.put(ServerConstants.REQUEST_COMPLETE_KEY, "1");
            ReplicantRequestContextHolder.put(ServerConstants.COMMAND_RESULT_KEY, null);
        }
        if (LOG.isLoggable(Level.FINE)) {
            LOG.fine("Completed Replication Invocation " + invocationKey + " Thread: "
                    + Thread.currentThread().getId());
        }
    }

    @NonNull
    @Override
    public SystemSchema getSystemSchema() {
        return _serverAdapter.getSystemSchema();
    }

    @SuppressWarnings("resource")
    @Override
    public void invalidateSession(@NonNull final ReplicantSession session) {
        final boolean removed;
        _lock.writeLock().lock();
        try {
            removed = _sessions.remove(session.getReplicantSessionId(), session);
        } finally {
            _lock.writeLock().unlock();
        }
        // Close callbacks can acquire application locks held by callers reading this registry.
        if (removed) {
            session.close();
        }
        if (LOG.isLoggable(removed ? Level.INFO : Level.FINE)) {
            LOG.log(
                    removed ? Level.INFO : Level.FINE,
                    "event=session.invalidate replicantSessionId=" + session.getReplicantSessionId() + " removed="
                            + removed + " sessionCount="
                            + getSessions().size());
        }
    }

    @Override
    @Nullable
    public ReplicantSession getSession(@NonNull final String replicantSessionId) {
        _lock.readLock().lock();
        try {
            return _sessions.get(replicantSessionId);
        } finally {
            _lock.readLock().unlock();
        }
    }

    @NonNull
    Set<ReplicantSession> getSessions() {
        _lock.readLock().lock();
        try {
            return new HashSet<>(_sessions.values());
        } finally {
            _lock.readLock().unlock();
        }
    }

    @Override
    @NonNull
    public ReplicantSession createSession(
            @NonNull final Session webSocketSession,
            @NonNull final ReplicantSessionAuthorization authorization,
            final Consumer<ReplicantSession> onSendFailure) {
        final var session = new ReplicantSession(webSocketSession, authorization, onSendFailure);
        var sessionCount = 0;
        _lock.writeLock().lock();
        try {
            _sessions.put(session.getReplicantSessionId(), session);
            sessionCount = _sessions.size();
        } finally {
            _lock.writeLock().unlock();
        }
        if (LOG.isLoggable(Level.INFO)) {
            LOG.log(
                    Level.INFO,
                    "event=session.create replicantSessionId=" + session.getReplicantSessionId()
                            + " webSocketSessionId="
                            + webSocketSession.getId() + " sessionCount="
                            + sessionCount);
        }
        return session;
    }

    @SuppressWarnings({"WeakerAccess", "unused"})
    public void pingSessions() {
        if (!_lock.readLock().tryLock()) {
            return;
        }
        final List<ReplicantSession> sessions;
        try {
            sessions = new ArrayList<>(_sessions.values());
        } finally {
            _lock.readLock().unlock();
        }
        for (final var session : sessions) {
            if (LOG.isLoggable(Level.FINEST)) {
                LOG.finest("Pinging websocket for Replicant Session ID " + session.getReplicantSessionId());
            }
            session.retryFailedClose();
            session.pingTransport();
        }
    }

    /**
     * Remove all sessions and force them to reconnect.
     */
    @SuppressWarnings("WeakerAccess")
    public void removeAllSessions() {
        if (!_lock.writeLock().tryLock()) {
            return;
        }
        final List<ReplicantSession> sessionsToRemove;
        try {
            sessionsToRemove = new ArrayList<>(_sessions.values());
        } finally {
            _lock.writeLock().unlock();
        }
        for (final var session : sessionsToRemove) {
            // Keep the session discoverable until transport close callbacks have run.
            session.close();
            _lock.writeLock().lock();
            try {
                _sessions.remove(session.getReplicantSessionId(), session);
            } finally {
                _lock.writeLock().unlock();
            }
        }
        if (LOG.isLoggable(Level.INFO) && !sessionsToRemove.isEmpty()) {
            LOG.log(
                    Level.INFO,
                    "event=session.removeAll removedCount=" + sessionsToRemove.size() + " sessionCount="
                            + getSessions().size());
        }
    }

    /**
     * Remove sessions that are associated with a closed WebSocket.
     */
    @SuppressWarnings("WeakerAccess")
    public void removeClosedSessions() {
        var removedCount = 0;
        var sessionCount = 0;
        if (_lock.writeLock().tryLock()) {
            try {
                final var iterator = _sessions.entrySet().iterator();
                while (iterator.hasNext()) {
                    final var session = iterator.next().getValue();
                    if (!session.isWebSocketOpen()) {
                        iterator.remove();
                        removedCount++;
                    }
                }
                sessionCount = _sessions.size();
            } finally {
                _lock.writeLock().unlock();
            }
        }
        if (LOG.isLoggable(Level.FINE) && removedCount > 0) {
            LOG.log(
                    Level.FINE,
                    "event=session.removeClosed removedCount=" + removedCount + " sessionCount=" + sessionCount);
        }
    }

    /**
     * Queue a complete fresh Change Set for a Cacheable Dataset Subscription request.
     * The requesting service must NOT have made any other changes that will be sent to the
     * client, otherwise this Change Set will be discarded.
     * This can also be sent when the Dataset Address was invalidated, in which case the Dataset Cache Version is null.
     *
     * @param session             the session.
     * @param datasetCacheVersion the opaque Dataset Cache Version, or null for invalidation.
     * @param changeSet           the complete Change Set to send.
     */
    private void queueCacheableDatasetChangeSet(
            @NonNull final ReplicantSession session,
            @Nullable final String datasetCacheVersion,
            @NonNull final ChangeSet changeSet) {
        final var requestId = (Integer) _registry.getResource(ServerConstants.REQUEST_ID_KEY);
        _registry.putResource(ServerConstants.REQUEST_COMPLETE_KEY, "0");
        _registry.putResource(ServerConstants.DATASET_CACHE_ENTRY_HANDLED_KEY, "1");
        _broker.queueChangeSet(session, true, requestId, null, datasetCacheVersion, Collections.emptyList(), changeSet);
    }

    private boolean saveEntityChangeCandidates(
            @Nullable final String replicantSessionId,
            @Nullable final Integer requestId,
            @Nullable final JsonValue commandResult,
            @NonNull final Collection<EntityChangeCandidate> entityChangeCandidates,
            @Nullable final ChangeSet initiatingSessionChangeSet) {
        var impactsInitiator = false;

        // Invalidate Dataset Cache Entries affected by each Entity Change Candidate.
        for (final var entityChangeCandidate : entityChangeCandidates) {
            invalidateAffectedDatasetCacheEntries(entityChangeCandidate);
        }

        // TODO: Rewrite this so that we add clients to indexes rather than searching through everyone for each change!
        for (final var session : getSessions()) {
            final var isInitiator = Objects.equals(session.getReplicantSessionId(), replicantSessionId);
            if (isInitiator) {
                // The initiator has been impacted, even if the underlying session has been closed
                // so bring this logic outside of the session.isOpen() guard.
                impactsInitiator = true;
            }
            if (session.isOpen()) {
                final var changeSet = new ChangeSet();
                if (isInitiator) {
                    if (null != initiatingSessionChangeSet) {
                        changeSet.setDeliveryRequired(initiatingSessionChangeSet.isDeliveryRequired());
                        changeSet.merge(initiatingSessionChangeSet.getEntityChanges());
                        changeSet.mergeSubscriptionChanges(initiatingSessionChangeSet.getSubscriptionChanges());
                    }

                    /*
                     * We mark this as Delivery Required and as impacting the initiator because we no longer know
                     * whether the action did result in an Entity Change that needs to be sent to the client as routing
                     * occurs in a separate thread. This change here now means every rpc will be paired with a Change
                     * Set even if it is empty. This is acceptable in the short term as we expect to remove external rpc
                     * at a later stage and move all rpc onto the Replicant transport.
                     */
                    if (null == _registry.getResource(ServerConstants.DATASET_CACHE_ENTRY_HANDLED_KEY)) {
                        // Skip the scenario where a Cacheable Dataset Change Set has already been queued.
                        changeSet.setDeliveryRequired(true);
                    }
                }
                final var fromSubscriptionRequest =
                        null != _registry.getResource(ServerConstants.SUBSCRIPTION_REQUEST_KEY);
                _broker.queueChangeSet(
                        session,
                        fromSubscriptionRequest,
                        isInitiator ? requestId : null,
                        isInitiator ? commandResult : null,
                        null,
                        entityChangeCandidates,
                        changeSet);
            }
        }

        return impactsInitiator;
    }

    @Override
    public boolean sendChangeSet(@NonNull final ReplicantSession session, @NonNull final Packet packet) {
        final var sent = new AtomicBoolean();
        try {
            return session.runIfValid(() -> sent.set(sendAuthorizedChangeSet(session, packet))) && sent.get();
        } catch (final java.io.IOException e) {
            session.close(new CloseReason(CloseReason.CloseCodes.UNEXPECTED_CONDITION, "Authorization gate failed"));
            return false;
        }
    }

    private boolean sendAuthorizedChangeSet(@NonNull final ReplicantSession session, @NonNull final Packet packet) {
        final var incomingEntityCount = packet.entityChangeCandidates().size()
                + packet.changeSet().getEntityChanges().size();
        final var incomingSubscriptionDependencies = packet.entityChangeCandidates().stream()
                        .map(EntityChangeCandidate::getSubscriptionDependencyCandidates)
                        .filter(Objects::nonNull)
                        .flatMap(Collection::stream)
                        .distinct()
                        .count()
                + packet.changeSet().getEntityChanges().stream()
                        .map(change -> change.getEntityChangeCandidate().getSubscriptionDependencyCandidates())
                        .filter(Objects::nonNull)
                        .flatMap(Collection::stream)
                        .distinct()
                        .count();

        _serverAdapter.preSendChangeSet(session, packet);

        final var requestId = packet.requestId();
        final var commandResult = packet.commandResult();
        final var datasetCacheVersion = packet.datasetCacheVersion();
        final var entityChangeCandidates = packet.entityChangeCandidates();
        final var changeSet = packet.changeSet();

        assert null == commandResult || null != requestId;
        if (!session.isOpen()) {
            if (LOG.isLoggable(Level.FINE)) {
                LOG.log(
                        Level.FINE,
                        "event=session.change.skip reason=sessionClosed replicantSessionId="
                                + session.getReplicantSessionId() + " requestId="
                                + requestId + " incomingEntityCount="
                                + incomingEntityCount + " incomingSubscriptionDependencyCount="
                                + incomingSubscriptionDependencies + " fromSubscriptionRequest="
                                + packet.fromSubscriptionRequest());
            }
            return false;
        }
        final var datasetCacheEntryAddress = packet.datasetCacheEntryAddress();
        if (null != datasetCacheEntryAddress) {
            if (!session.isSubscriptionPresent(datasetCacheEntryAddress)) {
                return false;
            }
            return session.sendText(JsonEncoder.encodeUseDatasetCacheEntryMessage(
                    datasetCacheEntryAddress, Objects.requireNonNull(datasetCacheVersion), requestId));
        }
        final var hasDeletes = entityChangeCandidates.stream().anyMatch(EntityChangeCandidate::isDelete);
        final var datasetRootDeletedDatasetAddresses = hasDeletes
                ? collectRootDeletedDatasetAddresses(entityChangeCandidates, session)
                : Collections.<DatasetAddress>emptySet();
        if (hasDeletes) {
            preserveOwnedSubscriptionDependenciesBeforeDelete(
                    entityChangeCandidates, session, changeSet, datasetRootDeletedDatasetAddresses);
        }
        routeEntityChangeCandidates(entityChangeCandidates, session, changeSet);

        // A Subscription Operation that queues a Dataset Cache Entry reference still reaches this point.
        // Its Change Set has no changes and Delivery Required is false, so shouldDeliver() returns false.
        if (changeSet.shouldDeliver()) {
            final var start = System.nanoTime();

            final var expandCycleCount =
                    completeEntityChangeProcessing(session, changeSet, datasetRootDeletedDatasetAddresses);
            final var end = System.nanoTime();
            final var expansionDuration = (end - start) / 1000000;

            // This log level should be fine but leaving it here as INFO to make it easy to assess current production
            // issues.
            final var level = expansionDuration > 1000 ? Level.SEVERE : Level.INFO;
            if (LOG.isLoggable(level)) {
                final var outgoingEntityCount = changeSet.getEntityChanges().size();
                final var outgoingSubscriptionDependencies = changeSet.getEntityChanges().stream()
                        .map(change -> change.getEntityChangeCandidate().getSubscriptionDependencyCandidates())
                        .filter(Objects::nonNull)
                        .flatMap(Collection::stream)
                        .distinct()
                        .count();
                final var actions = changeSet.getSubscriptionChanges().stream()
                        .map(JsonEncoder::toDescriptor)
                        .toList();
                LOG.log(
                        level,
                        "event=session.change.send replicantSessionId=" + session.getReplicantSessionId()
                                + " requestId="
                                + requestId + " datasetCacheVersion="
                                + datasetCacheVersion + " fromSubscriptionRequest="
                                + packet.fromSubscriptionRequest() + " incomingEntityCount="
                                + incomingEntityCount + " incomingSubscriptionDependencyCount="
                                + incomingSubscriptionDependencies + " outgoingEntityCount="
                                + outgoingEntityCount + " outgoingSubscriptionDependencyCount="
                                + outgoingSubscriptionDependencies + " expandCycleCount="
                                + expandCycleCount + " expandTimeMs="
                                + expansionDuration + " subscriptionChanges="
                                + actions);
            }
            return session.sendChangeSet(requestId, commandResult, datasetCacheVersion, changeSet);
        } else {
            if (LOG.isLoggable(Level.FINE)) {
                LOG.log(
                        Level.FINE,
                        "event=session.change.skip reason=noContent replicantSessionId="
                                + session.getReplicantSessionId() + " requestId="
                                + requestId + " datasetCacheVersion="
                                + datasetCacheVersion + " fromSubscriptionRequest="
                                + packet.fromSubscriptionRequest() + " incomingEntityCount="
                                + incomingEntityCount + " incomingSubscriptionDependencyCount="
                                + incomingSubscriptionDependencies + " entityChangeCandidateCount="
                                + entityChangeCandidates.size() + " entityChangeCount="
                                + changeSet.getEntityChanges().size() + " subscriptionChangeCount="
                                + changeSet.getSubscriptionChanges().size());
            }
            return false;
        }
    }

    private int completeEntityChangeProcessing(
            @NonNull final ReplicantSession session,
            @NonNull final ChangeSet changeSet,
            @NonNull final Set<DatasetAddress> datasetRootDeletedDatasetAddresses) {
        var expandCycleCount = 0;
        try {
            final var pending = new HashSet<PendingSubscriptionDependency>();

            while (true) {
                if (LOG.isLoggable(Level.FINE)) {
                    LOG.log(
                            Level.FINE,
                            "event=session.change.send.expand replicantSessionId=" + session.getReplicantSessionId()
                                    + " cycle="
                                    + expandCycleCount
                                    + " changes="
                                    + changeSet.getEntityChanges().size()
                                    + " subscriptionChanges="
                                    + changeSet.getSubscriptionChanges().stream()
                                            .map(JsonEncoder::toDescriptor)
                                            .toList()
                                    + " pending="
                                    + pending.stream()
                                            .map(e -> e.targetDatasetAddress().toString())
                                            .toList());
                }
                expandCycleCount++;
                collectSubscriptionDependenciesToFollow(
                        session, changeSet, pending, datasetRootDeletedDatasetAddresses);
                if (pending.isEmpty()) {
                    break;
                }
                final var entry = pending.stream()
                        .min(Comparator.comparing(PendingSubscriptionDependency::targetDatasetAddress))
                        .orElseThrow();
                final var targetDatasetAddress = entry.targetDatasetAddress();
                final var toSubscribe = targetDatasetAddress.hasDatasetRootId()
                        ? pending.stream()
                                .filter(a -> a.targetDatasetAddress().datasetId() == targetDatasetAddress.datasetId()
                                        && Objects.equals(a.filterParameter(), entry.filterParameter()))
                                .toList()
                        : Collections.singletonList(entry);
                final var datasetAddresses = toSubscribe.stream()
                        .map(PendingSubscriptionDependency::targetDatasetAddress)
                        .toList();
                doSubscribe(session, datasetAddresses, entry.filterParameter(), changeSet, SubscriptionMode.IMPLICIT);
                toSubscribe.forEach(pending::remove);
                for (final var e : toSubscribe) {
                    final var sourceSubscription = session.getSubscription(e.sourceDatasetAddress());
                    final var targetSubscription = session.getSubscription(e.targetDatasetAddress());
                    InvariantUtil.assertConcreteDatasetAddress(getSystemSchema(), sourceSubscription.datasetAddress());
                    InvariantUtil.assertConcreteDatasetAddress(getSystemSchema(), targetSubscription.datasetAddress());
                    session.recordSubscriptionDependency(sourceSubscription, targetSubscription, e.owner());
                }
            }
        } catch (final Exception e) {
            // This can occur when there is an error accessing the database
            if (LOG.isLoggable(Level.INFO)) {
                LOG.log(
                        Level.INFO,
                        "Error invoking expandSubscriptionDependencies for Replicant Session ID "
                                + session.getReplicantSessionId(),
                        e);
            }
            session.close(new CloseReason(
                    CloseReason.CloseCodes.UNEXPECTED_CONDITION, "Expanding Subscription Dependencies failed"));
        }
        return expandCycleCount;
    }

    /**
     * Collect a list of Subscription Dependencies in the Change Set that may need to be followed.
     */
    private void collectSubscriptionDependenciesToFollow(
            @NonNull final ReplicantSession session,
            @NonNull final ChangeSet changeSet,
            @NonNull final Set<PendingSubscriptionDependency> targets,
            @NonNull final Set<DatasetAddress> datasetRootDeletedDatasetAddresses) {
        for (final var change : changeSet.getEntityChanges()) {
            final var entityChangeCandidate = change.getEntityChangeCandidate();
            if (entityChangeCandidate.isUpdate()) {
                final var owner = SubscriptionDependencyOwner.entity(
                        entityChangeCandidate.getEntityTypeId(), entityChangeCandidate.getEntityId());
                for (final var sourceDatasetAddress : change.getDatasetAddresses()) {
                    final var sourceSubscription = session.findSubscription(sourceDatasetAddress);
                    if (null != sourceSubscription) {
                        final var desiredTargets =
                                resolveDesiredSubscriptionDependencyTargets(entityChangeCandidate, sourceSubscription);
                        desiredTargets.keySet().removeAll(datasetRootDeletedDatasetAddresses);
                        reconcileOwnedSubscriptionDependencies(
                                session, sourceSubscription, owner, desiredTargets, changeSet, targets);
                    }
                }
            }
        }
    }

    private boolean matchesSourceDatasetAddress(
            @NonNull final DatasetAddressCandidate candidate, @NonNull final DatasetAddress datasetAddress) {
        if (candidate instanceof DatasetAddressTemplate template) {
            return template.matches(datasetAddress);
        } else {
            return candidate.equals(datasetAddress);
        }
    }

    @NonNull
    private DatasetAddress resolveTargetDatasetAddress(
            @NonNull final EntityChangeCandidate entityChangeCandidate,
            @NonNull final DatasetAddress sourceDatasetAddress,
            @Nullable final JsonObject sourceFilterParameter,
            @NonNull final DatasetAddressCandidate targetDatasetAddressCandidate,
            @Nullable final JsonObject targetFilterParameter) {
        if (targetDatasetAddressCandidate instanceof DatasetAddressTemplate targetDatasetAddressTemplate) {
            assert entityChangeCandidate.isUpdate();
            final var datasetKey = _serverAdapter.deriveTargetDatasetKey(
                    entityChangeCandidate,
                    sourceDatasetAddress,
                    sourceFilterParameter,
                    targetDatasetAddressTemplate,
                    targetFilterParameter);
            final var concreteTargetDatasetAddress = DatasetAddress.of(
                    targetDatasetAddressTemplate.datasetId(), targetDatasetAddressTemplate.datasetRootId(), datasetKey);
            InvariantUtil.assertConcreteDatasetAddress(getSystemSchema(), concreteTargetDatasetAddress);
            return concreteTargetDatasetAddress;
        } else {
            final var targetDatasetAddress = (DatasetAddress) targetDatasetAddressCandidate;
            InvariantUtil.assertConcreteDatasetAddress(getSystemSchema(), targetDatasetAddress);
            return targetDatasetAddress;
        }
    }

    /**
     * Resolve the desired downstream targets for the source Subscription from the entity-owned Subscription Dependency
     * Candidates in the Entity Change Candidate.
     */
    @NonNull
    private Map<DatasetAddress, JsonObject> resolveDesiredSubscriptionDependencyTargets(
            @NonNull final EntityChangeCandidate entityChangeCandidate,
            @NonNull final Subscription sourceSubscription) {
        final var desiredTargets = new LinkedHashMap<DatasetAddress, JsonObject>();
        final var subscriptionDependencies = entityChangeCandidate.getSubscriptionDependencyCandidates();
        if (null != subscriptionDependencies) {
            for (final var subscriptionDependency : subscriptionDependencies) {
                InvariantUtil.assertSubscriptionDependencyCandidate(getSystemSchema(), subscriptionDependency);
                if (matchesSourceDatasetAddress(
                        subscriptionDependency.sourceDatasetAddressCandidate(), sourceSubscription.datasetAddress())) {
                    final var resolved = resolveSubscriptionDependencyIfRequired(
                            entityChangeCandidate, sourceSubscription, subscriptionDependency);
                    if (null != resolved) {
                        final var existing =
                                desiredTargets.putIfAbsent(resolved.targetDatasetAddress(), resolved.filterParameter());
                        assert null == existing || Objects.equals(existing, resolved.filterParameter());
                    }
                }
            }
        }
        return desiredTargets;
    }

    private void reconcileOwnedSubscriptionDependencies(
            @NonNull final ReplicantSession session,
            @NonNull final Subscription sourceSubscription,
            @NonNull final SubscriptionDependencyOwner owner,
            @NonNull final Map<DatasetAddress, JsonObject> desiredTargets,
            @NonNull final ChangeSet changeSet,
            @NonNull final Set<PendingSubscriptionDependency> targets) {
        final var existingTargets = new HashSet<>(sourceSubscription.getOwnedOutwardSubscriptionDependencies(owner));
        for (final var existingTarget : existingTargets) {
            if (!desiredTargets.containsKey(existingTarget)) {
                session.removeDownstreamSubscriptionDependency(sourceSubscription, owner, existingTarget, changeSet);
            }
        }

        for (final var entry : desiredTargets.entrySet()) {
            final var pending = createOrUpdatePendingSubscriptionDependency(
                    session, owner, sourceSubscription, entry.getKey(), entry.getValue(), changeSet);
            if (null != pending) {
                targets.add(pending);
            }
        }
    }

    @Nullable
    private ResolvedSubscriptionDependency resolveSubscriptionDependencyIfRequired(
            @NonNull final EntityChangeCandidate entityChangeCandidate,
            @NonNull final Subscription sourceSubscription,
            @NonNull final SubscriptionDependencyCandidate subscriptionDependency) {
        final var sourceDatasetAddress = sourceSubscription.datasetAddress();
        InvariantUtil.assertConcreteDatasetAddress(getSystemSchema(), sourceDatasetAddress);
        final var sourceFilterParameter = sourceSubscription.getFilterParameter();
        final var targetDatasetAddress = resolveTargetDatasetAddress(
                entityChangeCandidate,
                sourceDatasetAddress,
                sourceFilterParameter,
                subscriptionDependency.targetDatasetAddressCandidate(),
                subscriptionDependency.targetFilterParameter());
        InvariantUtil.assertConcreteDatasetAddress(getSystemSchema(), targetDatasetAddress);
        final var dataset = getSystemSchema().getDataset(targetDatasetAddress);
        if (!dataset.getVisibility().permitsDatasetLinkOrRequiredTypeDatasetOrigin()) {
            throw new IllegalStateException("Dataset Link targets "
                    + dataset.getName()
                    + " with "
                    + dataset.getVisibility()
                    + " Dataset Visibility, which does not permit a Dataset Link origin");
        }
        if (dataset.isParameterFiltered()) {
            final var filterParameter = subscriptionDependency.hasTargetFilterParameter()
                    ? subscriptionDependency.targetFilterParameter()
                    : _serverAdapter.deriveTargetFilterParameter(
                            entityChangeCandidate, sourceDatasetAddress, sourceFilterParameter, targetDatasetAddress);
            return _serverAdapter.shouldFollowDatasetLink(
                            sourceDatasetAddress, sourceFilterParameter, targetDatasetAddress, filterParameter)
                    ? new ResolvedSubscriptionDependency(targetDatasetAddress, filterParameter)
                    : null;
        } else {
            return new ResolvedSubscriptionDependency(targetDatasetAddress, null);
        }
    }

    @Nullable
    private PendingSubscriptionDependency createOrUpdatePendingSubscriptionDependency(
            @NonNull final ReplicantSession session,
            @NonNull final SubscriptionDependencyOwner owner,
            @NonNull final Subscription sourceSubscription,
            @NonNull final DatasetAddress targetDatasetAddress,
            @Nullable final JsonObject filterParameter,
            @NonNull final ChangeSet changeSet) {
        final var targetSubscription = session.findSubscription(targetDatasetAddress);
        if (null == targetSubscription) {
            return new PendingSubscriptionDependency(
                    owner, sourceSubscription.datasetAddress(), targetDatasetAddress, filterParameter);
        } else {
            InvariantUtil.assertConcreteDatasetAddress(getSystemSchema(), sourceSubscription.datasetAddress());
            InvariantUtil.assertConcreteDatasetAddress(getSystemSchema(), targetSubscription.datasetAddress());
            if (FilterParameterUtil.filterParametersEqual(filterParameter, targetSubscription.getFilterParameter())) {
                session.recordSubscriptionDependency(sourceSubscription, targetSubscription, owner);
                return null;
            } else if (getSystemSchema().getDataset(targetDatasetAddress).hasUpdatableFilterParameter()) {
                return new PendingSubscriptionDependency(
                        owner, sourceSubscription.datasetAddress(), targetDatasetAddress, filterParameter);
            } else {
                session.removeDownstreamSubscriptionDependency(
                        sourceSubscription, owner, targetDatasetAddress, changeSet);
                if (session.isSubscriptionPresent(targetDatasetAddress)) {
                    throw fixedFilterParameterUpdateException(
                            getSystemSchema().getDataset(targetDatasetAddress),
                            targetDatasetAddress,
                            targetSubscription.getFilterParameter(),
                            filterParameter);
                }
                return new PendingSubscriptionDependency(
                        owner, sourceSubscription.datasetAddress(), targetDatasetAddress, filterParameter);
            }
        }
    }

    private void routeEntityChangeCandidates(
            @NonNull final Collection<EntityChangeCandidate> entityChangeCandidates,
            @NonNull final ReplicantSession session,
            @NonNull final ChangeSet changeSet) {
        for (final var entityChangeCandidate : entityChangeCandidates) {
            processEntityChangeCandidateRemovalSideEffects(entityChangeCandidate, session, changeSet);
        }

        for (final var entityChangeCandidate : entityChangeCandidates) {
            routeEntityChangeCandidate(entityChangeCandidate, session, changeSet);
        }
    }

    private void preserveOwnedSubscriptionDependenciesBeforeDelete(
            @NonNull final Collection<EntityChangeCandidate> entityChangeCandidates,
            @NonNull final ReplicantSession session,
            @NonNull final ChangeSet changeSet,
            @NonNull final Set<DatasetAddress> datasetRootDeletedDatasetAddresses) {
        for (final var entityChangeCandidate : entityChangeCandidates) {
            if (entityChangeCandidate.isUpdate()) {
                preserveOwnedSubscriptionDependenciesFromEntityChangeCandidate(
                        entityChangeCandidate, session, datasetRootDeletedDatasetAddresses);
            }
        }
        for (final var change : changeSet.getEntityChanges()) {
            final var entityChangeCandidate = change.getEntityChangeCandidate();
            if (entityChangeCandidate.isUpdate()) {
                final var owner = SubscriptionDependencyOwner.entity(
                        entityChangeCandidate.getEntityTypeId(), entityChangeCandidate.getEntityId());
                for (final var sourceDatasetAddress : change.getDatasetAddresses()) {
                    final var sourceSubscription = session.findSubscription(sourceDatasetAddress);
                    if (null != sourceSubscription) {
                        preserveOwnedSubscriptionDependenciesForSourceSubscription(
                                entityChangeCandidate,
                                session,
                                sourceSubscription,
                                owner,
                                datasetRootDeletedDatasetAddresses);
                    }
                }
            }
        }
    }

    @NonNull
    private Set<DatasetAddress> collectRootDeletedDatasetAddresses(
            @NonNull final Collection<EntityChangeCandidate> entityChangeCandidates,
            @NonNull final ReplicantSession session) {
        final var datasetRootDeletedDatasetAddresses = new HashSet<DatasetAddress>();
        final var systemSchema = getSystemSchema();
        final var instanceDatasetCount = systemSchema.getInstanceDatasetCount();
        for (final var entityChangeCandidate : entityChangeCandidates) {
            if (entityChangeCandidate.isDelete()) {
                for (var i = 0; i < instanceDatasetCount; i++) {
                    final var dataset = systemSchema.getInstanceDatasetByIndex(i);
                    @SuppressWarnings("unchecked")
                    final var datasetRootIds = (List<Integer>)
                            entityChangeCandidate.getRoutingKeys().get(dataset.getName());
                    if (null != datasetRootIds) {
                        for (final var datasetRootId : datasetRootIds) {
                            final var datasetAddress = DatasetAddress.of(dataset.getId(), datasetRootId);
                            final var hasFilter = !dataset.isUnfiltered();
                            for (final var subscription : session.findSubscriptions(
                                    datasetAddress.datasetId(), datasetAddress.datasetRootId())) {
                                final var subscriptionDatasetAddress = subscription.datasetAddress();
                                final var filteredCandidate = hasFilter
                                        ? _serverAdapter.filterEntityChangeCandidate(
                                                session, subscriptionDatasetAddress, entityChangeCandidate)
                                        : entityChangeCandidate;
                                if (null != filteredCandidate && filteredCandidate.isDelete()) {
                                    if (isEntityChangeCandidateDatasetRoot(
                                            subscription, datasetAddress, filteredCandidate)) {
                                        datasetRootDeletedDatasetAddresses.add(subscriptionDatasetAddress);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return datasetRootDeletedDatasetAddresses;
    }

    private void preserveOwnedSubscriptionDependenciesFromEntityChangeCandidate(
            @NonNull final EntityChangeCandidate entityChangeCandidate,
            @NonNull final ReplicantSession session,
            @NonNull final Set<DatasetAddress> datasetRootDeletedDatasetAddresses) {
        final var systemSchema = getSystemSchema();
        final var datasetCount = systemSchema.getDatasetCount();
        final var owner = SubscriptionDependencyOwner.entity(
                entityChangeCandidate.getEntityTypeId(), entityChangeCandidate.getEntityId());
        for (var i = 0; i < datasetCount; i++) {
            if (systemSchema.hasDataset(i)) {
                final var dataset = systemSchema.getDataset(i);
                final var datasetAddresses =
                        deriveDatasetAddressesFromEntityChangeCandidate(dataset, entityChangeCandidate);
                if (null != datasetAddresses) {
                    final var hasFilter = !dataset.isUnfiltered();
                    for (final var datasetAddress : datasetAddresses) {
                        for (final var subscription :
                                session.findSubscriptions(datasetAddress.datasetId(), datasetAddress.datasetRootId())) {
                            final var subscriptionDatasetAddress = subscription.datasetAddress();
                            final var filteredCandidate = hasFilter
                                    ? _serverAdapter.filterEntityChangeCandidate(
                                            session, subscriptionDatasetAddress, entityChangeCandidate)
                                    : entityChangeCandidate;
                            if (null != filteredCandidate) {
                                preserveOwnedSubscriptionDependenciesForSourceSubscription(
                                        entityChangeCandidate,
                                        session,
                                        subscription,
                                        owner,
                                        datasetRootDeletedDatasetAddresses);
                            }
                        }
                    }
                }
            }
        }
    }

    private void preserveOwnedSubscriptionDependenciesForSourceSubscription(
            @NonNull final EntityChangeCandidate entityChangeCandidate,
            @NonNull final ReplicantSession session,
            @NonNull final Subscription sourceSubscription,
            @NonNull final SubscriptionDependencyOwner owner,
            @NonNull final Set<DatasetAddress> datasetRootDeletedDatasetAddresses) {
        if (!datasetRootDeletedDatasetAddresses.contains(sourceSubscription.datasetAddress())) {
            final var desiredTargets =
                    resolveDesiredSubscriptionDependencyTargets(entityChangeCandidate, sourceSubscription);
            for (final var entry : desiredTargets.entrySet()) {
                final var targetSubscription = session.findSubscription(entry.getKey());
                if (null != targetSubscription) {
                    // An update can point at a Dataset whose Dataset Address is invalidated by the same packet;
                    // Dataset Address Invalidation semantics must win.
                    if (!datasetRootDeletedDatasetAddresses.contains(targetSubscription.datasetAddress())
                            && FilterParameterUtil.filterParametersEqual(
                                    entry.getValue(), targetSubscription.getFilterParameter())) {
                        session.recordSubscriptionDependency(sourceSubscription, targetSubscription, owner);
                    }
                }
            }
        }
    }

    @Override
    public void subscribe(
            @NonNull final ReplicantSession session,
            final int requestId,
            @NonNull final List<DatasetAddress> datasetAddresses,
            @Nullable final JsonObject filterParameter) {
        if (InvariantUtil.isInvariantCheckingEnabled()) {
            datasetAddresses.forEach(
                    datasetAddress -> InvariantUtil.assertConcreteDatasetAddress(getSystemSchema(), datasetAddress));
        }

        final var key = "Subscribe("
                + (datasetAddresses.isEmpty()
                        ? "empty"
                        : datasetAddresses.get(0).datasetId()) + ")";
        sessionUpdateRequest(key, session, requestId, () -> {
            if (session.isOpen()) {
                final var initiatingSessionChangeSet = EntityChangeCandidateCacheUtil.getInitiatingSessionChangeSet();
                initiatingSessionChangeSet.setDeliveryRequired(true);
                datasetAddresses.forEach(
                        datasetAddress -> _serverAdapter.preSubscribe(session, datasetAddress, filterParameter));
                doSubscribe(
                        session,
                        datasetAddresses,
                        filterParameter,
                        initiatingSessionChangeSet,
                        SubscriptionMode.EXPLICIT);
            }
        });
    }

    private void doSubscribe(
            @NonNull final ReplicantSession session,
            @NonNull final List<DatasetAddress> datasetAddresses,
            @Nullable final JsonObject filterParameter,
            @NonNull final ChangeSet changeSet,
            @NonNull final SubscriptionMode mode) {
        final var uniqueDatasetAddresses = datasetAddresses.stream().distinct().toList();
        if (uniqueDatasetAddresses.isEmpty()) {
            return;
        }
        if (InvariantUtil.isInvariantCheckingEnabled()) {
            uniqueDatasetAddresses.forEach(
                    datasetAddress -> InvariantUtil.assertConcreteDatasetAddress(getSystemSchema(), datasetAddress));
        }
        final var datasetId = uniqueDatasetAddresses.get(0).datasetId();
        final var dataset = getSystemSchema().getDataset(datasetId);

        subscribeToRequiredTypeDatasets(session, dataset);

        final var newDatasetAddresses = new ArrayList<DatasetAddress>();
        // Original Filter Parameter => Dataset Addresses
        final var datasetAddressesToUpdate = new HashMap<JsonObject, List<DatasetAddress>>();

        for (final var datasetAddress : uniqueDatasetAddresses) {
            assert datasetAddress.datasetId() == datasetId;
            if (dataset.isTypeDataset()) {
                assert !datasetAddress.hasDatasetRootId();
            } else {
                assert datasetAddress.hasDatasetRootId();
            }

            final var subscription = session.findSubscription(datasetAddress);
            if (null == subscription) {
                newDatasetAddresses.add(datasetAddress);
            } else {
                if (SubscriptionMode.EXPLICIT == mode) {
                    subscription.setMode(SubscriptionMode.EXPLICIT);
                }
                final var existingFilterParameter = subscription.getFilterParameter();
                if (!FilterParameterUtil.filterParametersEqual(filterParameter, existingFilterParameter)) {
                    datasetAddressesToUpdate
                            .computeIfAbsent(existingFilterParameter, k -> new ArrayList<>())
                            .add(datasetAddress);
                }
            }
        }

        if (!newDatasetAddresses.isEmpty()) {
            if (dataset.isCacheable()) {
                // Only Type Datasets can be Cacheable Datasets at present; Instance Datasets require more plumbing.
                assert dataset.isTypeDataset();
                // Only Unfiltered Datasets can currently be Cacheable Datasets.
                assert dataset.isUnfiltered();
                for (final var newDatasetAddress : newDatasetAddresses) {
                    subscribeToCachedDataset(session, newDatasetAddress, filterParameter, changeSet, mode);
                }
            } else {
                _serverAdapter.collectSubscriptionData(session, newDatasetAddresses, filterParameter, changeSet, mode);
            }
        }
        if (!datasetAddressesToUpdate.isEmpty()) {
            assert !dataset.isCacheable();
            for (final var update : datasetAddressesToUpdate.entrySet()) {
                final var originalFilterParameter = update.getKey();
                final var updateDatasetAddresses = update.getValue();

                if (dataset.hasUpdatableFilterParameter()) {
                    _serverAdapter.collectSubscriptionDataForFilterParameterChange(
                            session,
                            updateDatasetAddresses,
                            originalFilterParameter,
                            Objects.requireNonNull(filterParameter),
                            changeSet);
                } else {
                    throw fixedFilterParameterUpdateException(
                            dataset, updateDatasetAddresses.get(0), originalFilterParameter, filterParameter);
                }
            }
        }
    }

    @Override
    public void setDatasetCacheVersions(
            @NonNull final ReplicantSession session, @NonNull final Map<DatasetAddress, String> datasetCacheVersions) {
        sessionLockingRequest(
                "setDatasetCacheVersions()",
                session,
                null,
                () -> session.setDatasetCacheVersions(datasetCacheVersions));
    }

    @SuppressWarnings("SameParameterValue")
    private void subscribe(
            @NonNull final ReplicantSession session,
            @NonNull final DatasetAddress datasetAddress,
            @NonNull final SubscriptionMode mode,
            @Nullable final JsonObject filterParameter,
            @NonNull final ChangeSet changeSet) {
        final var dataset = getSystemSchema().getDataset(datasetAddress);

        if (session.isSubscriptionPresent(datasetAddress)) {
            final var subscription = session.getSubscription(datasetAddress);
            if (SubscriptionMode.EXPLICIT == mode) {
                subscription.setMode(SubscriptionMode.EXPLICIT);
            }
            if (dataset.hasUpdatableFilterParameter()) {
                doSubscribe(session, Collections.singletonList(datasetAddress), filterParameter, changeSet, mode);
            } else if (dataset.hasFixedFilterParameter()) {
                final var existingFilterParameter = subscription.getFilterParameter();
                if (!FilterParameterUtil.filterParametersEqual(filterParameter, existingFilterParameter)) {
                    throw fixedFilterParameterUpdateException(
                            dataset, subscription.datasetAddress(), existingFilterParameter, filterParameter);
                }
            }
        } else {
            doSubscribe(session, Collections.singletonList(datasetAddress), filterParameter, changeSet, mode);
        }
    }

    private void subscribeToRequiredTypeDatasets(
            @NonNull final ReplicantSession session, @NonNull final Dataset dataset) {
        final var requiredTypeDatasets = dataset.getRequiredTypeDatasets();
        if (LOG.isLoggable(Level.FINE) && requiredTypeDatasets.length > 0) {
            LOG.log(
                    Level.FINE,
                    "Subscribing to " + dataset.getName()
                            + " which has "
                            + requiredTypeDatasets.length
                            + " Required Type Datasets. "
                            + Arrays.stream(requiredTypeDatasets)
                                    .map(Dataset::getName)
                                    .collect(Collectors.joining(",")));
        }
        for (final var requiredTypeDataset : requiredTypeDatasets) {
            assert requiredTypeDataset.isTypeDataset();
            // At the moment we propagate no Filter Parameters.
            assert requiredTypeDataset.isUnfiltered();
            final var datasetAddress = DatasetAddress.of(requiredTypeDataset.getId());

            // This check is sufficient because Required Type Datasets are retained in Implicit Subscription Mode and
            // have no Filter Parameters that can change.
            if (!session.isSubscriptionPresent(datasetAddress)) {
                final var requestId = (Integer) _registry.getResource(ServerConstants.REQUEST_ID_KEY);
                final var requestComplete = (String) _registry.getResource(ServerConstants.REQUEST_COMPLETE_KEY);
                final var commandResult = (String) _registry.getResource(ServerConstants.COMMAND_RESULT_KEY);
                final var requestDatasetCacheEntryHandled =
                        (String) _registry.getResource(ServerConstants.DATASET_CACHE_ENTRY_HANDLED_KEY);

                _registry.putResource(ServerConstants.REQUEST_ID_KEY, null);
                _registry.putResource(ServerConstants.REQUEST_COMPLETE_KEY, null);
                _registry.putResource(ServerConstants.COMMAND_RESULT_KEY, null);
                _registry.putResource(ServerConstants.DATASET_CACHE_ENTRY_HANDLED_KEY, null);

                final var changeSet = new ChangeSet();
                subscribe(session, datasetAddress, SubscriptionMode.IMPLICIT, null, changeSet);
                if (changeSet.shouldDeliver()) {
                    // This is a regular Change Set, so queue it for delivery.
                    _broker.queueChangeSet(session, true, null, null, null, Collections.emptyList(), changeSet);
                }

                _registry.putResource(ServerConstants.REQUEST_ID_KEY, requestId);
                _registry.putResource(ServerConstants.REQUEST_COMPLETE_KEY, requestComplete);
                _registry.putResource(ServerConstants.COMMAND_RESULT_KEY, commandResult);
                _registry.putResource(ServerConstants.DATASET_CACHE_ENTRY_HANDLED_KEY, requestDatasetCacheEntryHandled);
            }
        }
    }

    private void subscribeToCachedDataset(
            @NonNull final ReplicantSession session,
            @NonNull final DatasetAddress datasetAddress,
            @Nullable final JsonObject filterParameter,
            @NonNull final ChangeSet changeSet,
            @NonNull final SubscriptionMode mode) {
        while (true) {
            final var lookup = tryGetDatasetCacheEntry(datasetAddress);
            _datasetCacheEntriesLock.readLock().lock();
            try {
                // Invalidation may replace an entry while its data is being collected outside the registry lock.
                if (_datasetCacheEntries.get(datasetAddress) != lookup.entry()) {
                    continue;
                }
                if (lookup.available()) {
                    final var entry = lookup.entry();
                    final var version = entry.getDatasetCacheVersion();
                    if (version.equals(session.getDatasetCacheVersion(datasetAddress))) {
                        final var requestId = (Integer) _registry.getResource(ServerConstants.REQUEST_ID_KEY);
                        _broker.queueDatasetCacheEntryReference(session, requestId, datasetAddress, version);
                        _registry.putResource(ServerConstants.DATASET_CACHE_ENTRY_HANDLED_KEY, "1");
                    } else {
                        session.setDatasetCacheVersion(datasetAddress, null);
                        final var cachedChanges = new ChangeSet();
                        cachedChanges.merge(entry.getChangeSet());
                        queueCacheableDatasetChangeSet(session, version, cachedChanges);
                    }
                    final var subscription = session.createSubscription(datasetAddress, mode);
                    subscription.setFilterParameter(filterParameter);
                    for (final var requiredTypeDataset :
                            getSystemSchema().getDataset(datasetAddress).getRequiredTypeDatasets()) {
                        session.recordDatasetScopedSubscriptionDependency(
                                datasetAddress, DatasetAddress.of(requiredTypeDataset.getId()));
                    }
                } else {
                    final var invalidation = new ChangeSet();
                    invalidation.mergeSubscriptionChange(
                            datasetAddress, SubscriptionChange.Type.INVALIDATE_DATASET_ADDRESS);
                    queueCacheableDatasetChangeSet(session, null, invalidation);
                }
                changeSet.setDeliveryRequired(false);
                return;
            } finally {
                _datasetCacheEntriesLock.readLock().unlock();
            }
        }
    }

    private void invalidateDatasetCacheEntry(@NonNull final DatasetAddress datasetAddress) {
        InvariantUtil.assertConcreteDatasetAddress(getSystemSchema(), datasetAddress);
        _datasetCacheEntriesLock.writeLock().lock();
        try {
            final var invalidatedDatasetIds = new HashSet<Integer>();
            final var pendingDatasetIds = new ArrayDeque<Integer>();
            pendingDatasetIds.add(datasetAddress.datasetId());
            while (!pendingDatasetIds.isEmpty()) {
                final var datasetId = pendingDatasetIds.removeFirst();
                if (invalidatedDatasetIds.add(datasetId)) {
                    for (final var dependent :
                            getSystemSchema().getDataset(datasetId).getDependentDatasets()) {
                        pendingDatasetIds.add(dependent.getId());
                    }
                }
            }
            _datasetCacheEntries.keySet().removeIf(address -> invalidatedDatasetIds.contains(address.datasetId()));
        } finally {
            _datasetCacheEntriesLock.writeLock().unlock();
        }
    }

    /**
     * Return the Dataset Cache Entry for a Dataset Address. The entry's Change Set has been collected before this
     * method returns. Each Dataset Cache Entry uses a separate lock while its Change Set is collected.
     */
    @NonNull
    private DatasetCacheLookup tryGetDatasetCacheEntry(@NonNull final DatasetAddress datasetAddress) {
        InvariantUtil.assertConcreteDatasetAddress(getSystemSchema(), datasetAddress);
        final var dataset = getSystemSchema().getDataset(datasetAddress);
        assert dataset.isCacheable();
        // Filtered Datasets and Instance Datasets cannot currently be Cacheable Datasets.
        assert dataset.isUnfiltered();
        assert dataset.isTypeDataset();
        final DatasetCacheEntry entry;
        _datasetCacheEntriesLock.writeLock().lock();
        try {
            entry = _datasetCacheEntries.computeIfAbsent(datasetAddress, DatasetCacheEntry::new);
        } finally {
            _datasetCacheEntriesLock.writeLock().unlock();
        }
        entry.getLock().writeLock().lock();
        try {
            if (!entry.isInitialized()) {
                final var changes = new ChangeSet();
                _serverAdapter.collectSubscriptionData(
                        null, Collections.singletonList(datasetAddress), null, changes, SubscriptionMode.IMPLICIT);
                final var subscriptionChange = changes.getSubscriptionChanges().stream()
                        .filter(change -> change.datasetAddress().equals(datasetAddress))
                        .findFirst()
                        .orElseThrow();
                if (SubscriptionChange.Type.INVALIDATE_DATASET_ADDRESS == subscriptionChange.type()) {
                    return new DatasetCacheLookup(entry, false);
                }
                assert SubscriptionChange.Type.SUBSCRIBE == subscriptionChange.type();
                entry.init(changes);
            }
            return new DatasetCacheLookup(entry, true);
        } finally {
            entry.getLock().writeLock().unlock();
        }
    }

    private record DatasetCacheLookup(@NonNull DatasetCacheEntry entry, boolean available) {}

    /**
     * Clear every Dataset Cache Entry.
     */
    @Override
    public void clearDatasetCacheEntries() {
        _datasetCacheEntriesLock.writeLock().lock();
        try {
            _datasetCacheEntries.clear();
        } finally {
            _datasetCacheEntriesLock.writeLock().unlock();
        }
    }

    @Override
    public void unsubscribe(
            @NonNull final ReplicantSession session,
            final int requestId,
            @NonNull final List<DatasetAddress> datasetAddresses) {
        if (InvariantUtil.isInvariantCheckingEnabled()) {
            datasetAddresses.forEach(
                    datasetAddress -> InvariantUtil.assertConcreteDatasetAddress(getSystemSchema(), datasetAddress));
        }
        final var invocationKey = datasetAddresses.isEmpty()
                ? "BulkUnsubscribe(empty)"
                : "BulkUnsubscribe(" + datasetAddresses.get(0).datasetId() + ")";
        sessionUpdateRequest(invocationKey, session, requestId, () -> {
            if (session.isOpen()) {
                final var initiatingSessionChangeSet = EntityChangeCandidateCacheUtil.getInitiatingSessionChangeSet();
                initiatingSessionChangeSet.setDeliveryRequired(true);
                session.bulkUnsubscribe(datasetAddresses, initiatingSessionChangeSet);
            }
        });
    }

    private void invalidateAffectedDatasetCacheEntries(@NonNull final EntityChangeCandidate entityChangeCandidate) {
        final var systemSchema = getSystemSchema();
        final var datasetCount = systemSchema.getDatasetCount();
        for (var i = 0; i < datasetCount; i++) {
            if (systemSchema.hasDataset(i)) {
                final var dataset = systemSchema.getDataset(i);
                if (dataset.isCacheable()) {
                    final var datasetAddresses =
                            deriveDatasetAddressesFromEntityChangeCandidate(dataset, entityChangeCandidate);
                    if (null != datasetAddresses) {
                        for (final var datasetAddress : datasetAddresses) {
                            invalidateDatasetCacheEntry(datasetAddress);
                        }
                    }
                }
            }
        }
    }

    private void routeEntityChangeCandidate(
            @NonNull final EntityChangeCandidate entityChangeCandidate,
            @NonNull final ReplicantSession session,
            @NonNull final ChangeSet changeSet) {
        final var systemSchema = getSystemSchema();
        final var datasetCount = systemSchema.getDatasetCount();
        for (var i = 0; i < datasetCount; i++) {
            if (systemSchema.hasDataset(i)) {
                final var dataset = systemSchema.getDataset(i);
                final var datasetAddresses =
                        deriveDatasetAddressesFromEntityChangeCandidate(dataset, entityChangeCandidate);
                if (null != datasetAddresses) {
                    final var hasFilter = !dataset.isUnfiltered();
                    for (final var datasetAddress : datasetAddresses) {
                        routeEntityChangeCandidateToDatasetAddress(
                                datasetAddress, entityChangeCandidate, session, changeSet, hasFilter);
                    }
                }
            }
        }
    }

    @Nullable
    private List<DatasetAddress> deriveDatasetAddressesFromEntityChangeCandidate(
            @NonNull final Dataset dataset, @NonNull final EntityChangeCandidate entityChangeCandidate) {
        if (dataset.isInstanceDataset()) {
            @SuppressWarnings("unchecked")
            final var datasetRootIds =
                    (List<Integer>) entityChangeCandidate.getRoutingKeys().get(dataset.getName());
            if (null != datasetRootIds) {
                return datasetRootIds.stream()
                        .map(datasetRootId -> DatasetAddress.of(dataset.getId(), datasetRootId))
                        .collect(Collectors.toList());
            } else {
                return null;
            }
        } else {
            if (entityChangeCandidate.getRoutingKeys().containsKey(dataset.getName())) {
                return Collections.singletonList(DatasetAddress.of(dataset.getId()));
            } else {
                return null;
            }
        }
    }

    private void routeEntityChangeCandidateToDatasetAddress(
            @NonNull final DatasetAddress datasetAddress,
            @NonNull final EntityChangeCandidate entityChangeCandidate,
            @NonNull final ReplicantSession session,
            @NonNull final ChangeSet changeSet,
            final boolean hasFilter) {
        final var subscriptions = session.findSubscriptions(datasetAddress.datasetId(), datasetAddress.datasetRootId());
        for (final var subscription : subscriptions) {
            final var subscriptionDatasetAddress = subscription.datasetAddress();
            final var filteredCandidate = hasFilter
                    ? _serverAdapter.filterEntityChangeCandidate(
                            session, subscriptionDatasetAddress, entityChangeCandidate)
                    : entityChangeCandidate;

            if (null != filteredCandidate) {
                changeSet.merge(new EntityChange(filteredCandidate, subscriptionDatasetAddress));
            }
        }
    }

    private void processEntityChangeCandidateRemovalSideEffects(
            @NonNull final EntityChangeCandidate entityChangeCandidate,
            @NonNull final ReplicantSession session,
            @NonNull final ChangeSet changeSet) {
        final var systemSchema = getSystemSchema();
        final var instanceDatasetCount = systemSchema.getInstanceDatasetCount();
        for (var i = 0; i < instanceDatasetCount; i++) {
            final var dataset = systemSchema.getInstanceDatasetByIndex(i);
            @SuppressWarnings("unchecked")
            final var datasetRootIds =
                    (List<Integer>) entityChangeCandidate.getRoutingKeys().get(dataset.getName());
            if (null != datasetRootIds) {
                for (final var datasetRootId : datasetRootIds) {
                    final var datasetAddress = DatasetAddress.of(dataset.getId(), datasetRootId);
                    final var hasFilter =
                            !systemSchema.getInstanceDatasetByIndex(i).isUnfiltered();
                    processEntityChangeCandidateRemovalSideEffectsForDatasetAddress(
                            datasetAddress, entityChangeCandidate, session, changeSet, hasFilter);
                }
            }
        }
    }

    /**
     * Apply Dataset Root removal and Subscription Dependency side effects before routing an Entity Change Candidate.
     *
     * @param datasetAddress the Dataset Address
     * @param entityChangeCandidate the Entity Change Candidate to process
     * @param session the session for which the candidate is being processed
     * @param changeSet the Change Set for the session
     * @param hasFilter true if the Dataset has a Filter
     */
    private void processEntityChangeCandidateRemovalSideEffectsForDatasetAddress(
            @NonNull final DatasetAddress datasetAddress,
            @NonNull final EntityChangeCandidate entityChangeCandidate,
            @NonNull final ReplicantSession session,
            @NonNull final ChangeSet changeSet,
            final boolean hasFilter) {
        final var subscriptions = session.findSubscriptions(datasetAddress.datasetId(), datasetAddress.datasetRootId());
        for (final var subscription : subscriptions) {
            final var subscriptionDatasetAddress = subscription.datasetAddress();
            final var filteredCandidate = hasFilter
                    ? _serverAdapter.filterEntityChangeCandidate(
                            session, subscriptionDatasetAddress, entityChangeCandidate)
                    : entityChangeCandidate;

            if (null != filteredCandidate && filteredCandidate.isDelete()) {
                var datasetRootDeleted = false;

                // If the candidate removes the Dataset Root, unsubscribe from the Instance Dataset.
                if (isEntityChangeCandidateDatasetRoot(subscription, datasetAddress, filteredCandidate)) {
                    session.performUnsubscribe(subscription, true, true, changeSet);
                    datasetRootDeleted = null == session.findSubscription(subscriptionDatasetAddress);
                }
                if (!datasetRootDeleted) {
                    session.removeDownstreamSubscriptionDependencies(
                            subscription,
                            SubscriptionDependencyOwner.entity(
                                    filteredCandidate.getEntityTypeId(), filteredCandidate.getEntityId()),
                            changeSet);
                }
            }
        }
    }

    private boolean isEntityChangeCandidateDatasetRoot(
            @NonNull final Subscription subscription,
            @NonNull final DatasetAddress datasetAddress,
            @NonNull final EntityChangeCandidate entityChangeCandidate) {
        final var dataset = getSystemSchema().getDataset(subscription.datasetAddress());
        return dataset.isInstanceDataset()
                && dataset.getDatasetRootEntityTypeId() == entityChangeCandidate.getEntityTypeId()
                && Objects.equals(datasetAddress.datasetRootId(), entityChangeCandidate.getEntityId());
    }

    @NonNull
    private AttemptedToUpdateFixedFilterParameterException fixedFilterParameterUpdateException(
            @NonNull final Dataset dataset,
            @NonNull final DatasetAddress datasetAddress,
            @Nullable final JsonObject existingFilterParameter,
            @Nullable final JsonObject newFilterParameter) {
        return new AttemptedToUpdateFixedFilterParameterException(
                "Attempted to update the Fixed Filter Parameter for Dataset Address " + datasetAddress + " from "
                        + existingFilterParameter + " to "
                        + newFilterParameter + " on Dataset "
                        + dataset.getName()
                        + ". Unsubscribe and resubscribe to replace the Subscription.");
    }

    private record ResolvedSubscriptionDependency(
            @NonNull DatasetAddress targetDatasetAddress,
            @Nullable JsonObject filterParameter) {}
}
