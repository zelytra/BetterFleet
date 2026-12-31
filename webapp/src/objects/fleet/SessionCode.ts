/**
 * Session ids are seven uppercase hex characters (`Fleet.java`:
 * `UUID.randomUUID().toString().substring(0, 7).toUpperCase()`), so O, I and L can never appear in
 * one.
 *
 * Players type join codes by hand: read aloud on Discord, copied off a screenshot or a stream. They
 * type O for 0 and I for 1, and the join is refused for a session that is alive. Five of the
 * fourteen joins production refused in the eleven days after 2026-11-04 were exactly this, from
 * four different players, and one of them gave up (#933).
 *
 * Because the look-alikes are outside the alphabet, folding them onto the digit they are mistaken
 * for cannot turn one valid id into another: it only rescues a lookup that was already certain to
 * miss. The backend applies the same mapping in `SessionManager.normalizeSessionId`, so a pasted
 * code is rescued too; this runs as the player types, which is what also lets the field show them
 * the code it will actually send.
 */
const LOOK_ALIKES: Record<string, string> = { O: "0", I: "1", L: "1" };

/** The number of characters an id has, and so the most the field should accept. */
export const SESSION_CODE_LENGTH = 7;

/**
 * The join code as it should be sent, from whatever the player typed: upper-cased, look-alikes
 * folded onto their digit, anything still outside the hex alphabet dropped, capped at seven.
 *
 * Dropping is deliberate rather than rejecting: a stray character from a paste (a quote, a trailing
 * bracket, a space in the middle) should not cost the player the whole code.
 */
export function normalizeSessionCode(raw: string): string {
  let out = "";
  for (const character of raw.toUpperCase()) {
    const folded = LOOK_ALIKES[character] ?? character;
    if (folded >= "0" && folded <= "9") {
      out += folded;
    } else if (folded >= "A" && folded <= "F") {
      out += folded;
    }
    if (out.length === SESSION_CODE_LENGTH) {
      break;
    }
  }
  return out;
}

/** The length of the hash naming a SotServer in the lobby (`SotServer.generateHash`). */
const SERVER_HASH_LENGTH = 6;

export type SessionCodeIssue = "server" | "incomplete";

/**
 * Why a normalized code cannot be a session's, or null when it can.
 *
 * Anything short of seven characters is certain to be refused, so it is worth stopping here. Six
 * gets its own answer: that is the length of the server hash the lobby displays, in the same
 * alphabet, and typing it in place of the code was all six of the joins production refused in the
 * two days after v2.4.15 (#945). The length is what tells: whoever is typing has not joined yet, so
 * their client does not know the host's server and has nothing to compare the hash with.
 */
export function sessionCodeIssue(code: string): SessionCodeIssue | null {
  if (code.length >= SESSION_CODE_LENGTH) {
    return null;
  }
  return code.length === SERVER_HASH_LENGTH ? "server" : "incomplete";
}
