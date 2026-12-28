package fr.zelytra.session;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import fr.zelytra.session.fleet.Fleet;
import fr.zelytra.session.fleet.PublicSession;
import fr.zelytra.session.fleet.PublicSessionsSnapshot;
import fr.zelytra.session.ip.ProxyCheckAPI;
import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.operators.multi.processors.BroadcastProcessor;
import fr.zelytra.session.player.Player;
import fr.zelytra.session.server.SotServer;
import fr.zelytra.session.socket.MessageType;
import fr.zelytra.session.socket.SocketMessage;
import fr.zelytra.statistics.AllianceAttempt;
import fr.zelytra.statistics.AllianceAttemptRepository;
import fr.zelytra.statistics.StatisticsEntity;
import fr.zelytra.statistics.StatisticsRepository;
import io.quarkus.arc.Lock;
import io.quarkus.logging.Log;
import jakarta.annotation.Nullable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.control.ActivateRequestContext;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.websocket.Session;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;

/**
 * Manages sessions for a multiplayer game, allowing players to create, join, and leave sessions.
 */
@ApplicationScoped
@Lock
@Path("servers")
public class SessionManager {

    private final ConcurrentMap<String, Fleet> sessions = new ConcurrentHashMap<>();

    // SotServer cached to avoid API spam and faster server response
    private final ConcurrentMap<String, SotServer> sotServers = new ConcurrentHashMap<>();

    // The countdown each session is being judged on, by session id (#943). One per session: a new
    // countdown takes the slot, which is what ends the previous attempt.
    private final ConcurrentMap<String, AttemptWindow> openAttempts = new ConcurrentHashMap<>();

    // Emits a signal whenever the set of public sessions changes (create / join / leave /
    // visibility / server), so SSE subscribers (the public sessions browser) refresh. Only
    // structural changes publish here (ready-state spikes do not), which keeps the stream quiet.
    private final BroadcastProcessor<Boolean> directoryChanges = BroadcastProcessor.create();
    /**
     * How often the public-sessions stream re-emits its snapshot when nothing has changed (#839).
     * <p>
     * Comfortably below the client's 5s poll interval, and deliberately so: a shipped client skips
     * its poll only if a frame arrived within the last 5s, so a heartbeat at or near that boundary
     * would leave the gate on the edge where jitter decides. Three seconds closes it for every
     * version already in players' hands.
     */
    private static final Duration DIRECTORY_HEARTBEAT = Duration.ofSeconds(3);

    // Servers whose geolocation is being resolved right now, so a crew all reporting the same
    // server at once triggers a single lookup instead of one per player.
    private final Set<String> geoLookupsInFlight = ConcurrentHashMap.newKeySet();

    @Inject
    StatisticsRepository statisticsRepository;

    @Inject
    AllianceAttemptRepository allianceAttemptRepository;

    @Inject
    ExecutorService executor;

    @Inject
    ProxyCheckAPI proxyCheckAPI;

    // How hard to chase a geolocation before giving up and letting a later join retry.
    // Configurable so a flaky proxycheck.io can be tuned without a rebuild.
    @ConfigProperty(name = "geo.lookup.attempts", defaultValue = "3")
    int geoAttempts;

    @ConfigProperty(name = "geo.lookup.retry-delay-ms", defaultValue = "2000")
    long geoRetryDelayMs;

    /**
     * Creates a session around the player who asked for it, and returns the fleet they are already
     * in.
     * <p>
     * Creation and attachment are ONE write-locked operation on purpose (#876). They used to be
     * two: an empty fleet went into the map, its id came back, and the creator arrived through a
     * separate {@code joinSession} - a second lock acquisition that, during the reconnect storm
     * every backend restart triggers, routinely blew its 200 ms budget and threw. The fleet was
     * then already published, with nobody inside, and nothing reaped it: disband only runs when
     * the last player LEAVES, so a fleet that never received one had no path out of the directory.
     * Production carried exactly that for ~98 s after the v2.4.3 deploy (report 1051).
     * <p>
     * Publishing only a fleet that carries its creator removes the window rather than sweeping up
     * after it: there is no instant at which an empty session is visible to anyone.
     *
     * @param creator the player opening the session; becomes its master
     * @return the fleet, with the creator already a member
     */
    @Lock(value = Lock.Type.WRITE, time = 200)
    public Fleet createSession(Player creator) {
        // Opening a session means leaving the one you were in - the two-step path got this from
        // joinSession's "already in another session" branch, and dropping it would strand the
        // previous fleet exactly as #876 describes (caught by SessionSocketTest).
        //
        // The departure is made by the PREVIOUS membership, not by the incoming creator: when the
        // old fleet disbands, leaveSession closes the socket of whoever it was handed, and the
        // creator is already holding the brand-new one. The two-step path escaped that by
        // accident - it left before the socket was attached - which is precisely the kind of
        // ordering luck this atomic path exists to remove.
        Fleet previous = getFleetByPlayerName(creator.getUsername());
        if (previous != null) {
            Player previousMembership = previous.getPlayerFromUsername(creator.getUsername());
            leaveSession(previousMembership != null ? previousMembership : creator);
        }
        Fleet fleet = new Fleet();
        creator.setMaster(true);
        creator.touch(clock.getAsLong()); // creating is a sign of life, like joining (#872)
        fleet.getPlayers().add(creator);
        // Seed the banner from the creator's preference: they are the host.
        fleet.setBanner(creator.getBanner());
        // Published last, and only now that it carries someone.
        sessions.put(fleet.getSessionId(), fleet);
        if (executor != null) {
            executor.submit(this::incrementSession);
        }
        Log.info("[" + fleet.getSessionId() + "] Session created !");
        Log.info("[" + fleet.getSessionId() + "] " + creator.getUsername() + " Join the session !");
        publishDirectoryChange();
        return fleet;
    }

