package fr.zelytra.session;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import fr.zelytra.session.fleet.Fleet;
import fr.zelytra.session.fleet.SessionNameFilter;
import fr.zelytra.session.ip.GeoLocationResolver;
import fr.zelytra.session.player.Player;
import fr.zelytra.session.player.PlayerAction;
import fr.zelytra.session.server.SotServer;
import fr.zelytra.session.socket.MessageType;
import fr.zelytra.session.socket.SocketMessage;
import fr.zelytra.session.socket.security.SocketSecurityEntity;
import io.quarkus.logging.Log;
import jakarta.inject.Inject;
import jakarta.websocket.*;
import jakarta.websocket.server.PathParam;
import jakarta.websocket.server.ServerEndpoint;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.*;

// WebSocket endpoint
@ServerEndpoint(value = "/sessions/{token}/{sessionId}")
public class SessionSocket {

    // STATIC, like sessionTimeoutTasks and for the same reason: JSR-356 builds one endpoint
    // instance PER CONNECTION, so an instance-field executor is one thread per connection that
    // nothing ever shuts down - a leak that only shows up as a slowly dying process (#859).
    // Daemon threads on top, so a stuck task can never hold JVM shutdown open.
    private static final ExecutorService executor =
            Executors.newSingleThreadExecutor(SessionSocket::daemonThread);
    // Fires a while after each countdown to record the alliance-formation outcome (issue #673).
    private static final ScheduledExecutorService attemptRecorder =
            Executors.newSingleThreadScheduledExecutor(SessionSocket::daemonThread);

    /**
     * One shared, pre-configured mapper for every inbound frame - thread-safe once configured, so
     * building one per message only put configuration calls on the receive path (#859).
     */
    private static final ObjectMapper INBOUND_MAPPER = buildInboundMapper();

