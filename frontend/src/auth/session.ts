import Keycloak from "keycloak-js";
import { QueryClient } from "@tanstack/react-query";
import { useSyncExternalStore } from "react";

const keycloak = new Keycloak({
  url:
    import.meta.env.MODE === "demo"
      ? "http://127.0.0.1:38180"
      : "http://127.0.0.1:8180",
  realm: "flowgrid",
  clientId: "flowgrid-console",
});
const redirectUri = location.origin + "/";
type AuthState = {
  status:
    "checking" | "anonymous" | "expired" | "error" | "forbidden" | "ready";
  identity?: string;
  name?: string;
  roles: string[];
};
let state: AuthState = { status: "checking", roles: [] };
const listeners = new Set<() => void>();
let cache = newCache();
function newCache() {
  return new QueryClient({
    defaultOptions: { queries: { retry: false, staleTime: 3000 } },
  });
}
function change(next: AuthState) {
  if (
    state.identity !== next.identity ||
    next.status !== "ready" ||
    state.roles.join() !== next.roles.join()
  ) {
    cache.clear();
    cache = newCache();
  }
  state = next;
  listeners.forEach((fn) => fn());
}
function ready() {
  const claims = keycloak.tokenParsed;
  if (!claims?.sub || !keycloak.authenticated) return expire();
  change({
    status: "ready",
    identity: claims.iss + "|" + claims.sub,
    name: claims.preferred_username,
    roles: claims.realm_access?.roles ?? [],
  });
}
function expire() {
  change({ status: "expired", roles: [] });
  keycloak.clearToken();
}
function subscribe(fn: () => void) {
  listeners.add(fn);
  return () => {
    listeners.delete(fn);
  };
}
export const useSession = () => useSyncExternalStore(subscribe, () => state);
export const queryCache = () => cache;
export const may = (roles: string[], role: "DEVELOPER" | "OPERATOR") =>
  roles.includes("ADMIN") || roles.includes(role);

export async function initialize() {
  keycloak.onAuthLogout = () => {
    if (state.status === "ready") change({ status: "expired", roles: [] });
  };
  keycloak.onAuthRefreshSuccess = () => {
    if (state.status === "ready") ready();
  };
  keycloak.onTokenExpired = () => {
    if (state.status === "ready") void accessToken().catch(() => {});
  };
  // Only the local route survives the round trip. The adapter owns PKCE state.
  if (location.pathname !== "/")
    sessionStorage.setItem("returnPath", location.pathname + location.search);
  try {
    const loggedIn = await keycloak.init({
      onLoad: "check-sso",
      redirectUri,
      pkceMethod: "S256",
      flow: "standard",
      responseMode: "fragment",
      enableLogging: false,
    });
    if (!loggedIn) {
      change({ status: "anonymous", roles: [] });
      return;
    }
    const path = sessionStorage.getItem("returnPath");
    sessionStorage.removeItem("returnPath");
    if (path && /^\/(workflows|executions)(\/|\?|$)/.test(path))
      history.replaceState(null, "", path);
    ready();
  } catch {
    change({ status: "error", roles: [] });
  }
}
export async function login() {
  try {
    await keycloak.login({ redirectUri });
  } catch {
    change({ status: "error", roles: [] });
  }
}
export async function logout() {
  change({ status: "anonymous", roles: [] });
  sessionStorage.removeItem("returnPath");
  try {
    await keycloak.logout({ redirectUri, logoutMethod: "POST" });
  } catch {
    change({ status: "error", roles: [] });
  } finally {
    keycloak.clearToken();
  }
}
export async function accessToken() {
  const session = cache;
  if (state.status !== "ready") throw new Error("Sign in to continue.");
  try {
    await keycloak.updateToken(30);
  } catch {
    if (session === cache) expire();
    throw new Error("Session expired. Sign in again.");
  }
  if (session !== cache || !keycloak.token) throw new Error("Session changed.");
  return keycloak.token;
}
export function rejected(status: number, token: string) {
  if (keycloak.token !== token || state.status !== "ready") return;
  if (status === 401) expire();
  if (status === 403) change({ status: "forbidden", roles: [] });
}
