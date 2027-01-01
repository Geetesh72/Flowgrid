import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Link, useParams } from "react-router-dom";
import { RefreshCw } from "lucide-react";
import {
  active,
  api,
  versionPath,
  type Snapshot,
  type TaskRun,
} from "../shared/api";
import {
  Badge,
  Data,
  date,
  Empty,
  Failure,
  human,
  Title,
  usePager,
  useVersion,
} from "../shared/ui";
import { Permission } from "../auth/Guard";
import Graph from "../workflows/Graph";

function Attempts({ id, task }: { id: string; task: TaskRun }) {
  const pager = usePager();
  const query = useQuery({
    queryKey: [
      "attempts",
      id,
      task.id,
      task.attemptCount,
      task.status,
      pager.cursor,
    ],
    queryFn: () => api.attempts(id, task.id, pager.cursor),
  });
  return (
    <section className="panel">
      <h2>Attempt history · {task.id}</h2>
      {task.failureReason && <p>{task.failureReason}</p>}
      {task.nextAttemptAt && (
        <p>Next attempt after {date(task.nextAttemptAt)}</p>
      )}
      <Data query={query}>
        {(page) => (
          <>
            {!page.rows.length && (
              <Empty>No recorded claims for this task.</Empty>
            )}
            {page.rows.map((a) => (
              <div className="line" key={a.claimNumber}>
                <div className="spread">
                  <strong>
                    Attempt {a.businessAttempt} · Claim {a.claimInAttempt}
                  </strong>
                  <Badge value={a.outcome} />
                </div>
                <div className="hint">
                  {date(a.claimedAt)} –{" "}
                  {a.finishedAt ? date(a.finishedAt) : "In progress"}
                </div>
                {a.failureReason && <p>{a.failureReason}</p>}
                {a.nextAttemptAt && (
                  <p>Retry scheduled for {date(a.nextAttemptAt)}</p>
                )}
              </div>
            ))}
            {pager.controls(page.next)}
          </>
        )}
      </Data>
    </section>
  );
}
function Value({
  title,
  load,
  name,
}: {
  title: string;
  name: string[];
  load: () => Promise<{ value: unknown }>;
}) {
  const query = useQuery({ queryKey: name, queryFn: load });
  return (
    <section className="panel">
      <h2>{title}</h2>
      <Data query={query}>
        {({ value }) =>
          value === null ? (
            <Empty>Nothing was stored.</Empty>
          ) : (
            <pre className="scroll">{JSON.stringify(value, null, 2)}</pre>
          )
        }
      </Data>
    </section>
  );
}
function Events({ run }: { run: Snapshot }) {
  const pager = usePager();
  const query = useQuery({
    queryKey: ["events", run.executionId, pager.cursor, run.status],
    queryFn: () => api.events(run.executionId, pager.cursor),
    refetchInterval: active(run) ? 3000 : false,
  });
  return (
    <section className="panel">
      <div className="spread">
        <h2>Audit timeline</h2>
        <button
          onClick={() => {
            if (pager.cursor) pager.reset();
            else query.refetch();
          }}
        >
          <RefreshCw />
          Refresh from start
        </button>
      </div>
      <p className="hint mt-2">
        Kafka delivery may lag or arrive out of order. Refresh to include late
        events.
      </p>
      <Data query={query}>
        {(page) => (
          <>
            {!page.rows.length && <Empty>Waiting for audit events.</Empty>}
            <ol className="timeline">
              {page.rows.map((e) => (
                <li key={e.eventId}>
                  <strong>{human(e.eventType)}</strong>{" "}
                  {e.taskId && <code>{e.taskId}</code>}
                  <div className="hint">
                    {date(e.occurredAt)} {e.data.failureReason}
                  </div>
                </li>
              ))}
            </ol>
            {pager.controls(page.next)}
          </>
        )}
      </Data>
    </section>
  );
}
function Change({
  id,
  label,
  question,
  danger = false,
  request,
}: {
  id: string;
  label: string;
  question: string;
  danger?: boolean;
  request: (id: string) => Promise<Snapshot>;
}) {
  const client = useQueryClient();
  const change = useMutation({
    mutationFn: () => request(id),
    onSuccess: (run) => client.setQueryData(["snapshot", id], run),
  });
  return (
    <>
      <button
        className={danger ? "danger" : "primary"}
        disabled={change.isPending}
        onClick={() => {
          if (confirm(question)) change.mutate();
        }}
      >
        {change.isPending ? "Sending…" : label}
      </button>
      {change.error && <Failure error={change.error} />}
    </>
  );
}
function SnapshotView({ run }: { run: Snapshot }) {
  const [selected, select] = useState(run.tasks[0].id);
  const task = run.tasks.find((t) => t.id === selected)!;
  const workflow = useVersion(run.workflowId, run.version);
  const defined = run.tasks.filter((t) => !t.undoOf);
  const skipped = defined.filter((t) => t.status === "SKIPPED").length;
  const undos = run.tasks.filter((t) => t.undoOf);
  // Once a run has been undone, only the undo itself can be retried.
  const retryable = undos.length
    ? undos.some((t) => t.status === "FAILED")
    : run.status === "FAILED";
  return (
    <>
      <Title
        title={
          <>
            {run.workflowId} <Badge value={run.status} />
          </>
        }
        subtitle={
          <>
            <code>{run.executionId}</code> · {date(run.createdAt)}
          </>
        }
      >
        {active(run) && !run.failureReason && (
          <Permission role="OPERATOR">
            <Change
              key="cancel"
              id={run.executionId}
              label="Cancel run"
              danger
              question="Cancel this run? Running tasks finish first, then completed tasks with an undo step are undone."
              request={api.cancel}
            />
          </Permission>
        )}
        {!active(run) && retryable && (
          <Permission role="OPERATOR">
            <Change
              key="retry"
              id={run.executionId}
              label={undos.length ? "Retry failed undo" : "Retry failed tasks"}
              question="Retry the failed tasks? Tasks that succeeded will not run again."
              request={api.retry}
            />
          </Permission>
        )}
        <Link className="btn" to={versionPath(run.workflowId, run.version)}>
          Definition v{run.version}
        </Link>
      </Title>
      {run.failureReason && (
        <div className="notice">
          {run.failureReason}
          {active(run) && ". Finishing running and undo tasks."}
        </div>
      )}
      <section className="panel mb-5">
        <div className="spread mb-3">
          <h2>Task progress</h2>
          <span aria-live="polite">
            {defined.filter((t) => t.status === "SUCCEEDED").length} of{" "}
            {defined.length} succeeded
            {skipped > 0 && ", " + skipped + " skipped"}
            {undos.length > 0 &&
              ", " +
                undos.filter((t) => t.status === "SUCCEEDED").length +
                " of " +
                undos.length +
                " undone"}
          </span>
        </div>
        <Data query={workflow}>
          {(w) => (
            <Graph
              tasks={w.tasks}
              runs={run.tasks}
              selected={selected}
              onSelect={select}
            />
          )}
        </Data>
        <div className="scroll">
          <table>
            <thead>
              <tr>
                <th>Task</th>
                <th>Status</th>
                <th>Attempts</th>
                <th>Claims</th>
                <th>Started</th>
                <th>Finished</th>
              </tr>
            </thead>
            <tbody>
              {run.tasks.map((t) => (
                <tr key={t.id} className={t.id === selected ? "chosen" : ""}>
                  <td>
                    <button
                      className="plain"
                      aria-pressed={selected === t.id}
                      onClick={() => select(t.id)}
                    >
                      {t.id}
                    </button>
                  </td>
                  <td>
                    <Badge value={t.status} />
                  </td>
                  <td>{t.businessAttempt}</td>
                  <td>{t.attemptCount}</td>
                  <td>{t.startedAt ? date(t.startedAt) : "—"}</td>
                  <td>{t.finishedAt ? date(t.finishedAt) : "—"}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </section>
      <div className="grid lg:grid-cols-2 gap-5 items-start">
        <Attempts key={selected} task={task} id={run.executionId} />
        <Events run={run} />
        <Value
          title="Run input"
          name={["input", run.executionId]}
          load={() => api.input(run.executionId)}
        />
        {task.status === "SUCCEEDED" && (
          <Value
            title={"Output · " + task.id}
            name={["output", run.executionId, task.id]}
            load={() => api.output(run.executionId, task.id)}
          />
        )}
      </div>
    </>
  );
}
export default function Detail() {
  const { executionId: id = "" } = useParams();
  const query = useQuery({
    queryKey: ["snapshot", id],
    queryFn: () => api.snapshot(id),
    refetchInterval: (q) =>
      q.state.data && active(q.state.data) ? 750 : false,
  });
  return (
    <Data query={query}>{(run) => <SnapshotView key={id} run={run} />}</Data>
  );
}
