package replicant.server.ee;

import static org.mockito.Mockito.*;
import static org.testng.Assert.*;

import java.io.IOException;
import java.io.StringReader;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import javax.enterprise.event.Event;
import javax.json.Json;
import javax.json.JsonObject;
import javax.websocket.CloseReason;
import javax.websocket.RemoteEndpoint;
import javax.websocket.Session;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;
import replicant.server.DatasetAddress;
import replicant.server.transport.Dataset;
import replicant.server.transport.ReplicantSession;
import replicant.server.transport.ReplicantSessionAuthorization;
import replicant.server.transport.ReplicantSessionManager;
import replicant.server.transport.ReplicantSessionManagerImpl;
import replicant.server.transport.SystemSchema;
import replicant.shared.Messages;

public final class ReplicantEndpointTest {
    @Test
    public void onOpen_createsSessionAndSendsSessionCreated() throws Exception {
        final var fixture = newFixture();

        fixture.endpoint.onOpen(fixture.session);

        verify(fixture.sessionManager).createSession(eq(fixture.session), eq(fixture.authorization), any());
        verify(fixture.addedEvent).fire(new ReplicantSessionAdded(fixture.replicantSessionId));

        final var response = getLastSentMessage(fixture);
        assertEquals(response.getString(Messages.Common.TYPE), Messages.S2C_Type.SESSION_CREATED);
        assertEquals(response.getString(Messages.S2C_Common.REPLICANT_SESSION_ID), fixture.replicantSessionId);
    }

    @Test
    public void onOpen_rejectsBeforeCreatingReplicantSession() throws Exception {
        final var fixture = newFixture();
        final var authenticator =
                (ReplicantHandshakeAuthenticator) getField(fixture.endpoint, "_handshakeAuthenticator");
        when(authenticator.authenticate(fixture.session)).thenReturn(null);

        fixture.endpoint.onOpen(fixture.session);

        verify(fixture.session)
                .close(argThat(reason -> CloseReason.CloseCodes.VIOLATED_POLICY == reason.getCloseCode()));
        verify(fixture.sessionManager, never()).createSession(any(), any(), any());
        verifyNoInteractions(fixture.addedEvent);
        verify(fixture.remote, never()).sendText(anyString());
    }

    @Test
    public void failedErrorWriteRetiresSessionAndClosesOnceOutsideRequest() throws IOException {
        final var fixture = newFixture();
        final var manager = new ReplicantSessionManagerImpl();
        final var executor = mock(ExecutorService.class);
        setField(fixture.endpoint, "_sessionManager", manager);
        setField(fixture.endpoint, "_closeExecutor", executor);
        fixture.endpoint.onOpen(fixture.session);
        final var session = Objects.requireNonNull(manager.getSession(fixture.replicantSessionId));
        when(fixture.remote.sendText(anyString())).thenThrow(new IllegalStateException("Disconnected"));
        fixture.endpoint.onError(fixture.session, new IOException("Write failed"));
        assertFalse(session.isOpen());
        verify(fixture.session, never()).close();
        verify(fixture.session, never()).close(any());
        fixture.endpoint.onMessage(fixture.session, createPingCommand(1));
        verifyNoInteractions(fixture.updatedEvent);
        final var cleanup = org.mockito.ArgumentCaptor.forClass(Runnable.class);
        verify(executor).execute(cleanup.capture());
        cleanup.getValue().run();
        fixture.endpoint.onClose(fixture.session);
        assertNull(manager.getSession(fixture.replicantSessionId));
        verify(fixture.session).close();
        verify(fixture.removedEvent).fire(new ReplicantSessionRemoved(fixture.replicantSessionId));
    }

    @Test
    public void onClose_withSession() {
        final var fixture = newFixture();

        fixture.endpoint.onClose(fixture.session);

        verify(fixture.sessionManager).invalidateSession(fixture.replicantSession);
        verify(fixture.removedEvent).fire(new ReplicantSessionRemoved(fixture.replicantSessionId));
    }

    @Test
    public void onClose_withoutSession() {
        final var fixture = newFixture();
        when(fixture.sessionManager.getSession(fixture.replicantSessionId)).thenReturn(null);

        fixture.endpoint.onClose(fixture.session);

        verify(fixture.sessionManager, never()).invalidateSession(fixture.replicantSession);
    }

