package fr.zelytra.session;

import fr.zelytra.session.fleet.Fleet;
import fr.zelytra.session.player.Player;
import fr.zelytra.session.server.SotServer;
import fr.zelytra.statistics.AllianceAttempt;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One countdown while it is being judged (#943): who landed where since it started.
 * <p>
 * The outcome used to be read off the fleet at a fixed instant, and no instant is right. Too early
 * and half the crew is still undetected; late enough for detection, and the crews who scattered have
 * already backed out to the menu, which erases them from the fleet's servers. Landings are therefore
 * collected as they are reported and survive the player leaving.
 * <p>
 * Lives in memory for the length of the window only. The usernames serve to count each player once
 * and never reach the persisted row, which stays anonymous (#673).
 */
public class AttemptWindow {

    private final Fleet fleet;
    // Read when the countdown starts: by the time the window closes the crew may have started
    // another try, or its host may have left.
    private final int tryNumber;
    private final String ownerRegion;

    // Last server each player reported, by lowercase username. Written from the event loops and
    // read by the recorder thread.
    private final Map<String, SotServer> landings = new ConcurrentHashMap<>();

    // Set when a newer countdown takes over: from then on the fleet is playing the next try.
    private volatile AllianceAttempt settled;

    AttemptWindow(Fleet fleet, String ownerRegion) {
        this.fleet = fleet;
        this.tryNumber = fleet.getStats().getTryAmount();
        this.ownerRegion = ownerRegion;
    }

    void landed(Player player, SotServer server) {
        landings.put(key(player), server);
    }

    boolean hasLanded(Player player) {
        return landings.containsKey(key(player));
    }

    void settle(AllianceAttempt outcome) {
        this.settled = outcome;
    }

    AllianceAttempt getSettled() {
        return settled;
    }

    Fleet getFleet() {
        return fleet;
    }

    int getTryNumber() {
        return tryNumber;
    }

    String getOwnerRegion() {
        return ownerRegion;
    }

    Map<String, SotServer> getLandings() {
        return landings;
    }

    // Usernames match case-insensitively everywhere in the session code (#859).
    private static String key(Player player) {
        return player.getUsername().toLowerCase(Locale.ROOT);
    }
}
