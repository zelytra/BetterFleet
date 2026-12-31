import { describe, expect, it } from "vitest";
import {
  normalizeSessionCode,
  sessionCodeIssue,
  SESSION_CODE_LENGTH,
} from "@/objects/fleet/SessionCode.ts";

describe("normalizeSessionCode", () => {
  it("reads the letter O as the digit zero", () => {
    // Production, 2026-11-14: monotuto typed 31912EO for a session that was alive.
    expect(normalizeSessionCode("31912EO")).toBe("31912E0");
    expect(normalizeSessionCode("7O7B425")).toBe("707B425");
  });

  it("reads I and L as the digit one", () => {
    expect(normalizeSessionCode("ABO9IB4")).toBe("AB091B4");
    expect(normalizeSessionCode("lA2B3C4")).toBe("1A2B3C4");
  });

  it("leaves a code that is already hex alone", () => {
    // The licence for the mapping: it only ever rewrites ids that could not exist.
    expect(normalizeSessionCode("31912E0")).toBe("31912E0");
    expect(normalizeSessionCode("abcdef1")).toBe("ABCDEF1");
  });

  it("drops what cannot be in an id rather than refusing the whole code", () => {
    // A paste that brought its neighbours along should still leave a usable code.
    expect(normalizeSessionCode(" 407A633 ")).toBe("407A633");
    expect(normalizeSessionCode("31912E0?")).toBe("31912E0");
    expect(normalizeSessionCode("V")).toBe("");
  });

  it("caps the code at the length an id has", () => {
    // Production, 2026-11-14: zanroc submitted 31912EO0, eight characters, and gave up after it.
    expect(normalizeSessionCode("31912EO0")).toBe("31912E0");
    expect(normalizeSessionCode("31912E0ABCDEF")).toHaveLength(
      SESSION_CODE_LENGTH,
    );
  });

  it("gives nothing back for an empty field", () => {
    expect(normalizeSessionCode("")).toBe("");
  });
});

describe("sessionCodeIssue", () => {
  it("accepts a code as long as an id", () => {
    expect(sessionCodeIssue("0A0AF2B")).toBeNull();
  });

  it("recognises the length of a server hash", () => {
    // Production, 2026-12-28 and 29: every refused join since v2.4.15 was one of these (#945).
    for (const hash of ["B0125D", "52B4FF", "B0125B"]) {
      expect(sessionCodeIssue(normalizeSessionCode(hash))).toBe("server");
    }
  });

  it("calls anything shorter incomplete", () => {
    expect(sessionCodeIssue("0A0AF")).toBe("incomplete");
    expect(sessionCodeIssue("0")).toBe("incomplete");
  });
});