    @DataProvider
    public Object[][] delayedCallbackModes() {
        return new Object[][] {{"close"}, {"error"}, {"message"}};
    }

    @Test(dataProvider = "delayedCallbackModes")
    public void delayedCallbackCannotUseSameIdReplacement(final String mode) throws IOException {
        final var fixture = newFixture();
        final var manager = new ReplicantSessionManagerImpl();
        setField(fixture.endpoint, "_sessionManager", manager);
        final var original = manager.createSession(fixture.session, fixture.authorization, ReplicantSession::close);
        final var replacementSocket = mock(Session.class);
        when(replacementSocket.getId()).thenReturn(fixture.replicantSessionId);
        when(replacementSocket.isOpen()).thenReturn(true);
        final var replacementAuthorization = mock(ReplicantSessionAuthorization.class);
        doAnswer(invocation -> {
                    assertSame(manager.getSession(fixture.replicantSessionId), original);
                    when(fixture.session.isOpen()).thenReturn(false);
                    manager.createSession(replacementSocket, replacementAuthorization, ReplicantSession::close);
                    return null;
                })
                .when(fixture.session)
                .close();
        manager.removeAllSessions();
        final var replacement = manager.getSession(fixture.replicantSessionId);
        assertNotNull(replacement);

        switch (mode) {
            case "close" -> fixture.endpoint.onClose(fixture.session);
            case "error" -> fixture.endpoint.onError(fixture.session, new IOException("Late error"));
            case "message" -> fixture.endpoint.onMessage(fixture.session, createPingCommand(1));
            default -> throw new AssertionError(mode);
        }

        assertSame(manager.getSession(fixture.replicantSessionId), replacement);
        verify(replacementSocket, never()).close();
        verify(replacementSocket, never()).close(any());
        verify(replacementAuthorization, never()).close();
        verifyNoInteractions(fixture.removedEvent, fixture.updatedEvent);
    }

    @Test
    public void closeLookupCannotInvalidateAReplacementRegisteredDuringNotification() {
        final var fixture = newFixture();
        final var manager = new ReplicantSessionManagerImpl();
        setField(fixture.endpoint, "_sessionManager", manager);
        manager.createSession(fixture.session, fixture.authorization, ReplicantSession::close);
        final var replacementSocket = mock(Session.class);
        when(replacementSocket.getId()).thenReturn(fixture.replicantSessionId);
        final var replacementAuthorization = mock(ReplicantSessionAuthorization.class);
        doAnswer(invocation -> {
                    manager.removeAllSessions();
                    manager.createSession(replacementSocket, replacementAuthorization, ReplicantSession::close);
                    return null;
                })
                .when(fixture.removedEvent)
                .fire(any());

        fixture.endpoint.onClose(fixture.session);

        final var replacement = Objects.requireNonNull(manager.getSession(fixture.replicantSessionId));
        assertSame(replacement.getWebSocketSession(), replacementSocket);
        verify(replacementAuthorization, never()).close();
    }

    @Test
    public void onError_releasesSessionWhenSocketAlreadyClosed() {
        final var fixture = newFixture();
        final var manager = new ReplicantSessionManagerImpl();
        setField(fixture.endpoint, "_sessionManager", manager);
        final var authorization = mock(ReplicantSessionAuthorization.class);
        manager.createSession(fixture.session, authorization, ReplicantSession::close);
        when(fixture.session.isOpen()).thenReturn(false);

        fixture.endpoint.onError(fixture.session, new IOException("Disconnected"));
        assertNull(manager.getSession(fixture.replicantSessionId));
        fixture.endpoint.onClose(fixture.session);

        verify(authorization).close();
        verify(fixture.removedEvent).fire(new ReplicantSessionRemoved(fixture.replicantSessionId));
        verifyNoInteractions(fixture.remote);
    }