    private static ObjectMapper buildInboundMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        return mapper;
    }

    private static Thread daemonThread(Runnable task) {
        Thread thread = new Thread(task, "betterfleet-socket-worker");
        thread.setDaemon(true);
        return thread;
    }
    public static final ConcurrentMap<String, Future<?>> sessionTimeoutTasks = new ConcurrentHashMap<>();
    private static final int RISE_ANCHOR_TIMER = 3; // in seconds

    @ConfigProperty(name = "app.version")
    List<String> appVersion;

    // How long landings are collected after a countdown before its alliance-formation outcome is
    // recorded (issue #673). Detection is slow: in production the FIRST landing of a countdown takes
    // 29 s at the median and 65 s at p90, and waiting past 90 finds almost nobody new (#943).
    // Configurable so tests can shorten it.
    @ConfigProperty(name = "betterfleet.stats.attempt-delay-seconds", defaultValue = "90")
    int attemptDelaySeconds;

    @Inject
    SessionManager sessionManager;

    @Inject
    ExecutorService sqlExecutor;

    @Inject
    GeoLocationResolver geoLocationResolver;

    @OnOpen
    public void onOpen(Session session) {
        // Start a timeout task
        Future<?> timeoutTask = executor.submit(() -> {
            try {
                // Wait for a certain period for the initial message
                TimeUnit.SECONDS.sleep(1); // 1 seconds timeout
                // If the initial message is not received, close the session
                Log.info("[" + session.getId() + "] Timeout reached. Closing session.");
                session.close();
            } catch (InterruptedException | IOException e) {
                Thread.currentThread().interrupt();
            }
        });
        sessionTimeoutTasks.put(session.getId(), timeoutTask);
        Log.info("[ANYONE] Connecting...");
    }


    @OnMessage
    public void onMessage(String message, Session session, @PathParam("sessionId") String sessionId, @PathParam("token") String token) throws IOException {
        // Path parameters arrive UNDECODED, so a join code the client mangled reaches here as e.g.
        // the literal "%20DE41082". Normalised once at the door: everything downstream - the
        // duplicate-join guard, the guest-token comparison, the log lines - then sees the id the
        // session map is actually keyed on (#888).
        sessionId = SessionManager.normalizeSessionId(sessionId);

        ObjectMapper objectMapper = INBOUND_MAPPER;
        objectMapper.enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS);

        // Deserialize the incoming message to SocketMessage<?>
        SocketMessage<?> socketMessage = objectMapper.readValue(message, new TypeReference<>() {
        });

        // Any inbound frame proves a live peer behind this socket: stamp it before dispatching,
        // KEEP_ALIVE included - that is the whole job of the 30s client keep-alive (#872).
        Player sender = sessionManager.getPlayerFromSessionId(session.getId());
        if (sender != null) {
            sender.touch(System.currentTimeMillis());
        }

        // Handle the message based on its type
        switch (socketMessage.messageType()) {
            case CONNECT -> {
                Player player = objectMapper.convertValue(socketMessage.data(), Player.class);
                handleConnectMessage(player, session, sessionId, token);
            }
            case UPDATE -> {
                Player player = objectMapper.convertValue(socketMessage.data(), Player.class);
                handleUpdateMessage(player);
            }
            case KICK_PLAYER -> {
                PlayerAction action = objectMapper.convertValue(socketMessage.data(), PlayerAction.class);
                handleKick(session, action);
            }
            case PROMOTE_PLAYER -> {
                PlayerAction action = objectMapper.convertValue(socketMessage.data(), PlayerAction.class);
                handlePromote(session, action, true);
            }
            case DEMOTE_PLAYER -> {
                PlayerAction action = objectMapper.convertValue(socketMessage.data(), PlayerAction.class);
                handlePromote(session, action, false);
            }
            case SET_VISIBILITY -> {
                Boolean isPrivate = objectMapper.convertValue(socketMessage.data(), Boolean.class);
                if (isPrivate != null) {
                    handleSetVisibility(session, isPrivate);
                }
            }
            case RENAME_SESSION -> {
                String name = objectMapper.convertValue(socketMessage.data(), String.class);
                handleRenameSession(session, name);
            }
            case START_COUNTDOWN -> handleStartCountdown(session);
            case CLEAR_STATUS -> handleClearStatus(session);
            case KEEP_ALIVE -> {
            }
            case JOIN_SERVER -> {
                SotServer sotServer = objectMapper.convertValue(socketMessage.data(), SotServer.class);
                handleJoinServerMessage(session, sotServer);
            }
            case LEAVE_SERVER -> {
                SotServer sotServer = objectMapper.convertValue(socketMessage.data(), SotServer.class);
                handleLeaveServerMessage(session, sotServer);
            }
            default -> Log.info("Unhandled message type: " + socketMessage.messageType());
        }
    }

    /**
     * Kicks a player from the requester's fleet. The action is only honored when the caller is
     * resolved from its own socket and holds the master role of that fleet, and the target must
     * belong to the same fleet: the client is never trusted to assert this itself.
     */
    private void handleKick(Session session, PlayerAction action) {
        Player requester = sessionManager.getPlayerFromSessionId(session.getId());
        if (requester == null) {
            return;
        }
        Fleet fleet = sessionManager.getFleetByPlayerName(requester.getUsername());
        if (fleet == null) {
            return;
        }
        if (!requester.isMaster()) {
            Log.warn("[" + fleet.getSessionId() + "] " + requester.getUsername() + " attempted to kick " + action.username() + " without master rights, ignored");
            return;
        }
        Player target = fleet.getPlayerFromUsername(action.username());
        if (target == null) {
            Log.warn("[" + fleet.getSessionId() + "] " + action.username() + " cannot be kicked, not a member of this fleet");
            return;
        }
        Log.info("[" + fleet.getSessionId() + "] " + action.username() + " has been kicked by " + requester.getUsername());
        sessionManager.leaveSession(target);
    }

    /**
     * Promotes or demotes a player within the requester's fleet. Same authorization rules as
     * {@link #handleKick}: the caller must be a master of the fleet and the target a member of it.
     */
    private void handlePromote(Session session, PlayerAction action, boolean master) {
        Player requester = sessionManager.getPlayerFromSessionId(session.getId());
        if (requester == null) {
            return;
        }
        Fleet fleet = sessionManager.getFleetByPlayerName(requester.getUsername());
        if (fleet == null) {
            return;
        }
        if (!requester.isMaster()) {
            Log.warn("[" + fleet.getSessionId() + "] " + requester.getUsername() + " attempted to " + (master ? "promote" : "demote") + " " + action.username() + " without master rights, ignored");
            return;
        }
        Player target = fleet.getPlayerFromUsername(action.username());
        if (target == null) {
            Log.warn("[" + fleet.getSessionId() + "] " + action.username() + " cannot be " + (master ? "promoted" : "demoted") + ", not a member of this fleet");
            return;
        }
        target.setMaster(master);
        Log.info("[" + fleet.getSessionId() + "] " + action.username() + " has been " + (master ? "promoted" : "demoted") + " by " + requester.getUsername());
        sessionManager.broadcastDataToSession(fleet.getSessionId(), MessageType.UPDATE, fleet);
    }

    /**
     * Toggles the session's public/private visibility. Only the fleet master may change it: the
     * client is never trusted to assert this itself (same authorization rules as {@link #handleKick}).
     * A private session stays unlisted and joinable only by its code; a public one becomes eligible
     * for the public sessions directory.
     */
    private void handleSetVisibility(Session session, boolean isPrivate) {
        Player requester = sessionManager.getPlayerFromSessionId(session.getId());
        if (requester == null) {
            return;
        }
        Fleet fleet = sessionManager.getFleetByPlayerName(requester.getUsername());
        if (fleet == null) {
            return;
        }
        if (!requester.isMaster()) {
            Log.warn("[" + fleet.getSessionId() + "] " + requester.getUsername() + " attempted to change visibility without master rights, ignored");
            return;
        }
        fleet.setPrivate(isPrivate);
        Log.info("[" + fleet.getSessionId() + "] visibility set to " + (isPrivate ? "private" : "public") + " by " + requester.getUsername());
        sessionManager.broadcastDataToSession(fleet.getSessionId(), MessageType.UPDATE, fleet);
        sessionManager.publishDirectoryChange();
    }

    /**
     * Sets (or clears) the session's custom name. Master-only, like the other session-level
     * controls. The name is trimmed and length-capped, and rejected when it trips the content
     * filter: public names are visible to everyone (issue #604). An empty name clears the custom
     * name and falls back to the default localized pirate name.
     */
    private void handleRenameSession(Session session, String name) {
        Player requester = sessionManager.getPlayerFromSessionId(session.getId());
        if (requester == null) {
            return;
        }
        Fleet fleet = sessionManager.getFleetByPlayerName(requester.getUsername());
        if (fleet == null) {
            return;
        }
        if (!requester.isMaster()) {
            Log.warn("[" + fleet.getSessionId() + "] " + requester.getUsername() + " attempted to rename the session without master rights, ignored");
            return;
        }
        String cleaned = SessionNameFilter.clean(name);
        if (cleaned.isEmpty()) {
            fleet.setCustomName(null); // revert to the default localized pirate name
        } else if (!SessionNameFilter.isAllowed(cleaned)) {
            Log.warn("[" + fleet.getSessionId() + "] rename rejected by the content filter, ignored");
            return;
        } else {
            fleet.setCustomName(cleaned);
        }
        Log.info("[" + fleet.getSessionId() + "] renamed to '" + fleet.getCustomName() + "' by " + requester.getUsername());
        sessionManager.broadcastDataToSession(fleet.getSessionId(), MessageType.UPDATE, fleet);
        sessionManager.publishDirectoryChange();
    }

    private void handleClearStatus(Session session) {

        SessionManager manager = sessionManager;
        Player player = manager.getPlayerFromSessionId(session.getId());
        if (player == null) {
            return;
        }
        Fleet fleet = manager.getFleetByPlayerName(player.getUsername());
        if (fleet == null) {
            return;
        }
        fleet.getPlayers().forEach((playerInList) -> {
            playerInList.setReady(false);
        });
        Log.info("[" + fleet.getSessionId() + "] Clearing status of all player");
        sessionManager.broadcastDataToSession(fleet.getSessionId(), MessageType.UPDATE, fleet);
    }

    private void handleStartCountdown(Session session) {

        SessionManager manager = sessionManager;
        Player player = manager.getPlayerFromSessionId(session.getId());
        if (player == null) {
            return;
        }
        Fleet fleet = manager.getFleetByPlayerName(player.getUsername());
        if (fleet == null) {
            return;
        }
        fleet.getStats().addTry();
        // Before the countdown goes out, so no landing can precede the window it belongs to.
        AttemptWindow attempt = sessionManager.openAttempt(fleet);

        sqlExecutor.submit(sessionManager::incrementTry);

        Log.info("[" + fleet.getSessionId() + "] Starting countdown in " + SessionSocket.RISE_ANCHOR_TIMER + "s");
        sessionManager.broadcastDataToSession(fleet.getSessionId(), MessageType.RUN_COUNTDOWN, SessionSocket.RISE_ANCHOR_TIMER);
        sessionManager.broadcastDataToSession(fleet.getSessionId(), MessageType.UPDATE, fleet);

        // Record the alliance-formation outcome anonymously once detection has settled (issue #673).
        if (attempt != null) {
            attemptRecorder.schedule(
                    () -> sessionManager.recordAllianceAttempt(attempt),
                    RISE_ANCHOR_TIMER + attemptDelaySeconds, TimeUnit.SECONDS);
        }
    }

    // Extracted method to handle JOIN_SERVER messages
    private void handleJoinServerMessage(Session session, SotServer sotServer) {
        // A payload-less JOIN_SERVER deserializes to null. Dropping it beats throwing: an
        // exception here reaches @OnError, which closes the socket and ejects the player from
        // their whole fleet session over a message that meant nothing.
        if (sotServer == null || sotServer.getIp() == null || sotServer.getIp().isEmpty()) {
            Log.warn("Ignoring JOIN_SERVER without a server payload");
            return;
        }
        SessionManager manager = sessionManager;
        Player player = manager.getPlayerFromSessionId(session.getId());
        if (player == null) {
            return;
        }
        // Join first: this is cache-only and does no I/O, so the player shows up under their server
        // straight away.
        SotServer resolved = manager.resolveSotServer(sotServer);
        manager.playerJoinSotServer(player, resolved);

        // Then chase the geolocation off this thread: we are on a vert.x event loop, and
        // proxycheck.io routinely takes seconds or times out. Location and country code are
        // broadcast when they land: the country code being what the browser's region flag needs.
        if (resolved.getLocation().isEmpty()) {
            geoLocationResolver.resolveAndBroadcast(sotServer);
        }
    }

    // Extracted method to handle LEAVE_SERVER messages
    private void handleLeaveServerMessage(Session session, SotServer sotServer) {
        // Same guard as JOIN_SERVER: a client that never joined a server can still send a
        // payload-less LEAVE_SERVER (seen from clients quitting the game before the server
        // identity resolved). playerLeaveSotServer would NPE on it, and @OnError would then
        // close the socket, kicking the player out of their fleet for backing out of a game.
        if (sotServer == null || sotServer.getIp() == null || sotServer.getIp().isEmpty()) {
            Log.warn("Ignoring LEAVE_SERVER without a server payload");
            return;
        }
        SessionManager manager = sessionManager;
        Player player = manager.getPlayerFromSessionId(session.getId());
        if (player == null) {
            return;
        }
        manager.playerLeaveSotServer(player, sotServer);
    }

    // Extracted method to handle CONNECT messages
    public void handleConnectMessage(Player player, Session session, String sessionId, String token) throws IOException {
        // Cancel the timeout task since we've received the message
        Future<?> timeoutTask = sessionTimeoutTasks.remove(session.getId());
        if (timeoutTask != null) {
            timeoutTask.cancel(true);
        }

        // Checking security
        SocketSecurityEntity socketSecurity = SocketSecurityEntity.websocketUser.get(token);
        if (socketSecurity == null || !socketSecurity.isValid()) {
            Log.info("Invalid token, session will be closed");
            sessionManager.sendThenClose(session, MessageType.CONNECTION_REFUSED, null);
            return;
        }
        SocketSecurityEntity.websocketUser.remove(token);

        // Guest join (web console players, #682): the session code is the credential, so a guest token
        // may only open the exact session it was minted for and never creates one, and a guest is
        // never a host (they can't self-declare master to gain kick/rename/visibility rights).
        boolean guest = socketSecurity.isGuest();
        if (guest) {
            if (sessionId == null || sessionId.isEmpty()
                    || !sessionId.equalsIgnoreCase(socketSecurity.getBoundSessionId())) {
                Log.info("Guest token used outside its bound session, connection refused");
                sessionManager.sendThenClose(session, MessageType.CONNECTION_REFUSED, null);
                return;
            }
            player.setMaster(false);
            player.setGuest(true);
        }

        // Refuse connection from an out-of-date client. Web guests carry no app version (they follow
        // the live site, not a released build), so the allowlist only gates the desktop app.
        if (!guest && !isSupportedClientVersion(player.getClientVersion())) {
            Log.warn("[" + player.getUsername() + "] Client is out of date, connection refused (" + player.getClientVersion() + ")");
            sessionManager.sendThenClose(session, MessageType.OUTDATED_CLIENT, null);
            return;
        }

        // Kick the player without username
        if (player.getUsername() == null) {
            Log.info("A NULL user try to connect to application");
            return;
        }

        session.setMaxIdleTimeout(30000); // 30s: the client keep-alive rearms it well within this

        SessionManager manager = sessionManager;

        Log.info("[" + player.getUsername() + "] Connected !");

        //Create session if no id provided
        if (sessionId == null || sessionId.isEmpty()) {
            // The socket goes on the player BEFORE creation: one locked operation attaches them to
            // the fleet it publishes (#876), so nothing may be missing from the player by then.
            player.setSocket(session);
            Fleet fleet = manager.createSession(player);
            sessionManager.broadcastDataToSession(fleet.getSessionId(), MessageType.UPDATE, fleet);
        } else {
            player.setSocket(session);
            Fleet fleet = manager.joinSession(sessionId, player);
            if (fleet != null) {
                sessionManager.broadcastDataToSession(sessionId, MessageType.UPDATE, fleet);
            }
        }
    }

    /**
     * Whether a desktop client version may connect. The configured {@code app.version} list is an
     * exact allowlist of shipped releases. A release candidate reports its base release with a
     * pre-release suffix (for example {@code 2.3.0-rc.3}), so its base ({@code 2.3.0}, everything
     * before the first {@code -}) is matched against the allowlist too: that lets every RC of a
     * supported release connect without enumerating each candidate in the list.
     */
    private boolean isSupportedClientVersion(String clientVersion) {
        return isSupportedClientVersion(clientVersion, appVersion);
    }

    /**
     * The allowlist rule, plus one asymmetry: a client whose base version is NEWER than the newest
     * release the list knows is accepted. "Outdated" means old - the gate exists to kick clients
     * whose release was pruned from the list, and the only source of future builds is the
     * maintainer's own release candidates. Refusing those made every RC campaign unable to join
     * the production backend until it was redeployed with the new list, which is exactly
     * backwards: the backend deploy follows the release, it cannot precede it.
     * <p>
     * Package-private and pure so the rule is unit-tested against a literal list rather than
     * through a socket handshake.
     */
    static boolean isSupportedClientVersion(String clientVersion, List<String> allowedVersions) {
        if (clientVersion == null) {
            return false;
        }
        if (allowedVersions.contains(clientVersion)) {
            return true;
        }
        // Base-to-base match: an RC and its release share a base, and so do two RCs of the same
        // campaign - a 2.4.0-rc.2 client must connect to a backend whose list carries 2.4.0-rc.1
        // (an rc-built backend appends its own full version) just as it does to one carrying 2.4.0.
        String base = baseVersionOf(clientVersion);
        for (String allowed : allowedVersions) {
            if (baseVersionOf(allowed).equals(base)) {
                return true;
            }
        }
        int[] client = parseBaseVersion(base);
        if (client == null) {
            return false;
        }
        int[] newest = null;
        for (String allowed : allowedVersions) {
            int[] parsed = parseBaseVersion(baseVersionOf(allowed));
            if (parsed != null && (newest == null || compareVersions(parsed, newest) > 0)) {
                newest = parsed;
            }
        }
        return newest != null && compareVersions(client, newest) > 0;
    }

    /** Everything before the first {@code -}: {@code 2.4.0-rc.2} -> {@code 2.4.0}. */
    private static String baseVersionOf(String version) {
        int suffix = version.indexOf('-');
        return suffix > 0 ? version.substring(0, suffix) : version;
    }

    /** {@code major.minor.patch} as three ints, or null when the string is not that shape. */
    private static int[] parseBaseVersion(String base) {
        String[] parts = base.split("\\.");
        if (parts.length != 3) {
            return null;
        }
        try {
            return new int[]{
                    Integer.parseInt(parts[0]),
                    Integer.parseInt(parts[1]),
                    Integer.parseInt(parts[2])
            };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static int compareVersions(int[] left, int[] right) {
        for (int i = 0; i < 3; i++) {
            int order = Integer.compare(left[i], right[i]);
            if (order != 0) {
                return order;
            }
        }
        return 0;
    }

    private void handleUpdateMessage(Player player) {
        SessionManager manager = sessionManager;
        Fleet fleet = manager.getFleetFromId(player.getSessionId());
        if (fleet == null) {
            Log.warn("[" + player.getUsername() + "] Update ignored, session " + player.getSessionId() + " no longer exists");
            return;
        }
        Player foundedplayer = fleet.getPlayerFromUsername(player.getUsername());
        if (foundedplayer == null) {
            Log.warn("[" + player.getUsername() + "] Update ignored, not a member of session " + player.getSessionId());
            return;
        }

        foundedplayer.setReady(player.isReady());
        foundedplayer.setStatus(player.getStatus());
        foundedplayer.setDevice(player.getDevice());
        foundedplayer.setBoatSize(player.getBoatSize());

        sessionManager.broadcastDataToSession(player.getSessionId(), MessageType.UPDATE, fleet);

        Log.info("[" + player.getUsername() + "] Data updated for session !");
    }

    @OnClose
    public void onClose(Session session) {
        handleSocketClose(session);
    }

    @OnError
    public void onError(Session session, Throwable throwable) throws IOException {
        Log.error("WebSocket error for session " + session.getId() + ": " + throwable);
        handleSocketClose(session);
        session.close();
    }

    private void handleSocketClose(Session session) {
        // Clean up resources related to the session
        sessionTimeoutTasks.remove(session.getId());

        try {
            SessionManager manager = sessionManager;
            Player player = manager.getPlayerFromSessionId(session.getId());
            if (player != null) {
                manager.leaveSession(player);
                Log.info("[" + player.getUsername() + "] Disconnected");
            } else {
                Log.warn("[UNDEFINED PLAYER] Disconnected");
            }
        } catch (Exception e) {
            // Cleanup must never throw: this runs from onClose/onError, and a throw here re-enters
            // onError and spirals (the LockException storms seen in production logs).
            Log.error("Failed to clean up socket " + session.getId() + ": " + e);
        }
    }

}
