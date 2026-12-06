package fr.zelytra.session.socket.security;

import fr.zelytra.session.SessionManager;
import fr.zelytra.session.player.Player;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.concurrent.ExecutorService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.not;

@QuarkusTest
public class GuestSocketEndpointsTest {

    @Inject
    SessionManager sessionManager;

    // Mocked so createSession()'s background incrementSession() never runs: a live executor would
    // write today's statistics row and collide with StatisticsEntityTest, which persists the same
    // date-keyed row (same pattern as SessionSocketTest).
    @InjectMock
    ExecutorService executorService;

    @Test
    void unknownSessionIsRefused() {
        RestAssured.given()
                .when()
                .get("/guest/register?sessionId=ZZZZZZZ")
                .then()
                .statusCode(404);
    }

    @Test
    void missingSessionIdIsRefused() {
        RestAssured.given()
                .when()
                .get("/guest/register")
                .then()
                .statusCode(404);
    }

    @Test
    void guestPathNeedsNoAuth() {
        // The whole point of the guest path: unlike /socket/register (401 without a valid Keycloak
        // bearer), it is public: the session code is the credential. An unknown code is a 404, never
        // a 401.
        RestAssured.given()
                .when()
                .get("/guest/register?sessionId=NOPE")
                .then()
                .statusCode(404);
    }

    @Test
    void existingSessionMintsAToken() {
        Player host = new Player();
        host.setUsername("Host");
        String code = sessionManager.createSession(host).getSessionId();
        RestAssured.given()
                .when()
                .get("/guest/register?sessionId=" + code)
                .then()
                .statusCode(200)
                .body(not(emptyString()));
    }

    @Test
    void aCodeTypedWithLookAlikeLettersStillMintsAToken() {
        // Console players read the code off Discord or a stream and type O for 0, I for 1 (#933).
        Player host = new Player();
        host.setUsername("Host");
        String code = sessionManager.createSession(host).getSessionId();
        String typo = code.replace('0', 'O').replace('1', 'I');

        RestAssured.given()
                .when()
                .get("/guest/register?sessionId=" + typo)
                .then()
                .statusCode(200)
                .body(not(emptyString()));
    }

    @Test
    void theMintedTokenIsBoundToTheIdTheSocketWillSee() {
        // The endpoint and the socket have to agree on the string, or the guest clears register
        // and is then refused by the bound-session check with CONNECTION_REFUSED, which is worse
        // than the 404 a typo used to get. Binding through normalizeSessionId is what keeps them
        // in step (#933).
        Player host = new Player();
        host.setUsername("Host");
        String code = sessionManager.createSession(host).getSessionId();
        String typo = code.replace('0', 'O').replace('1', 'I');

        String token = RestAssured.given()
                .when()
                .get("/guest/register?sessionId=" + typo)
                .then()
                .statusCode(200)
                .extract().asString();

        assertEquals(SessionManager.normalizeSessionId(typo),
                SocketSecurityEntity.websocketUser.get(token).getBoundSessionId(),
                "the token must carry the id the socket normalises the path to");
    }
}