    @Test
    public void onError_sendsErrorAndCloses() throws Exception {
        final var fixture = newFixture();

        fixture.endpoint.onError(fixture.session, new RuntimeException("Boom"));

        verify(fixture.session).close(any(CloseReason.class));
        verify(fixture.sessionManager).invalidateSession(fixture.replicantSession);
        verify(fixture.removedEvent).fire(new ReplicantSessionRemoved(fixture.replicantSessionId));

        final var response = getLastSentMessage(fixture);
        assertEquals(response.getString(Messages.Common.TYPE), Messages.S2C_Type.ERROR);
        assertTrue(response.getString(Messages.S2C_Common.MESSAGE).contains("Boom"));
        verify(fixture.updatedEvent, never()).fire(any());
    }

    @Test
    public void command_unknownSession() throws Exception {
        final var fixture = newFixture();
        when(fixture.sessionManager.getSession(fixture.replicantSessionId)).thenThrow(new IllegalStateException());

        fixture.endpoint.onMessage(fixture.session, "{\"type\":\"ping\",\"requestId\":1}");

        verify(fixture.session).close(any(CloseReason.class));
        verify(fixture.sessionManager, never()).invalidateSession(any());
        final var response = getLastSentMessage(fixture);
        assertEquals(response.getString(Messages.Common.TYPE), Messages.S2C_Type.ERROR);
        assertEquals(response.getString(Messages.S2C_Common.MESSAGE), "Unable to locate associated Replicant Session");
    }

    @Test
    public void command_malformedMessage() throws Exception {
        final var fixture = newFixture();

        fixture.endpoint.onMessage(fixture.session, "not-json");

        verify(fixture.session).close(any(CloseReason.class));
        verify(fixture.sessionManager).invalidateSession(fixture.replicantSession);
        verify(fixture.removedEvent).fire(new ReplicantSessionRemoved(fixture.replicantSessionId));
        verify(fixture.updatedEvent, never()).fire(any());

        final var response = getLastSentMessage(fixture);
        assertEquals(response.getString(Messages.Common.TYPE), Messages.S2C_Type.MALFORMED_MESSAGE);
        assertEquals(response.getString(Messages.S2C_Common.MESSAGE), "not-json");
    }

    @Test
    public void command_unauthorized() throws Exception {
        final var fixture = newFixture();
        fixture.authorization.valid = false;

        fixture.endpoint.onMessage(fixture.session, createPingCommand(1));

        verify(fixture.session).close(any(CloseReason.class));
        verify(fixture.sessionManager).invalidateSession(fixture.replicantSession);
        verify(fixture.removedEvent).fire(new ReplicantSessionRemoved(fixture.replicantSessionId));
        verify(fixture.updatedEvent, never()).fire(any());

        final var response = getLastSentMessage(fixture);
        assertEquals(response.getString(Messages.Common.TYPE), Messages.S2C_Type.ERROR);
        assertEquals(response.getString(Messages.S2C_Common.MESSAGE), "Replicant session not authorized");
    }

    @Test
    public void command_authIsRejected() throws Exception {
        final var fixture = newFixture();
        final var command = Json.createObjectBuilder()
                .add(Messages.Common.TYPE, Messages.C2S_Type.AUTH)
                .add(Messages.Common.REQUEST_ID, 12)
                .add(Messages.Auth.TOKEN, "token")
                .build();

        fixture.endpoint.onMessage(fixture.session, command.toString());

        assertNull(fixture.replicantSession.getAuthToken());
        verify(fixture.updatedEvent).fire(new ReplicantSessionUpdated(fixture.replicantSessionId));
        verify(fixture.session).close(any(CloseReason.class));

        final var response = getLastSentMessage(fixture);
        assertEquals(response.getString(Messages.Common.TYPE), Messages.S2C_Type.UNKNOWN_REQUEST_TYPE);
    }

    @Test
    public void command_withPayload() throws Exception {
        final var fixture = newFixture();
        final var payload = Json.createObjectBuilder().add("a", "b").build();
        final var request = Json.createObjectBuilder()
                .add(Messages.Common.TYPE, Messages.C2S_Type.COMMAND)
                .add(Messages.Common.REQUEST_ID, 4)
                .add(Messages.Command.NAME, "cmd")
                .add(Messages.Command.PAYLOAD, payload)
                .build();

        fixture.endpoint.onMessage(fixture.session, request.toString());

        verify(fixture.sessionManager).executeCommand(fixture.replicantSession, "cmd", 4, payload);
        verify(fixture.updatedEvent).fire(new ReplicantSessionUpdated(fixture.replicantSessionId));
    }

