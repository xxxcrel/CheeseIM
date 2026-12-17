import { describe, expect, it } from "vitest";
import { CheeseSyncEngine, CommandType, decodeImTokenClaims } from "@cheeseim/sdk";
import { defaultEndpoints, defaultPreferences, UserCacheStore } from "./storage";

describe("CheeseWeb SDK integration & storage defaults", () => {
  it("constructs CheeseSyncEngine from @cheeseim/sdk with default web endpoints", () => {
    const engine = new CheeseSyncEngine(defaultEndpoints, {}, { cacheStore: new UserCacheStore() });
    expect(engine.getConversations()).toEqual([]);
    expect(CommandType.AUTH).toBe(10);
    expect(defaultPreferences.theme).toBe("dark");
  });

  it("re-exports JWT decoding from @cheeseim/sdk", () => {
    const header = btoa(JSON.stringify({ alg: "HS256", typ: "JWT" }));
    const payload = btoa(JSON.stringify({ sub: "user-100", did: "web-1", pid: 5 }));
    const claims = decodeImTokenClaims(`${header}.${payload}.sig`);
    expect(claims.sub).toBe("user-100");
    expect(claims.did).toBe("web-1");
  });
});
