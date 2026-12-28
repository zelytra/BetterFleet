package fr.zelytra.session;

import fr.zelytra.session.client.BetterFleetClient;
import fr.zelytra.session.fleet.Fleet;
import fr.zelytra.session.ip.ProxyCheckAPI;
import fr.zelytra.session.player.Player;
import fr.zelytra.session.server.SotServer;
import fr.zelytra.session.socket.MessageType;
import fr.zelytra.session.socket.security.SocketSecurityEntity;
import fr.zelytra.statistics.AllianceAttempt;
import fr.zelytra.statistics.AllianceAttemptRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import jakarta.websocket.ContainerProvider;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.net.URI;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;

/**
 * What a countdown is judged on, end to end: real sockets in, persisted row out (#943).
 * <p>
 * The profile shortens the window to one second past the anchor timer, so an attempt is recorded
 * about four seconds after its countdown. The production length is pinned separately, in
 * {@link AllianceAttemptBuilderTest}.
 */
@QuarkusTest
@TestProfile(AllianceAttemptWindowTest.ShortWindow.class)
class AllianceAttemptWindowTest {

    public static class ShortWindow implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("betterfleet.stats.attempt-delay-seconds", "1");
        }
    }

    /** Anchor timer + shortened window, with slack for a slow runner. */
    private static final long RECORDED_BY_MILLIS = 8_000;

    private static final SotServer HERE = new SotServer("1.1.1.1", 30101);
    private static final SotServer THERE = new SotServer("2.2.2.2", 30202);

    @ConfigProperty(name = "app.version")
    List<String> appVersion;

    @TestHTTPResource("/sessions/sessionId")
    URI websocketEndpoint;

    @InjectMock
    ExecutorService executorService;

    @InjectMock
    ProxyCheckAPI proxyCheckAPI;

    @Inject
    SessionManager sessionManager;

    @Inject
    AllianceAttemptRepository attempts;

    private BetterFleetClient host;
    private BetterFleetClient mate;
    private String sessionId;

    @BeforeEach
    void setup() {
        Mockito.doReturn(null).when(executorService).submit(any(Runnable.class));
        Mockito.when(proxyCheckAPI.resolveGeo(any())).thenReturn(new ProxyCheckAPI.Geo("Test Land", "xx"));
        QuarkusTransaction.requiringNew().run(() -> attempts.deleteAll());
    }

    @AfterEach
    void tearDown() {
        sessionManager.getSessions().clear();
        QuarkusTransaction.requiringNew().run(() -> attempts.deleteAll());
    }

    @Test
    void aCrewThatLandedTogetherAndLeftBeforeTheWindowClosedStillConverged() throws Exception {
        openSession(true);
        startCountdown(1);

        join(host, "Host", HERE);
        join(mate, "Mate", HERE);
        leave(host, "Host", HERE);
        leave(mate, "Mate", HERE);

        AllianceAttempt attempt = recorded(1).get(0);
        assertTrue(attempt.converged, "they met: backing out afterwards does not undo it");
        assertEquals(2, attempt.players);
        assertEquals(2, attempt.largestGroup);
        assertEquals(1, attempt.distinctServers);
        assertEquals("xx", attempt.serverRegion, "the server they met on is known, even once empty");
    }

    @Test
    void aRetryInsideTheWindowIsJudgedOnItsOwnLandings() throws Exception {
        openSession(true);
        startCountdown(1);
        join(host, "Host", HERE);
        join(mate, "Mate", THERE);
        leave(host, "Host", HERE);
        leave(mate, "Mate", THERE);

        startCountdown(2);
        join(host, "Host", THERE);
        join(mate, "Mate", THERE);

        List<AllianceAttempt> rows = recorded(2);
        AllianceAttempt first = rows.get(0);
        assertEquals(1, first.tryNumber, "the first countdown keeps its own try number");
        assertFalse(first.converged, "the first try scattered the crew: the retry's success is not its own");
        assertEquals(2, first.players);
        assertEquals(2, first.distinctServers);

        AllianceAttempt retry = rows.get(1);
        assertEquals(2, retry.tryNumber);
        assertTrue(retry.converged);
        assertEquals(2, retry.largestGroup);
        assertEquals(1, retry.distinctServers, "the servers of the first try are not part of this one");
    }

    @Test
    void aCrewThatDisbandedInsideTheWindowIsStillRecorded() throws Exception {
        openSession(true);
        startCountdown(1);
        join(host, "Host", HERE);
        join(mate, "Mate", HERE);

        disband();

        AllianceAttempt attempt = recorded(1).get(0);
        assertTrue(attempt.converged);
        assertEquals(2, attempt.players);
        assertEquals("fr", attempt.ownerRegion, "the owner is whoever hosted the countdown");
    }

    @Test
    void aMasterWhoOptedOutAndLeftInsideTheWindowIsStillWithheld() throws Exception {
        // The host role is handed over when a master leaves, so asking only the masters present
        // when the window closes would publish an attempt its owner had opted out of (#673).
        openSession(false);
        startCountdown(1);
        join(host, "Host", HERE);
        join(mate, "Mate", HERE);
        host.getSession().close();
        await("the host left", () -> fleet().getPlayerFromUsername("Host") == null);
        assertTrue(fleet().getPlayerFromUsername("Mate").isMaster(), "guard: the role moved on");

        Thread.sleep(RECORDED_BY_MILLIS - 2_000);
        assertEquals(0, count(), "an opted-out master's attempt must never be recorded");
    }

    // --- driving the crew -------------------------------------------------------------------

    private void openSession(boolean hostSharesStats) throws Exception {
        Player hostPlayer = player("Host");
        hostPlayer.setCountry("fr");
        hostPlayer.setShareStats(hostSharesStats);
        host = connect("", hostPlayer);
        assertTrue(host.getLatch().await(2, TimeUnit.SECONDS));
        sessionId = host.getMessageReceived(Fleet.class).getSessionId();
        mate = connect(sessionId, player("Mate"));
        await("the mate joined", () -> fleet().getPlayers().size() == 2);
    }

    private Player player(String name) {
        Player player = new Player();
        player.setUsername(name);
        player.setClientVersion(appVersion.get(0));
        return player;
    }

    private BetterFleetClient connect(String target, Player player) throws Exception {
        BetterFleetClient client = new BetterFleetClient();
        URI uri = new URI("ws://" + websocketEndpoint.getHost() + ":" + websocketEndpoint.getPort()
                + "/sessions/" + new SocketSecurityEntity().getKey() + "/" + target);
        ContainerProvider.getWebSocketContainer().connectToServer(client, uri);
        client.sendMessage(MessageType.CONNECT, player);
        return client;
    }

    private void startCountdown(int expectedTry) throws Exception {
        host.sendMessage(MessageType.START_COUNTDOWN, null);
        await("countdown " + expectedTry, () -> fleet().getStats().getTryAmount() == expectedTry);
    }

    private void join(BetterFleetClient client, String name, SotServer server) throws Exception {
        client.sendMessage(MessageType.JOIN_SERVER, server);
        await(name + " landed", () -> isOn(name, server));
    }

    private void leave(BetterFleetClient client, String name, SotServer server) throws Exception {
        client.sendMessage(MessageType.LEAVE_SERVER, server);
        await(name + " left", () -> !isOn(name, server));
    }

    private void disband() throws Exception {
        host.getSession().close();
        mate.getSession().close();
        await("the session is gone", () -> fleet() == null);
    }

    // --- reading the outcome ----------------------------------------------------------------

    private Fleet fleet() {
        return sessionManager.getSessions().get(sessionId);
    }

    private boolean isOn(String name, SotServer server) {
        SotServer known = fleet().getServers().get(server.generateHash());
        return known != null && known.getConnectedPlayers().stream().anyMatch(p -> name.equals(p.getUsername()));
    }

    private long count() {
        return QuarkusTransaction.requiringNew().call(() -> attempts.count());
    }

    /** The rows, by try number, once {@code expected} of them have been written. */
    private List<AllianceAttempt> recorded(int expected) throws Exception {
        await(expected + " attempt(s) recorded", () -> count() >= expected);
        return QuarkusTransaction.requiringNew().call(() -> attempts.listAll()).stream()
                .sorted(Comparator.comparingLong(attempt -> attempt.id))
                .toList();
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + RECORDED_BY_MILLIS;
        while (!condition.getAsBoolean()) {
            assertTrue(System.currentTimeMillis() < deadline, "Timed out waiting for: " + what);
            Thread.sleep(20);
        }
    }
}
