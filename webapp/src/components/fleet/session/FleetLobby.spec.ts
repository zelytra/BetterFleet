import { beforeEach, describe, expect, it, vi } from "vitest";
import { mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";

vi.mock("@tauri-apps/plugin-http", async () =>
  (await import("@/test/harness/tauri.ts")).httpMock(),
);
vi.mock("@tauri-apps/plugin-log", async () =>
  (await import("@/test/harness/tauri.ts")).logMock(),
);
vi.mock("@tauri-apps/api/core", async () =>
  (await import("@/test/harness/tauri.ts")).invokeMock(),
);
vi.mock("@/main.ts", async () =>
  (await import("@/test/harness/tauri.ts")).mainMock(),
);
vi.mock("@/objects/stores/LoginStates.ts", async () =>
  (await import("@/test/harness/tauri.ts")).keycloakMock(),
);
vi.mock("@/router", () => ({ default: { push: vi.fn() } }));

import FleetLobby from "@/components/fleet/session/FleetLobby.vue";
import { Fleet } from "@/objects/fleet/Fleet.ts";
import { UserStore } from "@/objects/stores/UserStore.ts";
import { installFakeTransports } from "@/test/harness/tauri.ts";
import en from "@/assets/locales/en.json";

const i18n = createI18n({
  legacy: false,
  locale: "en",
  messages: { en } as any,
});

/** The lobby of production's 2026-12-29 report: session 0A0AF2B, on SotServer b0125d (#945). */
function mountLobby(location: string) {
  const session = new Fleet();
  session.sessionId = "0A0AF2B";
  session.sessionName = "The Ghost Ship";
  session.servers = new Map([
    [
      "b0125d",
      {
        ip: "20.33.49.115",
        port: 31260,
        location,
        color: "#3290D4",
        hash: "b0125d",
        connectedPlayers: [],
      },
    ],
  ]) as any;
  UserStore.player.fleet = session;
  UserStore.player.statsHint = false; // no stats fetch: nothing here reads it
  return mount(FleetLobby, {
    props: { session },
    global: { plugins: [i18n], directives: { "click-outside": {} } },
  });
}

describe("FleetLobby, the two codes on screen", () => {
  beforeEach(() => installFakeTransports());

  it("does not dress the server up as a join code", () => {
    // The title used to read "B0125D | Asia - Singapore", one character short of a session code
    // and in the same uppercase hex: the crew typed it into the join field.
    const title = mountLobby("Asia - Singapore").find(".server-title").text();

    expect(title).toBe("Server b0125d | Asia - Singapore");
    expect(title).not.toMatch(/\b[0-9A-F]{6}\b/);
  });

  it("still names the server while its location is unknown", () => {
    expect(mountLobby("").find(".server-title").text()).toBe("Server b0125d");
  });

  it("labels the session code as the code to share", () => {
    expect(mountLobby("").find(".id-wrapper .id").text()).toMatch(
      /^Session code:\s+0A0AF2B$/,
    );
  });
});