    @Test
    public void command_withoutPayload() throws Exception {
        final var fixture = newFixture();
        final var request = Json.createObjectBuilder()
                .add(Messages.Common.TYPE, Messages.C2S_Type.COMMAND)
                .add(Messages.Common.REQUEST_ID, 5)
                .add(Messages.Command.NAME, "cmd")
                .build();

        fixture.endpoint.onMessage(fixture.session, request.toString());

        verify(fixture.sessionManager).executeCommand(fixture.replicantSession, "cmd", 5, null);
        verify(fixture.updatedEvent).fire(new ReplicantSessionUpdated(fixture.replicantSessionId));
    }

    @Test
    public void command_datasetCacheVersions() throws Exception {
        final var fixture = newFixture();
        final var datasetCacheVersions =
                Json.createObjectBuilder().add("1", "e1").add("2.3#fi", "e2").build();
        final var command = Json.createObjectBuilder()
                .add(Messages.Common.TYPE, Messages.C2S_Type.DATASET_CACHE_VERSIONS)
                .add(Messages.Common.REQUEST_ID, 9)
                .add(Messages.DatasetCacheVersions.DATASET_CACHE_VERSIONS, datasetCacheVersions)
                .build();

        fixture.endpoint.onMessage(fixture.session, command.toString());

        @SuppressWarnings("unchecked")
        final var captor = (org.mockito.ArgumentCaptor<Map<DatasetAddress, String>>)
                (Object) org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(fixture.sessionManager).setDatasetCacheVersions(eq(fixture.replicantSession), captor.capture());
        final var captured = captor.getValue();
        assertEquals(captured.get(DatasetAddress.of(1)), "e1");
        assertEquals(captured.get(DatasetAddress.of(2, 3, "fi")), "e2");

        final var response = getLastSentMessage(fixture);
        assertEquals(response.getString(Messages.Common.TYPE), Messages.S2C_Type.OK);
        assertEquals(response.getInt(Messages.Common.REQUEST_ID), 9);
        verify(fixture.updatedEvent).fire(new ReplicantSessionUpdated(fixture.replicantSessionId));
    }

    @Test
    public void command_ping() throws Exception {
        final var fixture = newFixture();

        fixture.endpoint.onMessage(fixture.session, createPingCommand(7));

        final var response = getLastSentMessage(fixture);
        assertEquals(response.getString(Messages.Common.TYPE), Messages.S2C_Type.OK);
        assertEquals(response.getInt(Messages.Common.REQUEST_ID), 7);
        verify(fixture.updatedEvent).fire(new ReplicantSessionUpdated(fixture.replicantSessionId));
    }

    @Test
    public void command_subscribe_typeDataset() throws Exception {
        final var fixture = newFixture();
        final var command = createSubscribeCommand("0", 1, null);

        fixture.endpoint.onMessage(fixture.session, command.toString());

        verify(fixture.sessionManager)
                .subscribe(fixture.replicantSession, 1, Collections.singletonList(DatasetAddress.of(0)), null);
        verify(fixture.updatedEvent).fire(new ReplicantSessionUpdated(fixture.replicantSessionId));
    }

    @Test
    public void command_subscribe_withFilter() throws Exception {
        final var fixture = newFixture();
        final var filterParameter = Json.createObjectBuilder().add("k", "v").build();
        final var command = createSubscribeCommand("1.5", 2, filterParameter);

        fixture.endpoint.onMessage(fixture.session, command.toString());

        verify(fixture.sessionManager)
                .subscribe(
                        fixture.replicantSession,
                        2,
                        Collections.singletonList(DatasetAddress.of(1, 5)),
                        filterParameter);
        verify(fixture.updatedEvent).fire(new ReplicantSessionUpdated(fixture.replicantSessionId));
    }

    @Test
    public void command_subscribe_ignoresFilterWhenNotSupported() throws Exception {
        final var fixture = newFixture();
        final var filterParameter = Json.createObjectBuilder().add("k", "v").build();
        final var command = createSubscribeCommand("0", 3, filterParameter);

        fixture.endpoint.onMessage(fixture.session, command.toString());

        verify(fixture.sessionManager)
                .subscribe(fixture.replicantSession, 3, Collections.singletonList(DatasetAddress.of(0)), null);
    }

