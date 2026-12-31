import type { ReactNode } from "react";
import { QueryClientProvider } from "@tanstack/react-query";
import { login, logout, may, queryCache, useSession } from "./session";

export function Guard({ children }: { children: ReactNode }) {
  const session = useSession();
  if (session.status === "ready")
    return (
      <QueryClientProvider key={session.identity} client={queryCache()}>
        {children}
      </QueryClientProvider>
    );
  const denied = session.status === "forbidden",
    error = session.status === "error";
  return (
    <main className="min-h-screen grid place-items-center">
      <section className="panel max-w-md w-full">
        <div className="brand">
          <img src="/grid.svg" alt="" width="32" />
          FlowGrid
        </div>
        <h1>Developer console</h1>
        <p role="status" className="muted my-4">
          {
            {
              checking: "Checking your session…",
              anonymous: "Sign in with your local Keycloak account.",
              expired: "Session expired. Sign in again.",
              error: "Unable to connect to Keycloak. Check the local service.",
              forbidden:
                "Access denied. Check your tenant membership and role.",
            }[session.status]
          }
        </p>
        {session.status !== "checking" && (
          <button
            className="primary"
            onClick={error ? () => location.reload() : denied ? logout : login}
          >
            {error ? "Retry" : denied ? "Sign out" : "Sign in"}
          </button>
        )}
      </section>
    </main>
  );
}
export function Permission({
  role,
  children,
  route = false,
}: {
  role: "DEVELOPER" | "OPERATOR";
  children: ReactNode;
  route?: boolean;
}) {
  const { roles } = useSession();
  return may(roles, role) ? (
    children
  ) : route ? (
    <div role="alert" className="notice">
      Your role cannot edit workflows.
    </div>
  ) : null;
}
