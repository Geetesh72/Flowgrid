import { useState } from "react";
import { Link, useNavigate } from "react-router-dom";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { Braces, Plus, Trash2 } from "lucide-react";
import {
  api,
  Problem,
  versionPath,
  type Workflow,
  type Task,
} from "../shared/api";
import { Empty, Failure, Title } from "../shared/ui";
import {
  graphError,
  methods,
  parseTasks,
  removeTask,
  validate,
} from "./validation";
import Graph from "./Graph";

export default function Editor({ base }: { base?: Workflow }) {
  const navigate = useNavigate(),
    client = useQueryClient();
  const [id, setId] = useState(base?.id ?? ""),
    [name, setName] = useState(base?.name ?? "");
  const [tasks, setTasks] = useState<Task[]>(base?.tasks ?? []);
  const [selected, select] = useState(tasks[0]?.id);
  const [newId, setNewId] = useState("");
  const [error, setError] = useState("");
  const [json, setJson] = useState<string | null>(null);
  const current = tasks.find((t) => t.id === selected);
  const save = useMutation({
    mutationFn: () => api.save({ id, name, tasks }, base?.version),
    onSuccess: (w) => {
      client.invalidateQueries({ queryKey: ["workflows"] });
      client.invalidateQueries({ queryKey: ["history", id] });
      navigate(versionPath(id, w.version));
    },
  });
  function update(next: Task[]) {
    const issue = next.length && graphError(next);
    if (issue) {
      setError(issue);
      return false;
    }
    setTasks(next);
    setError("");
    return true;
  }
  // Undefined settings are left out of the saved JSON.
  function change(settings: Partial<Task>) {
    update(tasks.map((t) => (t === current ? { ...t, ...settings } : t)));
  }
  function link(from: string, to: string, add = true) {
    if (
      update(
        tasks.map((t) =>
          t.id === to
            ? {
                ...t,
                dependsOn: add
                  ? [...t.dependsOn, from]
                  : t.dependsOn.filter((d) => d !== from),
              }
            : t,
        ),
      )
    )
      select(to);
  }
  function add() {
    const value = newId.trim();
    if (update([...tasks, { id: value, dependsOn: [] }])) {
      select(value);
      setNewId("");
    }
  }
  function apply() {
    try {
      const parsed = parseTasks(json!);
      update(parsed);
      select(parsed[0].id);
      setJson(null);
    } catch (e) {
      setError((e as Error).message);
    }
  }
  return (
    <form
      onSubmit={(e) => {
        e.preventDefault();
        if (json !== null || save.isPending) return;
        if (newId.trim()) {
          setError("Add the pending task or clear its ID before saving.");
          return;
        }
        const issue = validate({ id, name, tasks });
        setError(issue ?? "");
        if (!issue) save.mutate();
      }}
    >
      <Title
        title={base ? "New version" : "New workflow"}
        subtitle={
          base
            ? "Editing v" + base.version + " · Older versions stay unchanged."
            : "Define a workflow and connect its tasks."
        }
      >
        <Link
          className="btn"
          to={base ? versionPath(id, base.version) : "/workflows"}
        >
          Cancel
        </Link>
        <button className="primary" disabled={save.isPending || json !== null}>
          {save.isPending
            ? "Saving…"
            : base
              ? "Create version"
              : "Register workflow"}
        </button>
      </Title>
      <fieldset disabled={save.isPending}>
        <div className="panel grid sm:grid-cols-2 gap-4 mb-5">
          <label>
            Workflow ID
            <input
              disabled={!!base}
              placeholder="order-processing"
              value={id}
              onChange={(e) => setId(e.target.value)}
            />
          </label>
          <label>
            Workflow name
            <input
              placeholder="Order processing"
              value={name}
              onChange={(e) => setName(e.target.value)}
            />
          </label>
        </div>
        {save.error && <Failure error={save.error} />}
        {base && save.error instanceof Problem && save.error.status === 409 && (
          <p className="panel mb-4">
            Your edits are still here.{" "}
            <Link target="_blank" rel="noopener" to="/workflows">
              Open latest workflows in another tab
            </Link>{" "}
            and reconcile your tasks against the latest version.
          </p>
        )}
        {error && (
          <div role="alert" className="notice">
            {error}
          </div>
        )}
        <section className="panel">
          <div className="spread mb-4">
            <h2>Task graph · {tasks.length}</h2>
            <button
              type="button"
              onClick={() => {
                setJson(json === null ? JSON.stringify(tasks, null, 2) : null);
                setError("");
              }}
            >
              <Braces />
              {json === null ? "Edit JSON" : "Discard JSON edits"}
            </button>
          </div>
          {json !== null ? (
            <>
              <label>
                Tasks JSON
                <textarea
                  rows={15}
                  spellCheck={false}
                  value={json}
                  onChange={(e) => setJson(e.target.value)}
                />
              </label>
              <button type="button" className="primary mt-3" onClick={apply}>
                Apply JSON
              </button>
            </>
          ) : (
            <div className="grid lg:grid-cols-[1fr_265px] gap-5">
              <div className="min-w-0">
                {tasks.length ? (
                  <Graph
                    tasks={tasks}
                    selected={selected}
                    onSelect={select}
                    onConnect={link}
                  />
                ) : (
                  <Empty>Add a task to start building your graph.</Empty>
                )}
                <p className="hint mt-3">
                  Drag between nodes or select prerequisites in the task panel.
                  Retry settings apply to the entire run at launch.
                </p>
              </div>
              <div>
                <label>
                  New task ID
                  <input
                    value={newId}
                    placeholder="validate"
                    onChange={(e) => setNewId(e.target.value)}
                    onKeyDown={(e) => {
                      if (e.key === "Enter") {
                        e.preventDefault();
                        add();
                      }
                    }}
                  />
                </label>
                <button type="button" className="w-full mt-2" onClick={add}>
                  <Plus />
                  Add task
                </button>
                {current && (
                  <>
                    <label className="mt-5">
                      Selected task
                      <select
                        value={selected}
                        onChange={(e) => select(e.target.value)}
                      >
                        {tasks.map((t) => (
                          <option key={t.id} value={t.id}>
                            {t.id}
                          </option>
                        ))}
                      </select>
                    </label>
                    <fieldset className="my-4">
                      <legend>Depends on</legend>
                      {tasks.length === 1 && (
                        <p className="hint">Add another task to connect it.</p>
                      )}
                      {tasks
                        .filter((t) => t !== current)
                        .map((t) => (
                          <label className="check" key={t.id}>
                            <input
                              type="checkbox"
                              checked={current.dependsOn.includes(t.id)}
                              onChange={(e) =>
                                link(t.id, selected, e.target.checked)
                              }
                            />
                            {t.id}
                          </label>
                        ))}
                    </fieldset>
                    <label className="mb-4">
                      Timeout (ms)
                      <input
                        type="number"
                        min={1}
                        placeholder="Engine default"
                        value={current.timeoutMs ?? ""}
                        onChange={(e) => {
                          change({
                            timeoutMs: e.target.value
                              ? Number(e.target.value)
                              : undefined,
                          });
                        }}
                      />
                    </label>
                    <label className="mb-4">
                      Run only if
                      <input
                        placeholder="Always"
                        value={current.when ?? ""}
                        onChange={(e) =>
                          change({ when: e.target.value || undefined })
                        }
                      />
                    </label>
                    {current.when && (
                      <p className="hint mb-4">
                        For example, amount &gt; 10000. Use Edit JSON to define
                        amount under inputs. Otherwise the task is skipped.
                      </p>
                    )}
                    <label className="mb-4">
                      Action
                      <select
                        value={current.http?.method ?? ""}
                        onChange={(e) =>
                          change({
                            http: e.target.value
                              ? {
                                  url: "",
                                  ...current.http,
                                  method: e.target.value,
                                }
                              : undefined,
                          })
                        }
                      >
                        <option value="">Simulated</option>
                        {methods.map((m) => (
                          <option key={m} value={m}>
                            HTTP {m}
                          </option>
                        ))}
                      </select>
                    </label>
                    {current.http && (
                      <div className="mb-4">
                        <label>
                          URL
                          <input
                            placeholder="https://api.example.com/orders"
                            value={current.http.url}
                            onChange={(e) =>
                              change({
                                http: { ...current.http!, url: e.target.value },
                              })
                            }
                          />
                        </label>
                        <p className="hint mt-2">
                          Use Edit JSON to add a body or inputs. Do not include
                          secrets.
                        </p>
                      </div>
                    )}
                    <label className="check">
                      <input
                        type="checkbox"
                        checked={!!current.undo}
                        onChange={(e) =>
                          change({ undo: e.target.checked ? {} : undefined })
                        }
                      />
                      Undo if the run fails later
                    </label>
                    {current.undo && current.http && !current.undo.http && (
                      <p className="hint mb-4">
                        Use Edit JSON to add the http request that undoes this
                        task.
                      </p>
                    )}
                    <button
                      type="button"
                      className="danger"
                      onClick={() => {
                        const rest = removeTask(tasks, selected);
                        update(rest);
                        select(rest[0]?.id);
                      }}
                    >
                      <Trash2 />
                      Remove task
                    </button>
                  </>
                )}
              </div>
            </div>
          )}
        </section>
      </fieldset>
    </form>
  );
}