    @Test
    public void command_subscribe_internalVisibilityDataset() throws Exception {
        assertInvalidSubscribe(
                "3", "Attempted to subscribe directly from an Area of Interest to a Dataset with internal visibility");
    }

    @Test
    public void command_subscribe_typeWithRoot() throws Exception {
        assertInvalidSubscribe(
                "0.1", "Attempted to subscribe using a Dataset Address with an unexpected Dataset Root ID");
    }

    @Test
    public void command_subscribe_instanceWithoutRoot() throws Exception {
        assertInvalidSubscribe(
                "1", "Attempted to subscribe using a Dataset Address without a required Dataset Root ID");
    }

    @Test
    public void command_subscribe_keyedWithoutDatasetKey() throws Exception {
        assertInvalidSubscribe("2.7", "Attempted to use a Dataset Address without a required Dataset Key");
    }

    @Test
    public void command_subscribe_fixedKeyedWithoutDatasetKey() throws Exception {
        assertInvalidSubscribe("4.7", "Attempted to use a Dataset Address without a required Dataset Key");
    }

    @Test
    public void command_subscribe_nonKeyedWithDatasetKey() throws Exception {
        assertInvalidSubscribe("1.5#fi", "Attempted to use a Dataset Address with an unexpected Dataset Key");
    }

    @Test
    public void command_subscribe_fixedKeyedWithDatasetKey() throws Exception {
        final var fixture = newFixture();
        final var filterParameter = Json.createObjectBuilder().add("k", "v").build();
        final var command = createSubscribeCommand("4.7#fi", 5, filterParameter);

        fixture.endpoint.onMessage(fixture.session, command.toString());

        verify(fixture.sessionManager)
                .subscribe(
                        fixture.replicantSession,
                        5,
                        Collections.singletonList(DatasetAddress.of(4, 7, "fi")),
                        filterParameter);
    }

    @Test
    public void command_bulkSubscribe_success() throws Exception {
        final var fixture = newFixture();
        final var filterParameter = Json.createObjectBuilder().add("x", "y").build();
        final var command = Json.createObjectBuilder()
                .add(Messages.Common.TYPE, Messages.C2S_Type.BULK_SUB)
                .add(Messages.Common.REQUEST_ID, 4)
                .add(
                        Messages.Common.DATASET_ADDRESSES,
                        Json.createArrayBuilder().add("2.7#fi").add("2.8#fi2"))
                .add(Messages.Common.FILTER_PARAMETER, filterParameter)
                .build();

        fixture.endpoint.onMessage(fixture.session, command.toString());

        final var expected = Arrays.asList(DatasetAddress.of(2, 7, "fi"), DatasetAddress.of(2, 8, "fi2"));
        verify(fixture.sessionManager).subscribe(fixture.replicantSession, 4, expected, filterParameter);
        verify(fixture.updatedEvent).fire(new ReplicantSessionUpdated(fixture.replicantSessionId));
    }

    @Test
    public void command_bulkSubscribe_empty() throws Exception {
        final var fixture = newFixture();
        final var command = Json.createObjectBuilder()
                .add(Messages.Common.TYPE, Messages.C2S_Type.BULK_SUB)
                .add(Messages.Common.REQUEST_ID, 4)
                .add(Messages.Common.DATASET_ADDRESSES, Json.createArrayBuilder())
                .build();

        fixture.endpoint.onMessage(fixture.session, command.toString());

        verify(fixture.sessionManager, never()).subscribe(any(), anyInt(), anyList(), any());
        verify(fixture.updatedEvent).fire(new ReplicantSessionUpdated(fixture.replicantSessionId));
    }

