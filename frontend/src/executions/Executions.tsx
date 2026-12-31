import { Link, useSearchParams } from "react-router-dom";
import { useQuery } from "@tanstack/react-query";
import { ChevronRight, SlidersHorizontal } from "lucide-react";
import {
  active,
  api,
  runPath,
  statuses,
  type Filters,
  type Summary,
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
  useWorkflows,
} from "../shared/ui";

export function RunTable({ rows }: { rows: Summary[] }) {
  if (!rows.length) return <Empty>No executions found.</Empty>;
  return (
    <div className="scroll">
      <table className="run-list">
        <thead>
          <tr>
            <th>Workflow</th>
            <th>Execution ID</th>
            <th>Status</th>
            <th>Created</th>
            <th>Duration</th>
            <th />
          </tr>
        </thead>
        <tbody>
          {rows.map((r) => (
            <tr key={r.executionId}>
              <td>
                <Link to={runPath(r.executionId)}>{r.workflowName}</Link>{" "}
                <small>v{r.version}</small>
              </td>
              <td>
                <Link to={runPath(r.executionId)} title={r.executionId}>
                  <code>{r.executionId.slice(0, 8)}</code>
                </Link>
              </td>
              <td>
                <Badge value={r.status} />
              </td>
              <td>{date(r.createdAt)}</td>
              <td>
                {r.finishedAt && r.startedAt
                  ? (
                      (Date.parse(r.finishedAt) - Date.parse(r.startedAt)) /
                      1000
                    ).toFixed(2) + " s"
                  : "—"}
              </td>
              <td>
                <ChevronRight size={15} />
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

export function useRuns(filters: Filters, cursor: string, limit = 10) {
  return useQuery({
    queryKey: ["runs", filters, cursor, limit],
    queryFn: () => api.runs(filters, cursor, limit),
    refetchInterval: (q) => (q.state.data?.rows.some(active) ? 4000 : false),
  });
}

function Results({ filters }: { filters: Filters }) {
  const pager = usePager();
  const query = useRuns(filters, pager.cursor);
  return (
    <Data query={query}>
      {(page) => (
        <>
          <RunTable rows={page.rows} />
          {pager.controls(page.next)}
        </>
      )}
    </Data>
  );
}
export function Executions() {
  const [params, setParams] = useSearchParams();
  const workflows = useWorkflows();

  const filters = {
    workflowId: params.get("workflowId") ?? "",
    version: params.get("version") ?? "",
    status: params.get("status") ?? "",
  };
  return (
    <>
      <Title
        title="Executions"
        subtitle="Inspect workflow runs and task outcomes."
      />
      <section className="panel">
        {workflows.error && (
          <Failure error={workflows.error} retry={() => workflows.refetch()} />
        )}
        <form
          key={"form-" + params.toString()}
          className="row items-end mb-3"
          onSubmit={(e) => {
            e.preventDefault();
            const values = new URLSearchParams();
            new FormData(e.currentTarget).forEach((v, k) => {
              if (v) values.set(k, String(v));
            });
            setParams(values);
          }}
        >
          <label>
            Workflow
            <select
              name="workflowId"
              defaultValue={filters.workflowId}
              key={workflows.data?.length}
            >
              <option value="">All workflows</option>
              {workflows.data?.map((w) => (
                <option value={w.id} key={w.id}>
                  {w.id}
                </option>
              ))}
            </select>
          </label>
          <label>
            Version
            <input
              className="max-w-28"
              name="version"
              type="number"
              min="1"
              max="2147483647"
              placeholder="All"
              defaultValue={filters.version}
            />
          </label>
          <label>
            Status
            <select name="status" defaultValue={filters.status}>
              <option value="">All statuses</option>
              {statuses.map((s) => (
                <option key={s} value={s}>
                  {human(s)}
                </option>
              ))}
            </select>
          </label>
          <button>
            <SlidersHorizontal />
            Apply filters
          </button>
          <button type="reset" onClick={() => setParams({})}>
            Reset
          </button>
        </form>
        <Results key={params.toString()} filters={filters} />
      </section>
    </>
  );
}
