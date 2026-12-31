import { afterEach, beforeEach, it, expect, vi } from "vitest";
import { cleanup, render, screen, act } from "@testing-library/react";
import { Guard, Permission } from "./Guard";
import {
  initialize,
  accessToken,
  logout,
  queryCache,
  rejected,
} from "./session";
import { api } from "../shared/api";

const adapter = vi.hoisted(() => ({
  init: vi.fn(),
  updateToken: vi.fn(),
  logout: vi.fn(),
  clearToken: vi.fn(),
  token: "synthetic",
  authenticated: true,
  tokenParsed: {
    iss: "test",
    sub: "member",
    realm_access: { roles: ["VIEWER"] },
  },
  onAuthRefreshSuccess: () => {},
}));
vi.mock("keycloak-js", () => ({
  default: class {
    constructor() {
      return adapter;
    }
  },
}));
beforeEach(() => {
  adapter.init.mockResolvedValue(true);
  adapter.updateToken.mockResolvedValue(false);
  adapter.tokenParsed.sub = "member";
  adapter.tokenParsed.realm_access.roles = ["VIEWER"];
});
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  vi.clearAllMocks();
  vi.unstubAllGlobals();
});

it("prevents anonymous routes and requests", async () => {
  adapter.init.mockResolvedValueOnce(false);
  await initialize();
  render(<Guard>Private data</Guard>);
  expect(screen.queryByText("Private data")).toBeNull();
  expect(screen.getByText("Sign in")).toBeTruthy();
  await expect(accessToken()).rejects.toThrow("Sign in");
});
it.each([
  ["VIEWER", false, false],
  ["DEVELOPER", true, false],
  ["OPERATOR", false, true],
  ["ADMIN", true, true],
] as const)("limits %s actions", async (role, edit, run) => {
  adapter.tokenParsed.realm_access.roles = [role];
  await initialize();
  render(
    <Guard>
      <Permission role="DEVELOPER">
        <button>Edit</button>
      </Permission>
      <Permission role="OPERATOR">
        <button>Run</button>
      </Permission>
    </Guard>,
  );
  expect(!!screen.queryByText("Edit")).toBe(edit);
  expect(!!screen.queryByText("Run")).toBe(run);
});
it("refreshes before a bearer request and clears cached data on logout", async () => {
  await initialize();
  const store = vi.spyOn(window.Storage.prototype, "setItem");
  const before = queryCache();
  before.setQueryData(["workflows"], ["private"]);
  const fetcher = vi.fn().mockResolvedValue(new Response("[]"));
  vi.stubGlobal("fetch", fetcher);
  await api.workflows();
  expect(adapter.updateToken).toHaveBeenCalledWith(30);
  expect(fetcher.mock.calls[0][1].headers.get("Authorization")).toBe(
    "Bearer synthetic",
  );
  expect(store).not.toHaveBeenCalled();
  await logout();
  expect(adapter.logout).toHaveBeenCalled();
  expect(before.getQueryData(["workflows"])).toBeUndefined();
  expect(queryCache()).not.toBe(before);
});
it("drops data on an identity change", async () => {
  await initialize();
  const before = queryCache();
  before.setQueryData(["workflows"], ["north"]);
  adapter.tokenParsed.sub = "other";
  adapter.onAuthRefreshSuccess();
  expect(before.getQueryData(["workflows"])).toBeUndefined();
  expect(queryCache()).not.toBe(before);
});
it("closes protected views after refresh failure", async () => {
  await initialize();
  render(<Guard>Private data</Guard>);
  adapter.updateToken.mockRejectedValueOnce(new Error("expired"));
  await act(async () => {
    await expect(accessToken()).rejects.toThrow("expired");
  });
  expect(screen.getByText(/Session expired/)).toBeTruthy();
  expect(screen.queryByText("Private data")).toBeNull();
});
it.each([401, 403])("handles %i without replay", async (status) => {
  await initialize();
  render(<Guard>Private data</Guard>);
  act(() => rejected(status, adapter.token));
  expect(screen.queryByText("Private data")).toBeNull();
  expect(
    screen.getByText(status === 401 ? /Session expired/ : /Access denied/),
  ).toBeTruthy();
});