    @Test
    public void command_bulkSubscribe_mixedDatasets() throws Exception {
        final var fixture = newFixture();
        final var command = Json.createObjectBuilder()
                .add(Messages.Common.TYPE, Messages.C2S_Type.BULK_SUB)
                .add(Messages.Common.REQUEST_ID, 4)
                .add(
                        Messages.Common.DATASET_ADDRESSES,
                        Json.createArrayBuilder().add("2.7#fi").add("1.5#fi2"))
                .build();

        fixture.endpoint.onMessage(fixture.session, command.toString());

        verify(fixture.sessionManager, never()).subscribe(any(), anyInt(), anyList(), any());
        verify(fixture.sessionManager).invalidateSession(fixture.replicantSession);
        verify(fixture.removedEvent).fire(new ReplicantSessionRemoved(fixture.replicantSessionId));
        verify(fixture.updatedEvent).fire(new ReplicantSessionUpdated(fixture.replicantSessionId));

        final var response = getLastSentMessage(fixture);
        assertEquals(response.getString(Messages.Common.TYPE), Messages.S2C_Type.ERROR);
        assertEquals(
                response.getString(Messages.S2C_Common.MESSAGE),
                "Bulk subscribe included Dataset Addresses from multiple Datasets");
    }

    @Test
    public void command_unsubscribe_success() throws Exception {
        final var fixture = newFixture();
        final var command = Json.createObjectBuilder()
                .add(Messages.Common.TYPE, Messages.C2S_Type.UNSUB)
                .add(Messages.Common.REQUEST_ID, 7)
                .add(Messages.Common.DATASET_ADDRESS, "1.5")
                .build();

        fixture.endpoint.onMessage(fixture.session, command.toString());

        verify(fixture.sessionManager)
                .unsubscribe(fixture.replicantSession, 7, Collections.singletonList(DatasetAddress.of(1, 5)));
        verify(fixture.updatedEvent).fire(new ReplicantSessionUpdated(fixture.replicantSessionId));
    }

    @Test
    public void command_unsubscribe_nonKeyedWithDatasetKey() throws Exception {
        final var fixture = newFixture();
        final var command = Json.createObjectBuilder()
                .add(Messages.Common.TYPE, Messages.C2S_Type.UNSUB)
                .add(Messages.Common.REQUEST_ID, 7)
                .add(Messages.Common.DATASET_ADDRESS, "1.5#fi")
                .build();

        fixture.endpoint.onMessage(fixture.session, command.toString());

        verify(fixture.sessionManager, never()).unsubscribe(any(), anyInt(), anyList());
        verify(fixture.sessionManager).invalidateSession(fixture.replicantSession);
        verify(fixture.removedEvent).fire(new ReplicantSessionRemoved(fixture.replicantSessionId));
        verify(fixture.updatedEvent).fire(new ReplicantSessionUpdated(fixture.replicantSessionId));
    }

    @Test
    public void command_bulkUnsubscribe_success() throws Exception {
        final var fixture = newFixture();
        final var command = Json.createObjectBuilder()
                .add(Messages.Common.TYPE, Messages.C2S_Type.BULK_UNSUB)
                .add(Messages.Common.REQUEST_ID, 8)
                .add(
                        Messages.Common.DATASET_ADDRESSES,
                        Json.createArrayBuilder().add("1.1").add("1.2"))
                .build();

        fixture.endpoint.onMessage(fixture.session, command.toString());

        final var expected = Arrays.asList(DatasetAddress.of(1, 1), DatasetAddress.of(1, 2));
        verify(fixture.sessionManager).unsubscribe(fixture.replicantSession, 8, expected);
        verify(fixture.updatedEvent).fire(new ReplicantSessionUpdated(fixture.replicantSessionId));
    }

    @Test
    public void command_bulkUnsubscribe_mixedDatasets() throws Exception {
        final var fixture = newFixture();
        final var command = Json.createObjectBuilder()
                .add(Messages.Common.TYPE, Messages.C2S_Type.BULK_UNSUB)
                .add(Messages.Common.REQUEST_ID, 8)
                .add(
                        Messages.Common.DATASET_ADDRESSES,
                        Json.createArrayBuilder().add("2.7#fi").add("1.5#fi2"))
                .build();

        fixture.endpoint.onMessage(fixture.session, command.toString());

        verify(fixture.sessionManager, never()).unsubscribe(any(), anyInt(), anyList());
        verify(fixture.sessionManager).invalidateSession(fixture.replicantSession);
        verify(fixture.removedEvent).fire(new ReplicantSessionRemoved(fixture.replicantSessionId));
        verify(fixture.updatedEvent).fire(new ReplicantSessionUpdated(fixture.replicantSessionId));

        final var response = getLastSentMessage(fixture);
        assertEquals(response.getString(Messages.Common.TYPE), Messages.S2C_Type.ERROR);
        assertEquals(
                response.getString(Messages.S2C_Common.MESSAGE),
                "Bulk unsubscribe included Dataset Addresses from multiple Datasets");
    }

