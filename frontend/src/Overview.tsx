import { Permission } from "./auth/Guard";
import { Link } from "react-router-dom";
import {
  BarChart,
  Bar,
  CartesianGrid,
  ResponsiveContainer,
  Tooltip,
  XAxis,
  YAxis,
} from "recharts";
import {
  ArrowRight,
  Plus,
  Workflow,
  Activity,
  CircleCheck,
  CircleX,
} from "lucide-react";
import { RunTable, useRuns } from "./executions/Executions";
import { statuses, active, type Summary } from "./shared/api";
import { Badge, Data, Empty, Title, useWorkflows } from "./shared/ui";

function ActivityChart({ rows }: { rows: Summary[] }) {
  const days = Array.from({ length: 7 }, (_, i) => {
    const day = new Date();
    day.setDate(day.getDate() + i - 6);
    return {
      day: day.toLocaleDateString(undefined, {
        month: "short",
        day: "numeric",
      }),
      Executions: rows.filter(
        (r) => new Date(r.createdAt).toDateString() === day.toDateString(),
      ).length,
    };
  });
  return (
    <div className="grid lg:grid-cols-[1.8fr_1fr] gap-5 my-5">
      <section className="panel">
        <div className="spread">
          <h2>Execution activity</h2>
          <small>Last 7 days</small>
        </div>
        {days.some((d) => d.Executions) ? (
          <div className="mt-5 h-48">
            <p className="sr-only">
              {days
                .map((d) => d.day + " — " + d.Executions + " executions")
                .join(", ")}
            </p>
            <ResponsiveContainer width="100%" height="100%">
              <BarChart data={days} margin={{ left: -24, top: 4 }}>
                <CartesianGrid
                  vertical={false}
                  strokeDasharray="4 4"
                  stroke="var(--border)"
                />
                <XAxis
                  dataKey="day"
                  axisLine={false}
                  tickLine={false}
                  tickMargin={10}
                  fontSize={11}
                  stroke="var(--muted)"
                />
                <YAxis
                  allowDecimals={false}
                  axisLine={false}
                  tickLine={false}
                  fontSize={11}
                  stroke="var(--muted)"
                />
                <Tooltip
                  cursor={{ fill: "var(--hover)" }}
                  contentStyle={{
                    background: "var(--surface)",
                    borderColor: "var(--border)",
                    borderRadius: 10,
                  }}
                />
                <Bar
                  isAnimationActive={false}
                  dataKey="Executions"
                  fill="var(--brand)"
                  radius={[5, 5, 0, 0]}
                  maxBarSize={42}
                />
              </BarChart>
            </ResponsiveContainer>
          </div>
        ) : (
          <Empty>No executions in the last seven days.</Empty>
        )}
      </section>
      <section className="panel">
        <h2>Status breakdown</h2>
        {statuses.map((s) => {
          const count = rows.filter((r) => r.status === s).length;
          return (
            <div key={s} className="mt-4">
              <div className="spread">
                <Badge value={s} />
                <strong>{count}</strong>
              </div>
              <div className="track">
                <div
                  className={s}
                  style={{
                    width:
                      (rows.length ? (100 * count) / rows.length : 0) + "%",
                  }}
                />
              </div>
            </div>
          );
        })}
      </section>
    </div>
  );
}
export default function Overview() {
  const workflows = useWorkflows(),
    runs = useRuns({}, "", 100);
  return (
    <>
      <Title
        title="Overview"
        subtitle="Workflow inventory and recent execution health."
      >
        <Permission role="DEVELOPER">
          <Link className="btn primary" to="/workflows/new">
            <Plus />
            New workflow
          </Link>
        </Permission>
      </Title>
      <div className="spread mb-3">
        <h2>Workspace snapshot</h2>
        <span className="hint">
          Execution metrics use{" "}
          {runs.data
            ? "the latest " + runs.data.rows.length
            : "up to 100 recent"}{" "}
          runs · Local time
        </span>
      </div>
      <div className="grid grid-cols-2 lg:grid-cols-4 gap-3 sm:gap-5">
        <div className="panel metric">
          <Workflow />
          <Link to="/workflows">Workflows</Link>
          <Data query={workflows}>
            {(items) => <strong>{items.length}</strong>}
          </Data>
        </div>
        <Data query={runs}>
          {({ rows }) => (
            <>
              <div className="panel metric RUNNING">
                <Activity />
                <span>Active runs</span>
                <strong>{rows.filter(active).length}</strong>
              </div>
              <div className="panel metric SUCCEEDED">
                <CircleCheck />
                <span>Succeeded</span>
                <strong>
                  {rows.filter((r) => r.status === "SUCCEEDED").length}
                </strong>
              </div>
              <div className="panel metric FAILED">
                <CircleX />
                <span>Failed</span>
                <strong>
                  {rows.filter((r) => r.status === "FAILED").length}
                </strong>
              </div>
            </>
          )}
        </Data>
      </div>
      {runs.data && (
        <>
          <ActivityChart rows={runs.data.rows} />
          <section className="panel">
            <div className="spread">
              <h2>Recent executions</h2>
              <Link to="/executions">
                View all
                <ArrowRight />
              </Link>
            </div>
            {runs.data.rows.length ? (
              <RunTable rows={runs.data.rows.slice(0, 5)} />
            ) : (
              <Empty>
                Start a run from a <Link to="/workflows">workflow version</Link>{" "}
                to see it here.
              </Empty>
            )}
          </section>
        </>
      )}
    </>
  );
}
