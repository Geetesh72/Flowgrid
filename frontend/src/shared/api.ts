import { accessToken, rejected } from "../auth/session";
export type HttpCall = { method: string; url: string; body?: unknown };
type Inputs = Record<string, { task?: string; path: string }>;
export type Task = {
  id: string;
  dependsOn: string[];
  timeoutMs?: number;
  http?: HttpCall;
  inputs?: Inputs;
  when?: string;
  undo?: { http?: HttpCall; inputs?: Inputs };
};
export type Draft = { id: string; name: string; tasks: Task[] };
export type Workflow = Draft & { version: number; createdAt: string };
export type Version = Omit<Workflow, "tasks"> & { taskCount: number };
export const statuses = [
  "QUEUED",
  "RUNNING",
  "SUCCEEDED",
  "FAILED",
  "CANCELLED",
] as const;
export type Status = (typeof statuses)[number];
export type TaskStatus =
  Exclude<Status, "QUEUED" | "CANCELLED"> | "PENDING" | "SKIPPED" | "RETRY_WAIT";
type Timing = {
  startedAt: string | null;
  finishedAt: string | null;
  failureReason: string | null;
};
export type TaskRun = Timing & {
  id: string;
  status: TaskStatus;
  attemptCount: number;
  businessAttempt: number;
  nextAttemptAt: string | null;
  timeoutMs: number;
  undoOf: string | null;
};
export type Run = Timing & {
  executionId: string;
  workflowId: string;
  version: number;
  status: Status;
  createdAt: string;
};
export type Summary = Run & { workflowName: string };
export type Snapshot = Run & { tasks: TaskRun[] };
export type Audit = {
  eventId: string;
  eventType: string;
  taskId: string | null;
  occurredAt: string;
  data: { failureReason: string | null; businessAttempt?: number };
};
export type Attempt = {
  claimNumber: number;
  businessAttempt: number;
  claimInAttempt: number;
  claimedAt: string;
  finishedAt: string | null;
  outcome: string;
  failureReason: string | null;
  nextAttemptAt: string | null;
};
export type Policy = {
  maxAttempts: number;
  initialDelayMs: number;
  multiplier: number;
  maxDelayMs: number;
  jitter: number;
};
export type Page<T> = { rows: T[]; next: string | null };
export type Filters = {
  workflowId?: string;
  version?: string;
  status?: string;
};
export class Problem extends Error {
  constructor(
    public status: number,
    message: string,
  ) {
    super(message);
  }
}
async function request(path: string, options?: RequestInit) {
  const token = await accessToken();
  const headers = new Headers(options?.headers);
  headers.set("Authorization", "Bearer " + token);
  let response: Response;
  try {
    response = await fetch("/api/v1" + path, {
      signal: AbortSignal.timeout(15000),
      ...options,
      headers,
      redirect: "error",
      credentials: "omit",
    });
  } catch {
    throw new Problem(
      0,
      "API unreachable. Check Spring Boot and refresh before repeating a write.",
    );
  }
  if (!response.ok) {
    rejected(response.status, token);
    const body = await response.json().catch(() => null);
    throw new Problem(
      response.status,
      body?.detail ||
        body?.title ||
        "API request failed (" + response.status + "). Check the local server.",
    );
  }
  return response;
}
async function post<T>(
  path: string,
  body?: unknown,
  headers: Record<string, string> = {},
): Promise<T> {
  return (
    await request(path, {
      method: "POST",
      ...(body === undefined
        ? { headers }
        : {
            headers: { ...headers, "Content-Type": "application/json" },
            body: JSON.stringify(body),
          }),
    })
  ).json();
}
async function page<T>(
  path: string,
  cursor = "",
  filters: Record<string, string | undefined> = {},
  limit = 10,
): Promise<Page<T>> {
  const params = new URLSearchParams({ limit: String(limit) });
  for (const [key, value] of Object.entries({ ...filters, cursor }))
    if (value) params.set(key, value);
  const res = await request(path + "?" + params);
  return { rows: await res.json(), next: res.headers.get("X-Next-Cursor") };
}
export const versions = (id: string) =>
  "/workflows/" + encodeURIComponent(id) + "/versions";
export const versionPath = (id: string, v: number) => versions(id) + "/" + v;
export const runPath = (id: string) => "/executions/" + encodeURIComponent(id);
export const api = {
  workflows: async (): Promise<Workflow[]> =>
    (await request("/workflows")).json(),
  workflow: async (id: string, v: number): Promise<Workflow> =>
    (await request(versionPath(id, v))).json(),
  history: (id: string, cursor: string) => page<Version>(versions(id), cursor),
  save: ({ id, name, tasks }: Draft, base?: number) =>
    base === undefined
      ? post<Workflow>("/workflows", { id, name, tasks })
      : post<Workflow>(versions(id), {
          name,
          tasks,
          expectedBaseVersion: base,
        }),
  // Repeating a start with the same key returns the first run.
  start: (
    id: string,
    v: number,
    policy: Policy | undefined,
    input: unknown,
    key: string,
  ) =>
    post<{ executionId: string }>(
      versionPath(id, v) + "/executions",
      policy || input !== undefined
        ? { retryPolicy: policy, input }
        : undefined,
      { "Idempotency-Key": key },
    ),
  runs: (filters: Filters, cursor: string, limit?: number) =>
    page<Summary>("/executions", cursor, filters, limit),
  snapshot: async (id: string): Promise<Snapshot> =>
    (await request(runPath(id))).json(),
  cancel: (id: string) => post<Snapshot>(runPath(id) + "/cancel"),
  retry: (id: string) => post<Snapshot>(runPath(id) + "/retry"),
  input: async (id: string): Promise<{ value: unknown }> =>
    (await request(runPath(id) + "/input")).json(),
  output: async (id: string, taskId: string): Promise<{ value: unknown }> =>
    (
      await request(
        runPath(id) + "/output?" + new URLSearchParams({ taskId }),
      )
    ).json(),
  events: (id: string, cursor: string) =>
    page<Audit>(runPath(id) + "/events", cursor),
  attempts: (id: string, taskId: string, cursor: string) =>
    page<Attempt>(runPath(id) + "/attempts", cursor, { taskId }),
};
export const active = (run: Run) =>
  run.status === "QUEUED" || run.status === "RUNNING";