    @Test
    public void command_unknownType() throws Exception {
        final var fixture = newFixture();
        final var command = Json.createObjectBuilder()
                .add(Messages.Common.TYPE, "wut")
                .add(Messages.Common.REQUEST_ID, 9)
                .build();

        fixture.endpoint.onMessage(fixture.session, command.toString());

        verify(fixture.sessionManager).invalidateSession(fixture.replicantSession);
        verify(fixture.removedEvent).fire(new ReplicantSessionRemoved(fixture.replicantSessionId));
        verify(fixture.updatedEvent).fire(new ReplicantSessionUpdated(fixture.replicantSessionId));

        final var response = getLastSentMessage(fixture);
        assertEquals(response.getString(Messages.Common.TYPE), Messages.S2C_Type.UNKNOWN_REQUEST_TYPE);
    }

    private void assertInvalidSubscribe(@NonNull final String datasetAddress, @NonNull final String message)
            throws Exception {
        final var fixture = newFixture();
        final var command = createSubscribeCommand(datasetAddress, 2, null);

        fixture.endpoint.onMessage(fixture.session, command.toString());

        verify(fixture.sessionManager, never()).subscribe(any(), anyInt(), anyList(), any());
        verify(fixture.sessionManager).invalidateSession(fixture.replicantSession);
        verify(fixture.removedEvent).fire(new ReplicantSessionRemoved(fixture.replicantSessionId));
        verify(fixture.updatedEvent).fire(new ReplicantSessionUpdated(fixture.replicantSessionId));

        final var response = getLastSentMessage(fixture);
        assertEquals(response.getString(Messages.Common.TYPE), Messages.S2C_Type.ERROR);
        assertEquals(response.getString(Messages.S2C_Common.MESSAGE), message);
    }

    @NonNull
    private String createPingCommand(final int requestId) {
        return Json.createObjectBuilder()
                .add(Messages.Common.TYPE, Messages.C2S_Type.PING)
                .add(Messages.Common.REQUEST_ID, requestId)
                .build()
                .toString();
    }

    @NonNull
    private JsonObject createSubscribeCommand(
            @NonNull final String datasetAddressDescriptor,
            final int requestId,
            @Nullable final JsonObject filterParameter) {
        final var builder = Json.createObjectBuilder()
                .add(Messages.Common.TYPE, Messages.C2S_Type.SUB)
                .add(Messages.Common.REQUEST_ID, requestId)
                .add(Messages.Common.DATASET_ADDRESS, datasetAddressDescriptor);
        if (null != filterParameter) {
            builder.add(Messages.Common.FILTER_PARAMETER, filterParameter);
        }
        return builder.build();
    }

    @NonNull
    private JsonObject getLastSentMessage(@NonNull final EndpointFixture fixture) {
        final var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(fixture.remote, atLeastOnce()).sendText(captor.capture());
        final var message = captor.getValue();
        return Json.createReader(new StringReader(message)).readObject();
    }

    @NonNull
    private EndpointFixture newFixture() {
        return newFixture(new ReplicantEndpoint());
    }

