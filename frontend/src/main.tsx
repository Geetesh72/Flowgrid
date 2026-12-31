import { Guard, Permission } from "./auth/Guard";
import { initialize, logout, useSession } from "./auth/session";
import { lazy, StrictMode, Suspense, useState } from "react";
import { createRoot } from "react-dom/client";
import {
  BrowserRouter,
  Link,
  NavLink,
  Route,
  Routes,
  useLocation,
} from "react-router-dom";
import { useIsFetching, useQueryClient } from "@tanstack/react-query";
import {
  Activity,
  ChevronRight,
  LayoutDashboard,
  Menu,
  Monitor,
  Moon,
  RefreshCw,
  Sun,
  Workflow,
  X,
} from "lucide-react";
import { Executions } from "./executions/Executions";
import "./style.css";

const Overview = lazy(() => import("./Overview"));
const Workflows = lazy(() =>
  import("./workflows/Workflows").then((m) => ({ default: m.Workflows })),
);
const VersionView = lazy(() =>
  import("./workflows/Workflows").then((m) => ({ default: m.VersionView })),
);
const Editor = lazy(() => import("./workflows/Editor"));
const Detail = lazy(() => import("./executions/Detail"));
const links = [
  { to: "/", label: "Overview", Icon: LayoutDashboard },
  { to: "/workflows", label: "Workflows", Icon: Workflow },
  { to: "/executions", label: "Executions", Icon: Activity },
];
void initialize();
function App() {
  const { name } = useSession();
  const [dark, setDark] = useState(() => localStorage.theme === "dark");
  const [open, setOpen] = useState(false);
  const query = useQueryClient();
  const fetching = useIsFetching();
  const { pathname } = useLocation();
  const current = links.find((l) =>
    l.to === "/" ? pathname === "/" : pathname.startsWith(l.to),
  );
  return (
    <div
      className={dark ? "dark" : ""}
      onKeyDown={(e) => {
        if (e.key === "Escape") setOpen(false);
      }}
    >
      {open && (
        <div className="shade md:hidden" onClick={() => setOpen(false)} />
      )}
      <aside className={open ? "open" : ""}>
        <div className="brand">
          <img src="/grid.svg" alt="" width="32" />
          FlowGrid
          <button
            className="md:hidden! ml-auto"
            aria-label="Close navigation"
            onClick={() => setOpen(false)}
          >
            <X />
          </button>
        </div>
        <div className="eyebrow">Workspace</div>
        <nav>
          {links.map(({ to, label, Icon }) => (
            <NavLink onClick={() => setOpen(false)} key={to} to={to}>
              <Icon />
              {label}
            </NavLink>
          ))}
        </nav>
        <div className="mt-auto mb-3 truncate" title={name}>
          {name}
        </div>
        <button onClick={logout}>Sign out</button>
        <div className="local" style={{ marginTop: 12 }}>
          <Monitor />
          <div>
            <strong>Local environment</strong>
            <div className="hint">127.0.0.1 · API v1</div>
          </div>
        </div>
      </aside>
      <div className="md:ml-56 min-h-screen">
        <header>
          <div className="row">
            <button
              className="md:hidden!"
              aria-label="Open navigation"
              onClick={() => setOpen(true)}
            >
              <Menu />
            </button>
            <span className="hidden sm:inline">Console</span>
            <ChevronRight className="hidden sm:inline" size={15} />
            <strong>{current?.label ?? "Page"}</strong>
          </div>
          <div className="row">
            <button
              title="Refresh data"
              aria-label="Refresh data"
              onClick={() => query.invalidateQueries()}
            >
              <RefreshCw className={fetching ? "animate-spin" : ""} />
            </button>
            <button
              title="Toggle theme"
              aria-label="Toggle dark theme"
              aria-pressed={dark}
              onClick={() => {
                localStorage.theme = dark ? "light" : "dark";
                setDark(!dark);
              }}
            >
              {dark ? <Sun /> : <Moon />}
            </button>
          </div>
        </header>
        <main>
          <Suspense fallback={<p role="status">Loading console…</p>}>
            <Routes>
              <Route path="/" element={<Overview />} />
              <Route path="/workflows" element={<Workflows />} />
              <Route
                path="/workflows/new"
                element={
                  <Permission role="DEVELOPER" route>
                    <Editor />
                  </Permission>
                }
              />
              <Route
                path="/workflows/:id/versions/:version"
                element={<VersionView />}
              />
              <Route
                path="/workflows/:id/versions/:version/edit"
                element={
                  <Permission role="DEVELOPER" route>
                    <VersionView edit />
                  </Permission>
                }
              />
              <Route path="/executions" element={<Executions />} />
              <Route path="/executions/:executionId" element={<Detail />} />
              <Route
                path="*"
                element={
                  <Link to="/">Page not found · Return to overview</Link>
                }
              />
            </Routes>
          </Suspense>
        </main>
      </div>
    </div>
  );
}
createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <Guard>
      <BrowserRouter>
        <App />
      </BrowserRouter>
    </Guard>
  </StrictMode>,
);