    /**
     * Checks if a session with the given ID exists.
     *
     * @param sessionId The ID of the session to check.
     * @return true if the session exists, false otherwise.
     */
    @Lock(value = Lock.Type.READ, time = 200)
    public boolean isSessionExist(String sessionId) {
        return sessions.containsKey(normalizeSessionId(sessionId));
    }

    /**
     * A session id as a client may have mangled it, brought back to the form the map is keyed on.
     * <p>
     * Ids are seven uppercase hex characters, so decoding, trimming and upper-casing can never turn
     * one valid id into another - normalising has no false positives, only rescued lookups. The
     * decode matters as much as the trim: a client that cached a join code with a leading space
     * had the browser percent-encode it into the socket path, and the path parameter arrived here
     * as the LITERAL {@code %20DE41082}. The exact lookup then answered SESSION_NOT_FOUND six times
     * in a row for a session that was alive the whole time, until another member happened to open
     * a different way in (#888).
     * <p>
     * The same argument licenses one more step: O, I and L are not hex either, so an id carrying
     * one has already missed. Folding them onto the digits they are mistaken for turns a certain
     * SESSION_NOT_FOUND into the lookup the player meant. Join codes get read aloud on Discord and
     * copied off screenshots and streams, and 5 of the 14 refused joins in the eleven days after
     * 2026-11-04 carried an O or an I - one player tried three times and another gave up (#933).
     */
    public static String normalizeSessionId(String sessionId) {
        if (sessionId == null) {
            return null;
        }
        String decoded;
        try {
            decoded = java.net.URLDecoder.decode(sessionId, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformedEscape) {
            // A lone '%' that is not an escape: not an id we know, but not worth throwing over.
            decoded = sessionId;
        }
        return decoded.trim().toUpperCase()
                .replace('O', '0')
                .replace('I', '1')
                .replace('L', '1');
    }

    /**
     * Attempts to add a player to a session with the given ID. If the player is already
     * in another session, they are removed from the old session before joining the new one.
     *
     * @param sessionId The ID of the session to join.
     * @param player    The player attempting to join the session.
     * @return the Fleet where the player was added or null
     */
    /**
     * How long a member may send NOTHING before their open-looking socket stops counting as
     * alive: two and a half client keep-alive windows (30s each). `isOpen()` reports the local
     * endpoint, not the peer - a half-open connection stays "open" indefinitely while broadcasts
     * keep rearming the idle timeout - so silence is the only honest liveness signal (#872).
     */
    public static final long GHOST_AFTER_MILLIS = 75_000;

    // Clock seam so ghost detection is testable by driving time, not by sleeping.
    java.util.function.LongSupplier clock = System::currentTimeMillis;

    @Lock(value = Lock.Type.WRITE, time = 200)
    public Fleet joinSession(String sessionId, Player player) {

        Fleet currentFleet = getFleetByPlayerName(player.getUsername());
        if (currentFleet != null && currentFleet.getSessionId().equals(sessionId)) {
            // The account is already a member of the very session it is trying to join
            // (e.g. the same account connected from a second device/socket). Refuse the
            // duplicate join and leave the existing members untouched instead of tearing
            // the fleet down (see issue #436). A lingering ghost is not a real duplicate,
            // so in that case we fall through and replace it - and "ghost" cannot be read
            // from isOpen() alone: that reports the LOCAL endpoint, so a half-open socket
            // (Wi-Fi flap, VPN reconnect) stays "open" forever while broadcasts keep its
            // idle timeout rearmed, locking the player out of their own session until a
            // human kicked the corpse (#872, twice in production). A member that has SENT
            // nothing for GHOST_AFTER_MILLIS is dead no matter what the socket claims.
            Player existing = currentFleet.getPlayerFromUsername(player.getUsername());
            boolean existingIsAlive = existing != null
                    && existing.getSocket() != null
                    && existing.getSocket().isOpen()
                    && (clock.getAsLong() - existing.lastSeenMillis()) < GHOST_AFTER_MILLIS;
            if (existingIsAlive) {
                Log.warn("[" + sessionId + "] " + player.getUsername() + " is already connected to this session, duplicate join refused");
                sendThenClose(player.getSocket(), MessageType.CONNECTION_REFUSED, null);
                return null;
            }
            if (existing != null) {
                // Reconnect over a ghost: the member keeps their seat - master flag, ready state,
                // server - and only the transport is replaced. Leaving-then-rejoining instead
                // would delete the session under a SOLO ghost (leaveSession reaps empty fleets),
                // which is precisely the "alone and locked out with no way back" case of #872.
                try {
                    existing.getSocket().close();
                } catch (Exception ignored) {
                    // A half-open corpse may refuse to close; it no longer matters to anyone.
                }
                existing.setSocket(player.getSocket());
                existing.touch(clock.getAsLong());
                Log.info("[" + sessionId + "] " + player.getUsername() + " reconnected over a stale socket");
                publishDirectoryChange();
                return currentFleet;
            }
            leaveSession(player);
        } else if (currentFleet != null) {
            // The account is in a different session. Joining a new one means leaving the old one,
            // but a player must not lose the session they are in over a code that leads nowhere.
            // Validate the target BEFORE evicting: a mistyped or expired code is a no-op, never a
            // silent departure from the session they were in (issue #733).
            if (getFleetFromId(sessionId) == null) {
                return rejectMissingSession(player, sessionId);
            }
            leaveSession(player);
        }

        Fleet fleet = getFleetFromId(sessionId);
        if (fleet == null) {
            return rejectMissingSession(player, sessionId);
        }
        player.touch(clock.getAsLong()); // joining is the first sign of life (#872)
        fleet.getPlayers().add(player);
        Log.info("[" + sessionId + "] " + player.getUsername() + " Join the session !");
        publishDirectoryChange();
        return fleet;
    }

    /**
     * Refuses a join whose target session does not exist: tells the client with SESSION_NOT_FOUND
     * and closes the socket only once that frame is delivered (issue #733), then logs. Always
     * returns {@code null}, so callers can {@code return rejectMissingSession(...)} directly.
     * <p>
     * Logged at WARN, not ERROR: the overwhelming case is a player mistyping a code, and leaving
     * it at ERROR made typos the only thing in the backend log at that level, which costs the
     * level its meaning for monitoring (#933).
     */
    private Fleet rejectMissingSession(Player player, String sessionId) {
        sendThenClose(player.getSocket(), MessageType.SESSION_NOT_FOUND, null);
        Log.warn("[" + sessionId + "] Session doesnt exist for player : " + player.getUsername());
        return null;
    }

    /**
     * Removes a player from any session they are part of.
     *
     * @param player The player to remove from their session.
     */
    @Lock(value = Lock.Type.WRITE, time = 200)
    public void leaveSession(Player player) {

        Fleet fleet = getFleetByPlayerName(player.getUsername());
        if (fleet == null) {
            // Nothing to leave (already removed or never joined); still make sure the socket
            // is not left dangling.
            closeSocketQuietly(player.getSocket());
            return;
        }

        SotServer sotServer = getSotServerFromPlayer(player);
        if (sotServer != null) {
            playerLeaveSotServer(player, sotServer);
        }

        // Remove player from the session player list and connected player list
        List<Player> playerToRemove = new ArrayList<>();
        for (Player fleetPlayer : fleet.getPlayers()) {
            if (fleetPlayer.getUsername().equalsIgnoreCase(player.getUsername())) {
                playerToRemove.add(fleetPlayer);
            }
        }
        fleet.getPlayers().removeAll(playerToRemove);
        fleet.getServers().forEach((key, value) -> value.getConnectedPlayers().remove(player));

        // A session exists to get the desktop crew onto one server. Once no app player is left (only
        // web console guests, or nobody), it has no purpose, so disband it and disconnect any
        // lingering guests (#682).
        boolean hasAppPlayer = fleet.getPlayers().stream().anyMatch(fleetPlayer -> !fleetPlayer.isGuest());
        if (!hasAppPlayer) {
            for (Player remaining : fleet.getPlayers()) {
                closeSocketQuietly(remaining.getSocket());
            }
            sessions.remove(fleet.getSessionId());
            Log.info("[" + fleet.getSessionId() + "] Has been disbanded (no app player left)");
            publishDirectoryChange();
            closeSocketQuietly(player.getSocket());
            return;
        }

        // The master left: hand the role to another app player (a guest never hosts).
        if (player.isMaster()) {
            fleet.getPlayers().stream()
                    .filter(fleetPlayer -> !fleetPlayer.isGuest())
                    .findFirst()
                    .ifPresent(newMaster -> {
                        newMaster.setMaster(true);
                        Log.info("[" + fleet.getSessionId() + "] Master left, giving the role to " + newMaster.getUsername());
                    });
        }

        broadcastDataToSession(fleet.getSessionId(), MessageType.UPDATE, fleet);
        Log.info("[" + fleet.getSessionId() + "] " + player.getUsername() + " Leave the session !");

        publishDirectoryChange();
        closeSocketQuietly(player.getSocket());
    }

    /**
     * Closes a WebSocket session if it is still open, swallowing any I/O error so that a failure
     * to close one player's socket never interrupts session bookkeeping or a broadcast loop.
     *
     * @param socket the session to close; may be {@code null}
     */
    private void closeSocketQuietly(@Nullable Session socket) {
        if (socket == null || !socket.isOpen()) {
            return;
        }
        try {
            socket.close();
        } catch (IOException e) {
            Log.error("Failed to close socket [" + socket.getId() + "]: " + e.getMessage());
        }
    }

    /**
     * Retrieves the {@link SotServer} instance that a specified player is currently connected to.
     * <p>
     * This method iterates through all sessions and their corresponding fleets to find the SotServer
     * to which the specified player is connected. If the player is found within a SotServer's
     * connected players list, that SotServer is returned.
     * <p>
     * It is assumed that a player can only be connected to one SotServer at any given time.
     * If the player is not connected to any SotServer, or if the player does not exist,
     * this method returns {@code null}.
     *
     * @param player The {@link Player} whose SotServer connection is to be retrieved.
     * @return The {@link SotServer} instance the player is connected to, or {@code null} if the player
     * is not connected to any SotServer or does not exist.
     */
    @Lock(value = Lock.Type.READ, time = 200)
    public SotServer getSotServerFromPlayer(Player player) {
        for (Fleet fleet : sessions.values()) {
            for (SotServer server : fleet.getServers().values()) {
                if (server.getConnectedPlayers().contains(player)) {
                    return server;
                }
            }
        }
        return null;
    }


    /**
     * Retrieves a Fleet instance for a given session ID, if it exists.
     *
     * @param sessionId The ID of the session.
     * @return The Fleet instance for the given session ID, or null if it doesn't exist.
     */
    @Nullable
    @Lock(value = Lock.Type.READ, time = 200)
    public Fleet getFleetFromId(String sessionId) {
        if (sessionId == null) return null;
        return sessions.getOrDefault(normalizeSessionId(sessionId), null);
    }

    /**
     * Retrieves a Player from any session by their WebSocket session ID.
     *
     * @param sessionId The WebSocket session ID of the player.
     * @return The Player with the matching WebSocket session ID, or null if not found.
     */
    @Lock(value = Lock.Type.READ, time = 200)
    public Player getPlayerFromSessionId(String sessionId) {
        for (Map.Entry<String, Fleet> sessionEntry : sessions.entrySet()) {
            Fleet fleet = sessionEntry.getValue();
            for (Player player : fleet.getPlayers()) {
                if (player.getSocket().getId().equals(sessionId)) {
                    return player;
                }
            }
        }
        return null; // Player not found in any session
    }

    /**
     * Retrieves the Fleet containing a Player by their WebSocket session ID.
     *
     * @param username The WebSocket session ID of the player.
     * @return The Fleet containing the Player with the matching WebSocket session ID, or null if not found.
     */
    @Lock(value = Lock.Type.READ, time = 200)
    public Fleet getFleetByPlayerName(String username) {
        for (Map.Entry<String, Fleet> sessionEntry : sessions.entrySet()) {
            Fleet fleet = sessionEntry.getValue();
            for (Player player : fleet.getPlayers()) {
                // Case-INSENSITIVE, like leaveSession and isPlayerInSession: matching one way here
                // and the other there let a case variant walk past the duplicate-join guard and
                // then match on the way out, taking both entries with it (#859).
                if (player.getUsername().equalsIgnoreCase(username)) {
                    return fleet; // Return the Fleet containing the player
                }
            }
        }
        return null; // Fleet not found because the player is not in any session
    }

    /**
     * Checks if a specific player is in a specific session by the session ID.
     *
     * @param player    The player to check for in the session.
     * @param sessionId The ID of the session to check.
     * @return true if the specified player is in the session with the given ID, false otherwise.
     */
    @Lock(value = Lock.Type.READ, time = 200)
    public boolean isPlayerInSession(Player player, String sessionId) {
        Fleet fleet = sessions.get(sessionId);
        if (fleet != null) {
            // Iterate through the players in the fleet to check if the specified player is present
            for (Player fleetPlayer : fleet.getPlayers()) {
                if (fleetPlayer.getUsername().equalsIgnoreCase(player.getUsername())) {
                    return true; // The specified player is found in the session
                }
            }
        }
        return false; // The specified player is not found in the session
    }

    /**
     * Returns the shared {@link SotServer} for a client-reported server, registering it on first
     * sight so every fleet shows the same identity (and colour) for it.
     * <p>
     * Performs <b>no I/O and takes no lock</b>. The geolocation happens off this path (see
     * {@link #lookupGeo}), so a player joins a server immediately and the location catches up.
     * Location and country code are therefore empty on a first sight; {@link #applyServerGeo}
     * fills them in, which is also when the browser's region flag appears.
     */
    @Lock(Lock.Type.NONE)
    public SotServer resolveSotServer(SotServer server) {
        return sotServers.computeIfAbsent(server.generateHash(),
                hash -> new SotServer(server.getIp(), server.getPort())).copy();
    }

    /**
     * Geolocates a server whose location is still unknown. <b>Blocking: worker threads only</b>,
     * never an event loop: proxycheck.io regularly takes seconds or times out, and this used to
     * stall the vert.x thread that carried the JOIN_SERVER message.
     * <p>
     * Returns {@link ProxyCheckAPI.Geo#EMPTY} when it cannot be resolved, and <b>caches nothing
     * in that case</b>. A cached failure was permanent: the empty geo was stored under the
     * server's hash, every later join hit that entry, and the server kept neither a location nor
     * a country code, which is also why its flag never showed up in the browser. Leaving it
     * unresolved costs one retry per join instead.
     *
     * @return the resolved geo, or {@link ProxyCheckAPI.Geo#EMPTY} if it could not be resolved
     * (or another worker is already resolving this server)
     */
    @Lock(Lock.Type.NONE)
    public ProxyCheckAPI.Geo lookupGeo(SotServer server) {
        String hash = server.generateHash();
        SotServer known = sotServers.get(hash);
        if (known != null && !known.getLocation().isEmpty()) {
            // Resolved while this task sat in the queue.
            return new ProxyCheckAPI.Geo(known.getLocation(), known.getCountryCode());
        }
        // One lookup per server at a time: at the end of a countdown a whole crew reports the same
        // server at once, and proxycheck.io is rate-limited.
        if (!geoLookupsInFlight.add(hash)) {
            return ProxyCheckAPI.Geo.EMPTY;
        }
        try {
            for (int attempt = 1; attempt <= geoAttempts; attempt++) {
                ProxyCheckAPI.Geo geo = proxyCheckAPI.resolveGeo(server.getIp());
                if (!geo.location().isEmpty()) {
                    SotServer cached = sotServers.get(hash);
                    if (cached != null) {
                        cached.setLocation(geo.location());
                        cached.setCountryCode(geo.countryCode());
                    }
                    return geo;
                }
                if (attempt < geoAttempts) {
                    Thread.sleep(geoRetryDelayMs);
                }
            }
            Log.warn("Could not geolocate " + server.getIp() + " after " + geoAttempts
                    + " attempts, leaving it unresolved so a later join retries");
            return ProxyCheckAPI.Geo.EMPTY;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ProxyCheckAPI.Geo.EMPTY;
        } finally {
            geoLookupsInFlight.remove(hash);
        }
    }

    /**
     * Attaches a freshly resolved geo to every fleet already showing that server, and
     * re-broadcasts so the lobby fills the location in without anyone rejoining. Also publishes a
     * directory change: the country code is what the browser draws the region flag from, so the
     * list has to hear about it too.
     * <p>
     * Holds the WRITE lock: no I/O may happen here (the sends are async), and the geolocation must
     * already be done (see {@link #lookupGeo}).
     */
    @Lock(value = Lock.Type.WRITE, time = 200)
    public void applyServerGeo(String hash, ProxyCheckAPI.Geo geo) {
        boolean changed = false;
        for (Fleet fleet : sessions.values()) {
            SotServer server = fleet.getServers().get(hash);
            if (server == null || !server.getLocation().isEmpty()) {
                continue;
            }
            server.setLocation(geo.location());
            server.setCountryCode(geo.countryCode());
            broadcastDataToSession(fleet.getSessionId(), MessageType.UPDATE, fleet);
            changed = true;
        }
        if (changed) {
            publishDirectoryChange();
        }
    }

    /**
     * Attaches a player to an <b>already-resolved</b> server: callers must go through
     * {@link #resolveSotServer} first. No I/O may happen here: this holds the WRITE lock and must
     * stay microseconds long.
     */
    @Lock(value = Lock.Type.WRITE, time = 200)
    public void playerJoinSotServer(Player player, SotServer findedSotServer) {
        Fleet fleet = getFleetByPlayerName(player.getUsername());
        if (fleet == null) {
            Log.warn("Cannot join SoT server: no fleet found for player " + player.getUsername());
            return;
        }

        // Detect if the server is not already know by the fleet
        if (!fleet.getServers().containsKey(findedSotServer.getHash())) {
            fleet.getServers().put(findedSotServer.getHash(), findedSotServer);
        }

        AttemptWindow attempt = openAttempts.get(fleet.getSessionId());
        if (attempt != null) {
            attempt.landed(player, fleet.getServers().get(findedSotServer.getHash()));
        }

        // Do not add player if already in
        if (fleet.getServers().get(findedSotServer.getHash()).getConnectedPlayers().contains(player)) {
            return;
        }

        // Add player to SotServer in Fleet and broadcast update
        fleet.getServers().get(findedSotServer.getHash()).getConnectedPlayers().add(player);
        Log.info("[" + fleet.getSessionId() + "] " + player.getUsername() + " join the SotServer: " + fleet.getServers().get(findedSotServer.getHash()).getHash());
        broadcastDataToSession(fleet.getSessionId(), MessageType.UPDATE, fleet);
        publishDirectoryChange();
    }

    @Lock(value = Lock.Type.READ, time = 200)
    @Nullable
    public Player getPlayerFromUsername(String username) {
        Fleet fleet = this.getFleetByPlayerName(username);

        if (fleet == null) {
            Log.warn("Cannot find session for player: " + username);
            return null;
        }

        for (Player playerInList : fleet.getPlayers()) {
            if (playerInList.getUsername().equalsIgnoreCase(username)) {
                return playerInList;
            }
        }
        return null;
    }

    /**
     * Detaches a player from a server. Only the hash is needed to find it in the fleet, so this
     * never resolves the geolocation (no I/O) while holding the WRITE lock.
     */
    @Lock(value = Lock.Type.WRITE, time = 200)
    public void playerLeaveSotServer(Player player, SotServer server) {
        Fleet fleet = getFleetByPlayerName(player.getUsername());
        if (fleet == null) {
            Log.warn("Cannot leave SoT server: no fleet found for player " + player.getUsername());
            return;
        }

        SotServer fleetFindedServer = fleet.getServers().get(server.generateHash());
        if (fleetFindedServer == null) {
            // The fleet is not (or no longer) tracking this server; nothing to remove.
            return;
        }
        fleetFindedServer.getConnectedPlayers().remove(player);

        // If SotServer empty remove server from the list
        if (fleetFindedServer.getConnectedPlayers().isEmpty()) {
            fleet.getServers().remove(fleetFindedServer.getHash());
        }
        Log.info("[" + fleet.getSessionId() + "] " + player.getUsername() + " leave the SotServer: " + fleetFindedServer.getHash());
        broadcastDataToSession(fleet.getSessionId(), MessageType.UPDATE, fleet);
        publishDirectoryChange();
    }

    @Lock(value = Lock.Type.READ, time = 200)
    public ConcurrentMap<String, Fleet> getSessions() {
        return this.sessions;
    }

    @Lock(value = Lock.Type.READ, time = 200)
    public ConcurrentMap<String, SotServer> getSotServers() {
        return sotServers;
    }

    /**
     * Publishes a directory-changed signal to the public sessions SSE stream. Called after any
     * mutation that can affect the public list.
     */
    public void publishDirectoryChange() {
        directoryChanges.onNext(Boolean.TRUE);
    }

    /**
     * The current directory, mapped to the browser's PublicSession DTO. Private sessions are
     * listed too (see {@link #toPublicSession} for what "private" withholds).
     * <p>
     * Lock-free for the same reason as {@link #getPublicSessionsSnapshot()} (#908).
     */
    @Lock(Lock.Type.NONE)
    public List<PublicSession> getPublicSessions() {
        List<PublicSession> result = new ArrayList<>();
        for (Fleet fleet : sessions.values()) {
            result.add(toPublicSession(fleet));
        }
        return result;
    }

    /**
     * What the browser renders: every session plus the global connected-player count, built in one
     * pass so both ride the same REST response and the same SSE frame: the counter has to move
     * live as players come and go, not only when Refresh is pressed.
     * <p>
     * Deliberately takes no lock (#908). Under a READ lock, {@code GET /public-sessions} answered
     * 500 whenever a write held the bean for more than 200 ms, which the first session created on
     * a fresh JVM does (class loading and JIT on the publish path). The read only walks a
     * {@link ConcurrentHashMap} of fleets whose players live in a {@code CopyOnWriteArrayList}, so
     * it cannot fail mid-write; at worst it misses a change in flight, which the next frame (the
     * change itself or the 3s heartbeat) carries anyway.
     */
    @Lock(Lock.Type.NONE)
    public PublicSessionsSnapshot getPublicSessionsSnapshot() {
        List<PublicSession> publicSessions = new ArrayList<>();
        int connectedPlayers = 0;
        for (Fleet fleet : sessions.values()) {
            connectedPlayers += fleet.getPlayers().size();
            publicSessions.add(toPublicSession(fleet));
        }
        return new PublicSessionsSnapshot(publicSessions, connectedPlayers);
    }

    /**
     * SSE-friendly stream: emits the current snapshot on subscription, then a fresh one on every
     * structural change (create / join / leave / visibility / server): exactly when either the
     * session list or the connected-player count can move.
     * <p>
     * The overflow strategy is what keeps this stream alive. A subscriber is regularly between
     * requests (an SSE serializer asks for one event at a time) and {@link BroadcastProcessor}
     * answers an emission it cannot deliver by <b>terminating that subscriber</b> with a
     * BackPressureFailure. So any player watching the browser had their stream killed the moment
     * anyone else created a session, and their list silently froze until they hit Refresh.
     * <p>
     * {@code onOverflow} takes unbounded demand from the processor, so it never has "no requests"
     * to complain about, and holds the tick until the subscriber asks again. Keeping only the
     * latest is right here: each item is a full snapshot of the directory, so the newest one
     * subsumes every tick it replaces: a subscriber that falls behind skips intermediate states
     * rather than accumulating a backlog of stale ones.
     */
    public Multi<PublicSessionsSnapshot> streamPublicSessions() {
        return Multi.createBy().concatenating().streams(
                Multi.createFrom().item(this::getPublicSessionsSnapshot),
                Multi.createBy().merging().streams(
                                directoryChanges.onOverflow().dropPreviousItems(),
                                // The heartbeat (#839). Without it this stream is silent between
                                // structural changes, and silence is exactly what the client cannot
                                // tell from a dead stream: its poll skips a tick only when a frame
                                // arrived within the last POLL_INTERVAL_MS (5s), so at steady state
                                // the gate never closed and the "fallback" ran at full cadence -
                                // 96% of all API traffic over 14 days of production logs. Ticking
                                // below that interval closes the gate for every client already
                                // shipped, without a release. A dropped tick costs nothing: the
                                // next snapshot subsumes it.
                                Multi.createFrom().ticks().every(DIRECTORY_HEARTBEAT)
                                        .onOverflow().drop()
                                        .onItem().transform(ignored -> Boolean.TRUE)
                        )
                        // Transform after the overflow, so the snapshot is built when a subscriber
                        // actually takes it: dropped ticks cost nothing, and what is delivered is
                        // the directory as it is at that moment, not as it was when the tick fired.
                        .onItem().transform(ignored -> getPublicSessionsSnapshot())
        );
    }

    /**
     * Projects a fleet for the browser. Private sessions are listed like any other (the browser
     * shows them with a closed padlock, and their crew count is what makes the directory feel
     * alive), but their <b>session code is withheld</b>: it is the only thing standing between
     * "private" and "public", since anyone holding the code can join. A private session is
     * therefore joinable only by someone the host gave the code to.
     */
    private PublicSession toPublicSession(Fleet fleet) {
        List<String> admins = fleet.getMasters().stream()
                .map(Player::getUsername)
                .collect(Collectors.toList());
        // A master-set custom name wins; otherwise the browser localizes the pirate-name seed.
        String name = (fleet.getCustomName() != null && !fleet.getCustomName().isBlank())
                ? fleet.getCustomName()
                : String.valueOf(fleet.getSessionName());
        return new PublicSession(
                fleet.getDirectoryId(),
                fleet.isPrivate() ? "" : fleet.getSessionId(),
                ownerRegion(fleet),
                admins,
                name,
                fleet.getPlayers().size(),
                fleet.isPrivate(),
                fleet.getBanner());
    }

    /**
     * The country-code flag shown for a session: the session owner's country (issue #672), reported
     * by the client from its browser locale. The detected server's datacenter region was misleading
     * (a crew on a US host is not a US crew), so the flag now reflects who owns the session, not
     * where the game server sits. "" when no master has reported a country (e.g. an older client).
     */
    private String ownerRegion(Fleet fleet) {
        return fleet.getMasters().stream()
                .map(Player::getCountry)
                .filter(code -> code != null && !code.isBlank())
                .findFirst()
                .orElse("");
    }

    /**
     * The country of a server, or "" when unresolved. Falls back on the shared cache: a geolocation
     * that lands after the crew has left never reaches the fleet's own copy of the server.
     */
    private String countryOf(SotServer server) {
        String own = server.getCountryCode();
        if (own != null && !own.isBlank()) {
            return own;
        }
        SotServer cached = sotServers.get(server.getHash());
        return cached == null || cached.getCountryCode() == null ? "" : cached.getCountryCode();
    }

    /**
     * Whether this session withholds its attempts from the anonymous statistics (issue #673, the
     * opt-out). The session's masters decide: the only person-adjacent datum in a row is the owner
     * region (theirs), while everyone else contributes nothing but an anonymous head-count. Pure,
     * so the policy is unit-tested next to {@link #buildAttempt}.
     */
    boolean statsWithheld(Fleet fleet) {
        return fleet.getMasters().stream().anyMatch(master -> !master.isShareStats());
    }

    /**
     * Starts judging a countdown (#943), and ends the judging of the previous one if its window was
     * still open: from here on the crew is playing the new try, whose landings must not be credited
     * to the old one.
     * <p>
     * Lock-free: it only touches concurrent collections, and a statistic must never cost a player
     * their countdown over a contended lock.
     *
     * @return the window to hand to {@link #recordAllianceAttempt} once it has run its course, or
     * {@code null} when a session master opted out of the anonymous statistics (#673)
     */
    @Nullable
    @Lock(Lock.Type.NONE)
    public AttemptWindow openAttempt(Fleet fleet) {
        AttemptWindow attempt = statsWithheld(fleet) ? null : new AttemptWindow(fleet, ownerRegion(fleet));
        AttemptWindow previous = attempt == null
                ? openAttempts.remove(fleet.getSessionId())
                : openAttempts.put(fleet.getSessionId(), attempt);
        if (previous != null) {
            previous.settle(buildAttempt(previous, Instant.now()));
        }
        return attempt;
    }

    /**
     * Builds the anonymized outcome of a countdown (issue #673). Pure (no I/O) so the outcome logic
     * is unit-tested directly; carries no identifiers.
     * <p>
     * Each player counts once: on the last server they reported since the countdown, whether or not
     * they are still there (#943), or failing that on the server they were already sitting on.
     */
    AllianceAttempt buildAttempt(AttemptWindow window, Instant now) {
        Map<String, SotServer> servers = new HashMap<>();
        Map<String, Integer> groups = new HashMap<>();
        for (SotServer server : window.getLandings().values()) {
            servers.putIfAbsent(server.getHash(), server);
            groups.merge(server.getHash(), 1, Integer::sum);
        }
        for (SotServer server : window.getFleet().getServers().values()) {
            int alreadyThere = (int) server.getConnectedPlayers().stream()
                    .filter(player -> !window.hasLanded(player))
                    .count();
            if (alreadyThere > 0) {
                servers.putIfAbsent(server.getHash(), server);
                groups.merge(server.getHash(), alreadyThere, Integer::sum);
            }
        }
        Map.Entry<String, Integer> biggest = groups.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .orElse(null);
        int largest = biggest == null ? 0 : biggest.getValue();

        AllianceAttempt attempt = new AllianceAttempt();
        attempt.tsUtc = now;
        attempt.ownerRegion = window.getOwnerRegion();
        attempt.serverRegion = biggest == null ? "" : countryOf(servers.get(biggest.getKey()));
        attempt.players = groups.values().stream().mapToInt(Integer::intValue).sum();
        attempt.distinctServers = groups.size();
        attempt.largestGroup = largest;
        // An alliance is formed when at least two players share one server (#685). A lone player is
        // not a solo alliance; but the whole fleet need not converge onto a single server: a crew
        // of 10 that groups 5+5 on two servers has formed alliances, so the biggest grouping decides.
        attempt.converged = largest >= 2;
        attempt.tryNumber = window.getTryNumber();
        return attempt;
    }

    /**
     * Records the outcome of a countdown once its window has run its course, scheduled by
     * {@code SessionSocket}. Skips silently if nobody resolved onto a server. Anonymous: only the
     * aggregated outcome + coarse regions.
     */
    @Transactional
    public void recordAllianceAttempt(AttemptWindow window) {
        Fleet fleet = window.getFleet();
        openAttempts.remove(fleet.getSessionId(), window);
        if (statsWithheld(fleet)) {
            return; // a master promoted since the countdown opted out (#673)
        }
        AllianceAttempt settled = window.getSettled();
        AllianceAttempt attempt = settled != null ? settled : buildAttempt(window, Instant.now());
        if (attempt.players <= 0) {
            return; // nobody landed on a detected server, not a meaningful data point
        }
        allianceAttemptRepository.persist(attempt);
        Log.info("[" + fleet.getSessionId() + "] Recorded alliance attempt: converged=" + attempt.converged
                + " servers=" + attempt.distinctServers + " players=" + attempt.players);
    }

    /**
     * Broadcasts a message to all players within a session.
     * <p>
     * This method sends a specified data object to all players in a session identified by the sessionId. The message type
     * and data to be broadcast are specified by the parameters. It uses {@link SessionManager} to check if the session
     * exists and to retrieve the corresponding {@link Fleet} of players. If the session does not exist, it logs an info
     * message and returns without sending any data. It constructs a {@link SocketMessage} with the messageType and data,
     * converts it into JSON format, and then broadcasts this JSON string to all players in the session using their sockets.
     * If any error occurs during the JSON conversion or broadcasting, it logs an error or throws an {@link Error} respectively.
     *
     * @param <T>         The type of data to be broadcasted. This allows the method to be used with various types of
     *                    data objects.
     * @param sessionId   The ID of the session to which the data will be broadcast. This is used to identify the
     *                    group of players who should receive the message.
     * @param messageType The type of the message to be sent. This helps in identifying the purpose or action of
     *                    the message on the client side.
     * @param data        The data to be broadcast. This is the actual content of the message being sent to the players.
     *                    The type of this data is generic, allowing for flexibility in what can be sent.
     * @throws Error if there is an issue with converting the {@link SocketMessage} object to a JSON string.
     */
    public <T> void broadcastDataToSession(String sessionId, MessageType messageType, T data) {

        if (!isSessionExist(sessionId)) {
            Log.info("[" + sessionId + "] Failed to broadcast, session not found");
            return;
        }
        Fleet fleet = getFleetFromId(sessionId);
        if (fleet == null) {
            Log.info("[" + sessionId + "] Failed to broadcast, fleet vanished");
            return;
        }

        String json = formatMessage(messageType, data);

        for (Player player : fleet.getPlayers()) {

            if (player.getSocket() == null || player.getSocket().getAsyncRemote() == null) {
                Log.error("Failed to retrieve the player socket of " + player.getUsername());
                continue;
            }

            // Skip players whose socket is already closed instead of aborting the whole
            // broadcast: a single dead/ghost socket must not stop the other members from
            // receiving the update (see issue #436).
            if (!player.getSocket().isOpen()) {
                Log.warn("Skipping closed socket of " + player.getUsername());
                continue;
            }

            player.getSocket().getAsyncRemote().sendText(json, result -> {
                if (result.getException() != null) {
                    Log.error("Unable to send message: " + result.getException());
                }
            });
        }
    }

    /**
     * Serializes {@code data} into a {@link SocketMessage} of the given type and sends it on one
     * WebSocket, asynchronously. No session lookup happens here - the caller supplies the socket -
     * and a send failure is logged by the completion handler rather than thrown.
     */
    public <T> void sendDataToPlayer(Session session, MessageType messageType, T data) {
        String json = formatMessage(messageType, data);

        if (session == null || session.getAsyncRemote() == null) {
            Log.error("Failed to get the player socket");
            return;
        }

        // Send the data to the specific WebSocket connection
        session.getAsyncRemote().sendText(json, result -> {
            if (result.getException() != null) {
                Log.error("Unable to send message to [" + session.getId() + "]: " + result.getException());
            }
        });
    }

    /**
     * Sends a terminal message to a player and closes their socket <b>only once that frame is on the
     * wire</b>. Every refusal path (SESSION_NOT_FOUND, CONNECTION_REFUSED, OUTDATED_CLIENT) says one
     * last thing before hanging up, and {@link #sendDataToPlayer} writes through the async remote,
     * which returns before the frame is flushed. Closing on the next line races that write and the
     * client can be disconnected before it ever learns why (issue #733, a regression of #387). So the
     * close is deferred into the send callback: the frame goes out, then the socket goes away.
     */
    public <T> void sendThenClose(Session session, MessageType messageType, T data) {
        if (session == null) {
            return;
        }
        if (session.getAsyncRemote() == null) {
            // No async remote to write through; just make sure the socket is not left dangling.
            Log.error("Failed to get the player socket");
            closeSocketQuietly(session);
            return;
        }
        String json = formatMessage(messageType, data);
        session.getAsyncRemote().sendText(json, result -> {
            if (result.getException() != null) {
                // The client hung up before the refusal landed. Now that the close is ordered after
                // the send, a closed channel here just means they left first: WARN, not ERROR (#733).
                Log.warn("Could not deliver " + messageType + " to [" + session.getId() + "] before close: " + result.getException());
            }
            closeSocketQuietly(session);
        });
    }

    /**
     * One shared, pre-configured mapper for every outbound frame. ObjectMapper is thread-safe once
     * configured; building one per frame put three configuration calls on the broadcast hot path,
     * where a busy session sends one frame per member per update (#859).
     */
    private static final ObjectMapper OUTBOUND_MAPPER = buildOutboundMapper();

    private static ObjectMapper buildOutboundMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS); // ISO-8601 strings, not epochs
        mapper.setTimeZone(TimeZone.getTimeZone("UTC"));
        return mapper;
    }

    public <T> String formatMessage(MessageType messageType, T data) {
        SocketMessage<T> message = new SocketMessage<>(messageType, data);

        ObjectMapper objectMapper = OUTBOUND_MAPPER;
        String json;
        try {
            json = objectMapper.writeValueAsString(message);
        } catch (JsonProcessingException e) {
            throw new Error(e);
        }
        return json;
    }

    // No @Transactional here any more: the repository owns one transaction per counter, so a
    // statistic can never roll back the session work that triggered it (#868).
    @ActivateRequestContext
    public void incrementSession() {
        statisticsRepository.incrementSessionsOpen();
    }

    @ActivateRequestContext
    public void incrementTry() {
        statisticsRepository.incrementSessionTry();
    }
}
