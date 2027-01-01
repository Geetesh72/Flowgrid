import { Permission } from "../auth/Guard";
import { useRef, useState } from "react";
import { Link, useNavigate, useParams } from "react-router-dom";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { ArrowUpRight, GitBranch, Play, Plus, Search } from "lucide-react";
import {
  api,
  runPath,
  versionPath,
  type Policy,
  type Workflow,
} from "../shared/api";
import {
  Data,
  date,
  Empty,
  Failure,
  Title,
  usePager,
  useVersion,
  useWorkflows,
} from "../shared/ui";
import Editor from "./Editor";
import Graph from "./Graph";

export function Workflows() {
  const query = useWorkflows();
  const [term, set] = useState("");
  return (
    <>
      <Title
        title="Workflows"
        subtitle="Latest versions of registered workflows."
      >
        <Permission role="DEVELOPER">
          <Link className="btn primary" to="/workflows/new">
            <Plus />
            New workflow
          </Link>
        </Permission>
      </Title>
      <section className="panel">
        <label className="search">
          <Search size={17} />
          <input
            aria-label="Search workflows"
            placeholder="Search by name or ID"
            value={term}
            onChange={(e) => set(e.target.value)}
          />
        </label>
        <Data query={query}>
          {(all) => {
            const items = all.filter((w) =>
              (w.name + " " + w.id).toLowerCase().includes(term.toLowerCase()),
            );
            return items.length ? (
              <div className="scroll">
                <table>
                  <thead>
                    <tr>
                      <th>Workflow</th>
                      <th>Latest</th>
                      <th>Tasks</th>
                      <th>Created</th>
                      <th></th>
                    </tr>
                  </thead>
                  <tbody>
                    {items.map((w) => (
                      <tr key={w.id}>
                        <td>
                          <Link to={versionPath(w.id, w.version)}>
                            <GitBranch />
                            {w.name}
                          </Link>
                          <code className="block muted">{w.id}</code>
                        </td>
                        <td>v{w.version}</td>
                        <td>{w.tasks.length}</td>
                        <td>{date(w.createdAt)}</td>
                        <td>
                          <Link to={versionPath(w.id, w.version)}>
                            Open
                            <ArrowUpRight />
                          </Link>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            ) : (
              <Empty>
                {term
                  ? "No matching workflows."
                  : "Register your first workflow to get started."}
              </Empty>
            );
          }}
        </Data>
      </section>
    </>
  );
}

function Launch({ workflow: w }: { workflow: Workflow }) {
  const [custom, set] = useState(false);
  const [inputError, setInputError] = useState("");
  const sent = useRef({ request: "", key: "" });
  const navigate = useNavigate(),
    client = useQueryClient();
  const start = useMutation({
    mutationFn: ({ policy, input }: { policy?: Policy; input?: unknown }) => {
      // If a response was lost, trying again must not start a second run.
      const request = JSON.stringify([policy, input]);
      if (sent.current.request !== request)
        sent.current = { request, key: crypto.randomUUID() };
      return api.start(w.id, w.version, policy, input, sent.current.key);
    },
    onSuccess: (r) => {
      client.invalidateQueries({ queryKey: ["runs"] });
      navigate(runPath(r.executionId));
    },
  });
  return (
    <section className="panel mb-5">
      <form
        onSubmit={(e) => {
          e.preventDefault();
          const data = new FormData(e.currentTarget);
          const num = (name: string) => Number(data.get(name));
          const text = String(data.get("input")).trim();
          let input: unknown;
          try {
            if (text) input = JSON.parse(text);
          } catch {
            setInputError("Run input is not valid JSON.");
            return;
          }
          setInputError("");
          start.mutate({
            input,
            policy: custom
              ? {
                  maxAttempts: num("maxAttempts"),
                  initialDelayMs: num("initialDelayMs"),
                  multiplier: num("multiplier"),
                  maxDelayMs: num("maxDelayMs"),
                  jitter: num("jitter"),
                }
              : undefined,
          });
        }}
      >
        <h2>Run version {w.version}</h2>
        <label className="check">
          <input
            type="checkbox"
            checked={custom}
            onChange={(e) => set(e.target.checked)}
          />
          Customize retry policy for this run
        </label>
        {custom ? (
          <div className="grid sm:grid-cols-3 lg:grid-cols-5 gap-3 mb-3">
            <label>
              Max attempts
              <input
                name="maxAttempts"
                type="number"
                required
                defaultValue="3"
                min="1"
                max="1000"
              />
            </label>
            <label>
              Initial delay (ms)
              <input
                name="initialDelayMs"
                type="number"
                required
                defaultValue="1000"
                min="1"
                max="86400000"
              />
            </label>
            <label>
              Multiplier
              <input
                name="multiplier"
                type="number"
                required
                defaultValue="2"
                min="1"
                step="any"
              />
            </label>
            <label>
              Delay cap (ms)
              <input
                name="maxDelayMs"
                type="number"
                required
                defaultValue="30000"
                min="1"
                max="86400000"
              />
            </label>
            <label>
              Jitter (0–1)
              <input
                name="jitter"
                type="number"
                required
                defaultValue="0.2"
                step="any"
                min="0"
                max="1"
              />
            </label>
          </div>
        ) : (
          <p className="hint">Server defaults apply to all tasks.</p>
        )}
        <label className="mt-3">
          Run input (JSON, optional)
          <textarea
            name="input"
            rows={4}
            spellCheck={false}
            placeholder={'{"orderId": "A-100"}'}
          />
        </label>
        {inputError && (
          <div role="alert" className="notice">
            {inputError}
          </div>
        )}
        {start.error && <Failure error={start.error} />}
        <button className="primary mt-3" disabled={start.isPending}>
          <Play />
          {start.isPending ? "Starting…" : "Start execution"}
        </button>
      </form>
    </section>
  );
}

function Definition({ workflow: w }: { workflow: Workflow }) {
  const [launch, set] = useState(false);
  const pager = usePager();
  const history = useQuery({
    queryKey: ["history", w.id, pager.cursor],
    queryFn: () => api.history(w.id, pager.cursor),
  });
  const path = versionPath(w.id, w.version);
  return (
    <>
      <Title
        title={w.name}
        subtitle={
          <>
            <code>{w.id}</code> · v{w.version} · {date(w.createdAt)}
          </>
        }
      >
        <Permission role="DEVELOPER">
          <Link className="btn" to={path + "/edit"}>
            <Plus />
            New version
          </Link>
        </Permission>
        <Permission role="OPERATOR">
          <button
            className="primary"
            aria-expanded={launch}
            onClick={() => set(!launch)}
          >
            <Play />
            Run workflow
          </button>
        </Permission>
      </Title>
      <Permission role="OPERATOR">
        {launch && <Launch workflow={w} />}
      </Permission>
      <section className="panel mb-5">
        <div className="spread mb-4">
          <h2>Task graph · {w.tasks.length}</h2>
          <Link to={"/executions?workflowId=" + w.id + "&version=" + w.version}>
            View executions
            <ArrowUpRight />
          </Link>
        </div>
        <Graph tasks={w.tasks} />
        <details>
          <summary>Definition JSON</summary>
          <pre>{JSON.stringify(w, null, 2)}</pre>
        </details>
      </section>
      <section className="panel">
        <h2>Version history</h2>
        <Data query={history}>
          {(page) => (
            <>
              {page.rows.map((v) => (
                <div className="spread line" key={v.version}>
                  <Link to={versionPath(v.id, v.version)}>
                    v{v.version} · {v.name}
                  </Link>
                  {v.version === w.version && (
                    <span className="hint">Viewing</span>
                  )}
                  <span className="muted">
                    {v.taskCount} tasks · {date(v.createdAt)}
                  </span>
                </div>
              ))}
              {pager.controls(page.next)}
            </>
          )}
        </Data>
      </section>
    </>
  );
}
export function VersionView({ edit = false }: { edit?: boolean }) {
  const { id = "", version } = useParams();
  const query = useVersion(id, Number(version));
  return (
    <Data query={query}>
      {(w) =>
        edit ? (
          <Editor key={w.id + ":" + w.version} base={w} />
        ) : (
          <Definition key={w.id + ":" + w.version} workflow={w} />
        )
      }
    </Data>
  );
}