    @NonNull
    private EndpointFixture newFixture(@NonNull final ReplicantEndpoint endpoint) {
        final var sessionManager = mock(ReplicantSessionManager.class);
        final var addedEvent = ReplicantEndpointTest.<ReplicantSessionAdded>mockEvent();
        final var updatedEvent = ReplicantEndpointTest.<ReplicantSessionUpdated>mockEvent();
        final var removedEvent = ReplicantEndpointTest.<ReplicantSessionRemoved>mockEvent();
        setField(endpoint, "_sessionManager", sessionManager);
        final var handshakeAuthenticator = mock(ReplicantHandshakeAuthenticator.class);
        setField(endpoint, "_handshakeAuthenticator", handshakeAuthenticator);
        setField(endpoint, "_replicantSessionAddedEventEvent", addedEvent);
        setField(endpoint, "_replicantSessionUpdatedEvent", updatedEvent);
        setField(endpoint, "_replicantSessionRemovedEvent", removedEvent);

        final var session = mock(Session.class);
        final var remote = mock(RemoteEndpoint.Async.class);
        final var replicantSessionId = "session-1";
        when(session.getId()).thenReturn(replicantSessionId);
        when(session.isOpen()).thenReturn(true);
        when(session.getAsyncRemote()).thenReturn(remote);
        when(remote.sendText(anyString())).thenReturn(CompletableFuture.completedFuture(null));
        final var authorization = new TestAuthorization();
        final var replicantSession = new ReplicantSession(session, authorization, ReplicantSession::close);
        when(handshakeAuthenticator.authenticate(session)).thenReturn(authorization);
        when(sessionManager.createSession(eq(session), eq(authorization), any()))
                .thenReturn(replicantSession);
        when(sessionManager.getSession(replicantSessionId)).thenReturn(replicantSession);
        when(sessionManager.getSystemSchema()).thenReturn(newSystemSchema());

        return new EndpointFixture(
                endpoint,
                sessionManager,
                addedEvent,
                updatedEvent,
                removedEvent,
                session,
                remote,
                replicantSessionId,
                replicantSession,
                authorization);
    }

    @NonNull
    private SystemSchema newSystemSchema() {
        final var typeDataset = new Dataset(
                0, "type", null, Dataset.FilterMode.UNFILTERED, null, false, false, Dataset.Visibility.UNIVERSAL);
        final var updatableDataset = new Dataset(
                1,
                "updatable",
                1,
                Dataset.FilterMode.PARAMETER_FILTERED,
                Dataset.FilterParameterMode.UPDATABLE,
                false,
                false,
                Dataset.Visibility.UNIVERSAL);
        final var keyedDataset = new Dataset(
                2,
                "keyed",
                2,
                Dataset.FilterMode.PARAMETER_FILTERED,
                Dataset.FilterParameterMode.UPDATABLE,
                true,
                false,
                Dataset.Visibility.UNIVERSAL);
        final var fixedKeyedDataset = new Dataset(
                4,
                "fixedKeyed",
                4,
                Dataset.FilterMode.PARAMETER_FILTERED,
                Dataset.FilterParameterMode.FIXED,
                true,
                false,
                Dataset.Visibility.UNIVERSAL);
        final var internalVisibilityDataset = new Dataset(
                3,
                "internalVisibility",
                null,
                Dataset.FilterMode.UNFILTERED,
                null,
                false,
                false,
                Dataset.Visibility.INTERNAL);
        return new SystemSchema(
                "Test", typeDataset, updatableDataset, keyedDataset, internalVisibilityDataset, fixedKeyedDataset);
    }

    private void setField(@NonNull final Object target, @NonNull final String name, @Nullable final Object value) {
        try {
            final var field = ReplicantEndpoint.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (final Exception e) {
            throw new AssertionError(e);
        }
    }

    private Object getField(@NonNull final Object target, @NonNull final String name) {
        try {
            final var field = ReplicantEndpoint.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        } catch (final Exception e) {
            throw new AssertionError(e);
        }
    }

    private record EndpointFixture(
            @NonNull ReplicantEndpoint endpoint,
            @NonNull ReplicantSessionManager sessionManager,
            @NonNull Event<ReplicantSessionAdded> addedEvent,
            @NonNull Event<ReplicantSessionUpdated> updatedEvent,
            @NonNull Event<ReplicantSessionRemoved> removedEvent,
            @NonNull Session session,
            RemoteEndpoint.@NonNull Async remote,
            @NonNull String replicantSessionId,
            @NonNull ReplicantSession replicantSession,
            @NonNull TestAuthorization authorization) {}

    private static final class TestAuthorization implements ReplicantSessionAuthorization {
        private boolean valid = true;

        @Override
        public boolean runIfValid(@NonNull final Action action) throws IOException {
            if (valid) {
                action.run();
                return true;
            }
            return false;
        }

        @NonNull
        @Override
        public Object getPrincipal() {
            return this;
        }

        @Override
        public void touchActivity() {}

        @Override
        public void close() {}
    }

    @SuppressWarnings("unchecked")
    private static <T> Event<T> mockEvent() {
        return (Event<T>) mock(Event.class);
    }
}
