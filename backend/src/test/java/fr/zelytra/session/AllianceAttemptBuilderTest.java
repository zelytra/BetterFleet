package fr.zelytra.session;

import fr.zelytra.session.fleet.Fleet;
import fr.zelytra.session.player.Player;
import fr.zelytra.session.server.SotServer;
import fr.zelytra.statistics.AllianceAttempt;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit test of the anonymized attempt outcome (issue #673). buildAttempt is pure (it only reads the
 * attempt's window), so it needs no Quarkus context. Landings reported over a real socket are
 * covered by {@link AllianceAttemptWindowTest}.
 */
class AllianceAttemptBuilderTest {

    private Player player(String name, boolean master, String country) {
        Player p = new Player();
        p.setUsername(name);
        p.setMaster(master);
        p.setCountry(country);
        return p;
    }

    private SotServer server(String ip, String country, int players) {
        SotServer s = new SotServer(ip, 30000);
        s.setCountryCode(country);
        for (int i = 0; i < players; i++) {
            s.getConnectedPlayers().add(player("p" + i, false, null));
        }
        return s;
    }

    /** The outcome of a countdown during which nobody moved: the fleet as it stands. */
    private AllianceAttempt outcomeOf(Fleet fleet) {
        SessionManager manager = new SessionManager();
        return manager.buildAttempt(manager.openAttempt(fleet), Instant.EPOCH);
    }

    @Test
    void oneServerIsAConvergedAttemptWithTheOwnerRegion() {
        Fleet fleet = new Fleet();
        fleet.getPlayers().add(player("Host", true, "fr"));
        fleet.getStats().setTryAmount(2);
        fleet.getServers().put("s1", server("1.1.1.1", "xx", 3));

        AllianceAttempt a = outcomeOf(fleet);

        assertTrue(a.converged);
        assertEquals(1, a.distinctServers);
        assertEquals(3, a.largestGroup);
        assertEquals(3, a.players);
        assertEquals("fr", a.ownerRegion, "owner region is the master's country, not the server's");
        assertEquals("xx", a.serverRegion, "server region is still recorded separately");
        assertEquals(2, a.tryNumber);
    }

    @Test
    void aGroupFormingOnOneOfTwoServersStillConverges() {
        // A crew of ten split 5+5 across two servers has formed alliances: the whole fleet need not
        // land on a single server (#685). The biggest grouping decides.
        Fleet fleet = new Fleet();
        fleet.getPlayers().add(player("Host", true, "de"));
        fleet.getServers().put("s1", server("1.1.1.1", "gb", 5));
        fleet.getServers().put("s2", server("2.2.2.2", "us", 5));

        AllianceAttempt a = outcomeOf(fleet);

        assertTrue(a.converged, "5+5 on two servers is a formed alliance, not a failure");
        assertEquals(2, a.distinctServers);
        assertEquals(5, a.largestGroup);
        assertEquals(10, a.players);
    }

    @Test
    void singletonsScatteredAcrossServersDoNotConverge() {
        // One player per server, nobody grouped: no alliance formed.
        Fleet fleet = new Fleet();
        fleet.getPlayers().add(player("Host", true, "de"));
        fleet.getServers().put("s1", server("1.1.1.1", "gb", 1));
        fleet.getServers().put("s2", server("2.2.2.2", "us", 1));

        AllianceAttempt a = outcomeOf(fleet);

        assertFalse(a.converged, "nobody shares a server");
        assertEquals(1, a.largestGroup);
    }

    @Test
    void aSoloPlayerOnOneServerIsNotAFormedAlliance() {
        // distinctServers == 1, but a lone pirate is not an alliance: forming one solo makes no
        // sense (#685).
        Fleet fleet = new Fleet();
        fleet.getPlayers().add(player("Host", true, "fr"));
        fleet.getServers().put("s1", server("1.1.1.1", "fr", 1));

        AllianceAttempt a = outcomeOf(fleet);

        assertFalse(a.converged, "one player on a server is not a formed alliance");
        assertEquals(1, a.distinctServers);
        assertEquals(1, a.largestGroup);
    }

    @Test
    void twoPlayersSharingOneServerIsTheMinimumAlliance() {
        Fleet fleet = new Fleet();
        fleet.getPlayers().add(player("Host", true, "fr"));
        fleet.getPlayers().add(player("Mate", false, null));
        fleet.getServers().put("s1", server("1.1.1.1", "fr", 2));

        AllianceAttempt a = outcomeOf(fleet);

        assertTrue(a.converged, "two players on one server is a formed alliance");
        assertEquals(1, a.distinctServers);
        assertEquals(2, a.largestGroup);
    }

    @Test
    void theWindowOutlastsRealDetection() throws Exception {
        // Time from a countdown to its FIRST landing in production, over the five weeks before #943:
        // median 29 s, p90 65 s. At 33 s the window closed on half-detected crews, and the ones who
        // did meet were written down as failures.
        int configured = Integer.parseInt(SessionSocket.class.getDeclaredField("attemptDelaySeconds")
                .getAnnotation(ConfigProperty.class).defaultValue());

        assertTrue(configured > 65, "an attempt is judged after " + configured
                + "s, when one countdown in ten has not seen its first landing after 65s");
    }

    @Test
    void statsAreSharedByDefault() {
        // A pre-#673 client never sends the flag; Jackson keeps the initialized true, so a fleet
        // of old clients keeps contributing.
        Fleet fleet = new Fleet();
        fleet.getPlayers().add(player("Host", true, "fr"));
        fleet.getPlayers().add(player("Mate", false, null));

        assertFalse(new SessionManager().statsWithheld(fleet));
    }

    @Test
    void aMasterOptingOutWithholdsTheWholeSession() {
        Fleet fleet = new Fleet();
        Player host = player("Host", true, "fr");
        host.setShareStats(false);
        fleet.getPlayers().add(host);
        fleet.getPlayers().add(player("Mate", false, null));

        assertTrue(new SessionManager().statsWithheld(fleet),
                "the owner region is the master's datum — their opt-out withholds the row");
    }

    @Test
    void aRegularPlayerOptingOutDoesNotWithholdTheSession() {
        // Non-masters contribute nothing but an anonymous head-count; the session keeps counting.
        Fleet fleet = new Fleet();
        fleet.getPlayers().add(player("Host", true, "fr"));
        Player mate = player("Mate", false, null);
        mate.setShareStats(false);
        fleet.getPlayers().add(mate);

        assertFalse(new SessionManager().statsWithheld(fleet));
    }
}
