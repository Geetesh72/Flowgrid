import { afterEach, expect, it, vi } from "vitest";
import {
  cleanup,
  render,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import type { ReactNode } from "react";
import { api, Problem, type Snapshot, type Workflow } from "./shared/api";
import Editor from "./workflows/Editor";
import { Executions } from "./executions/Executions";
import Detail from "./executions/Detail";
import {
  graphError,
  removeTask,
  parseTasks,
  depths,
} from "./workflows/validation";
import { VersionView, Workflows } from "./workflows/Workflows";

vi.mock("./auth/session", () => ({
  accessToken: async () => "test",
  rejected: vi.fn(),
  useSession: () => ({ roles: ["ADMIN"] }),
  may: () => true,
}));
vi.mock("./workflows/Graph", () => ({ default: () => null }));
const task = { id: "source", dependsOn: [] };
const workflow: Workflow = {
  id: "orders",
  name: "Orders",
  version: 2,
  tasks: [task],
  createdAt: "2026-12-20T09:30:00Z",
};
const snapshot: Snapshot = {
  executionId: "run",
  workflowId: "orders",
  version: 2,
  createdAt: workflow.createdAt,
  status: "RUNNING",
  startedAt: workflow.createdAt,
  finishedAt: null,
  failureReason: null,
  tasks: [
    {
      id: "source",
      startedAt: workflow.createdAt,
      finishedAt: null,
      failureReason: null,
      status: "RUNNING",
      attemptCount: 1,
      businessAttempt: 1,
      nextAttemptAt: null,
      timeoutMs: 30000,
      undoOf: null,
    },
  ],
};
function mount(ui: ReactNode, path = "/") {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false, gcTime: 0 } },
  });
  render(
    <QueryClientProvider client={client}>
      <MemoryRouter initialEntries={[path]}>{ui}</MemoryRouter>
    </QueryClientProvider>,
  );
  return userEvent.setup();
}
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});
it("validates dependency order and drops edges on removal", () => {
  const tasks = [
    { id: "join", dependsOn: ["left", "right"] },
    { id: "left", dependsOn: ["source"] },
    { id: "right", dependsOn: ["source"] },
    task,
  ];
  expect(depths(tasks).get("join")).toBe(2);
  expect(removeTask(tasks, "source").map((t) => t.dependsOn)).toEqual([
    ["left", "right"],
    [],
    [],
  ]);
  expect(graphError([task, task])).toMatch(/unique/);
  expect(graphError([{ ...task, dependsOn: ["source"] }])).toMatch(/itself/);
  expect(graphError([{ ...task, dependsOn: ["missing"] }])).toMatch(/Unknown/);
  expect(
    graphError([task, { id: "end", dependsOn: ["source", "source"] }]),
  ).toMatch(/Duplicate/);
  expect(
    graphError([
      { id: "a", dependsOn: ["b"] },
      { id: "b", dependsOn: ["a"] },
    ]),
  ).toMatch(/Cycle/);
  expect(() => parseTasks('[{"id":"a","dependsOn":[],"retry":4}]')).toThrow();
  const limited = [{ id: "a", dependsOn: [], timeoutMs: 500 }];
  expect(parseTasks(JSON.stringify(limited))).toEqual(limited);
  for (const timeoutMs of [0, 1.5, 86_400_001])
    expect(graphError([{ ...task, timeoutMs }])).toMatch(/Timeout/);
  expect(() =>
    parseTasks('[{"id":"a","dependsOn":[],"timeoutMs":"500"}]'),
  ).toThrow();
  const call = (http: unknown) => JSON.stringify([{ ...task, http }]);
  const url = "https://example.com";
  const post = { method: "POST", url, body: { amount: 1 } };
  expect(parseTasks(call(post))[0].http).toEqual(post);
  for (const bad of [
    null,
    {},
    { ...post, method: "GET" },
    { method: "GET", url: "ftp://a" },
  ])
    expect(() => parseTasks(call(bad))).toThrow();
});
it("builds a registration with a dependency and checks empty workflows", async () => {
  const save = vi.spyOn(api, "save").mockResolvedValue(workflow);
  const user = mount(<Editor />);
  await user.type(screen.getByLabelText("Workflow ID"), "orders");
  await user.type(screen.getByLabelText("Workflow name"), "Orders");
  await user.click(screen.getByText("Register workflow"));
  expect(screen.getByRole("alert").textContent).toMatch(/at least one/);
  for (const id of ["source", "end"]) {
    await user.type(screen.getByLabelText("New task ID"), id);
    await user.click(screen.getByText("Add task"));
  }
  await user.click(screen.getByRole("checkbox", { name: "source" }));
  await user.type(screen.getByLabelText("Timeout (ms)"), "1500");
  await user.type(screen.getByLabelText("Run only if"), "true");
  await user.selectOptions(screen.getByLabelText("Action"), "POST");
  await user.click(screen.getByLabelText("Undo if the run fails later"));
  await user.click(screen.getByText("Register workflow"));
  expect(screen.getByRole("alert").textContent).toMatch(/full http/);
  await user.type(screen.getByLabelText("URL"), "https://example.com/pay");
  await user.click(screen.getByText("Register workflow"));
  await waitFor(() =>
    expect(save).toHaveBeenCalledWith(
      {
        id: "orders",
        name: "Orders",
        tasks: [
          task,
          {
            id: "end",
            dependsOn: ["source"],
            timeoutMs: 1500,
            when: "true",
            undo: {},
            http: { method: "POST", url: "https://example.com/pay" },
          },
        ],
      },
      undefined,
    ),
  );
});
it("retains edits and the original base after a conflict", async () => {
  const save = vi
    .spyOn(api, "save")
    .mockRejectedValue(new Problem(409, "Workflow version conflict"));
  const user = mount(<Editor base={workflow} />);
  await user.type(screen.getByLabelText("Workflow name"), " revised");
  await user.click(screen.getByText("Create version"));
  expect((await screen.findByRole("alert")).textContent).toContain("conflict");
  expect(screen.getByDisplayValue("Orders revised")).toBeTruthy();
  expect(screen.getByText(/Your edits/)).toBeTruthy();
  expect(save).toHaveBeenCalledTimes(1);
  expect(save.mock.calls[0][1]).toBe(2);
});
it("interprets ProblemDetail and preserves the original append contract", async () => {
  const fetcher = vi
    .fn()
    .mockResolvedValue(
      new Response(JSON.stringify({ detail: "Stale base" }), { status: 409 }),
    );
  vi.stubGlobal("fetch", fetcher);
  await expect(api.save(workflow, 2)).rejects.toMatchObject({
    status: 409,
    message: "Stale base",
  });
  expect(JSON.parse(fetcher.mock.calls[0][1].body)).toEqual({
    name: "Orders",
    tasks: [task],
    expectedBaseVersion: 2,
  });
});
it("shows pending and failed list states with recovery", async () => {
  let reject!: (e: Error) => void;
  vi.spyOn(api, "workflows")
    .mockImplementationOnce(
      () =>
        new Promise((_, r) => {
          reject = r;
        }),
    )
    .mockResolvedValue([]);
  const user = mount(<Workflows />);
  expect(screen.getByRole("status").textContent).toContain("Loading");
  reject(new Error("Offline"));
  await user.click(await screen.findByText("Try again"));
  expect(await screen.findByText(/Register your first/)).toBeTruthy();
});
it("reads the continuation header and encodes filter values", async () => {
  const fetcher = vi
    .fn()
    .mockResolvedValue(
      new Response("[]", { headers: { "X-Next-Cursor": "next" } }),
    );
  vi.stubGlobal("fetch", fetcher);
  expect(await api.attempts("id", "a & b", "2")).toEqual({
    rows: [],
    next: "next",
  });
  expect(fetcher.mock.calls[0][0]).toContain("taskId=a+%26+b&cursor=2");
});
it("pages through executions and resets the cursor on filter change", async () => {
  vi.spyOn(api, "workflows").mockResolvedValue([workflow]);
  const runs = vi
    .spyOn(api, "runs")
    .mockResolvedValue({ rows: [], next: "next" });
  const user = mount(<Executions />);
  await user.click(await screen.findByText("Next"));
  await screen.findByText("Page 2");
  expect(runs.mock.calls.at(-1)?.[1]).toEqual("next");
  await user.selectOptions(
    screen.getByRole("combobox", { name: "Status" }),
    "FAILED",
  );
  await user.click(screen.getByText("Apply filters"));
  await screen.findByText("Page 1");
  expect(runs.mock.calls.at(-1)?.slice(0, 2)).toEqual([
    { workflowId: "", version: "", status: "FAILED" },
    "",
  ]);
});
it("polls active snapshots and stops on success even with empty audit history", async () => {
  const get = vi
    .spyOn(api, "snapshot")
    .mockResolvedValueOnce(snapshot)
    .mockResolvedValue({
      ...snapshot,
      status: "SUCCEEDED",
      tasks: [{ ...snapshot.tasks[0], status: "SUCCEEDED" }],
    });
  vi.spyOn(api, "workflow").mockResolvedValue(workflow);
  vi.spyOn(api, "attempts").mockResolvedValue({ rows: [], next: null });
  vi.spyOn(api, "events").mockResolvedValue({ rows: [], next: null });
  mount(
    <Routes>
      <Route path="/executions/:executionId" element={<Detail />} />
    </Routes>,
    "/executions/run",
  );
  const title = await screen.findByRole("heading", { level: 1 });
  expect(within(title).getByText("running")).toBeTruthy();
  await within(title).findByText("succeeded", {}, { timeout: 2500 });
  expect(await screen.findByText("Waiting for audit events.")).toBeTruthy();
  await new Promise((r) => setTimeout(r, 900));
  expect(get).toHaveBeenCalledTimes(2);
});
it("cancels an active run after confirmation", async () => {
  vi.spyOn(api, "snapshot").mockResolvedValue(snapshot);
  vi.spyOn(api, "workflow").mockResolvedValue(workflow);
  vi.spyOn(api, "attempts").mockResolvedValue({ rows: [], next: null });
  vi.spyOn(api, "events").mockResolvedValue({ rows: [], next: null });
  vi.spyOn(api, "input").mockResolvedValue({ value: null });
  const cancel = vi.spyOn(api, "cancel").mockResolvedValue({
    ...snapshot,
    status: "CANCELLED",
    failureReason: "Cancelled",
  });
  const ask = vi.fn().mockReturnValueOnce(false).mockReturnValue(true);
  vi.stubGlobal("confirm", ask);
  const user = mount(
    <Routes>
      <Route path="/executions/:executionId" element={<Detail />} />
    </Routes>,
    "/executions/run",
  );
  await user.click(await screen.findByText("Cancel run"));
  expect(cancel).not.toHaveBeenCalled();
  await user.click(screen.getByText("Cancel run"));
  expect(await screen.findByText("cancelled")).toBeTruthy();
  expect(cancel).toHaveBeenCalledWith("run");
  expect(screen.queryByText("Cancel run")).toBeNull();
});
it("offers a retry only when something can still be retried", async () => {
  const failed = { ...snapshot.tasks[0], status: "FAILED" as const };
  const undo = { ...failed, id: "undo:source", undoOf: "source" };
  const run: Snapshot = { ...snapshot, status: "FAILED", tasks: [failed] };
  const get = vi.spyOn(api, "snapshot").mockResolvedValue(run);
  vi.spyOn(api, "workflow").mockResolvedValue(workflow);
  vi.spyOn(api, "attempts").mockResolvedValue({ rows: [], next: null });
  vi.spyOn(api, "events").mockResolvedValue({ rows: [], next: null });
  vi.spyOn(api, "input").mockResolvedValue({ value: null });
  vi.stubGlobal("confirm", () => true);
  const retry = vi
    .spyOn(api, "retry")
    .mockRejectedValueOnce(new Problem(503, "Execution capacity exhausted."))
    .mockResolvedValue({ ...run, status: "SUCCEEDED" });
  const show = () =>
    mount(
      <Routes>
        <Route path="/executions/:executionId" element={<Detail />} />
      </Routes>,
      "/executions/run",
    );
  const user = show();
  await user.click(await screen.findByText("Retry failed tasks"));
  await screen.findByText("Execution capacity exhausted.");
  await user.click(screen.getByText("Retry failed tasks"));
  await waitFor(() =>
    expect(screen.queryByText("Retry failed tasks")).toBeNull(),
  );
  expect(retry).toHaveBeenCalledTimes(2);
  cleanup();
  get.mockResolvedValue({ ...run, tasks: [failed, undo] });
  show();
  expect(await screen.findByText("Retry failed undo")).toBeTruthy();
  cleanup();
  get.mockResolvedValue({
    ...run,
    tasks: [failed, { ...undo, status: "SUCCEEDED" }],
  });
  show();
  await screen.findByText("Task progress");
  expect(screen.queryByText(/^Retry failed/)).toBeNull();
});
it("starts a run with input and shows the input and task output", async () => {
  vi.spyOn(api, "workflow").mockResolvedValue(workflow);
  vi.spyOn(api, "history").mockResolvedValue({ rows: [], next: null });
  vi.spyOn(api, "snapshot").mockResolvedValue({
    ...snapshot,
    status: "SUCCEEDED",
    tasks: [
      { ...snapshot.tasks[0], status: "SUCCEEDED" },
      { ...snapshot.tasks[0], id: "review", status: "SKIPPED" },
      { ...snapshot.tasks[0], id: "undo:source", undoOf: "source" },
    ],
  });
  vi.spyOn(api, "attempts").mockResolvedValue({ rows: [], next: null });
  vi.spyOn(api, "events").mockResolvedValue({ rows: [], next: null });
  vi.spyOn(api, "input").mockResolvedValue({ value: { orderId: "A-100" } });
  const output = vi
    .spyOn(api, "output")
    .mockResolvedValue({ value: { receiptId: "r-1" } });
  const start = vi
    .spyOn(api, "start")
    .mockRejectedValueOnce(new Problem(0, "API unreachable."))
    .mockRejectedValueOnce(new Problem(0, "API unreachable."))
    .mockResolvedValue({ executionId: "run" });
  const user = mount(
    <Routes>
      <Route path="/workflows/:id/versions/:version" element={<VersionView />} />
      <Route path="/executions/:executionId" element={<Detail />} />
    </Routes>,
    "/workflows/orders/versions/2",
  );
  await user.click(await screen.findByText("Run workflow"));
  const input = screen.getByLabelText("Run input (JSON, optional)");
  await user.click(input);
  await user.paste("{broken");
  await user.click(screen.getByText("Start execution"));
  expect(screen.getByRole("alert").textContent).toMatch(/not valid JSON/);
  expect(start).not.toHaveBeenCalled();
  await user.clear(input);
  await user.click(input);
  await user.paste('{"orderId":"A-99"}');
  await user.click(screen.getByText("Start execution"));
  await screen.findByText(/API unreachable/);
  await user.clear(input);
  await user.click(input);
  await user.paste('{"orderId":"A-100"}');
  await user.click(screen.getByText("Start execution"));
  await waitFor(() => expect(start).toHaveBeenCalledTimes(2));
  await user.click(await screen.findByText("Start execution"));
  expect(await screen.findByText(/"A-100"/)).toBeTruthy();
  expect(await screen.findByText(/"r-1"/)).toBeTruthy();
  expect(screen.getByText("1 of 2 succeeded, 1 skipped, 0 of 1 undone")).toBeTruthy();
  expect(start).toHaveBeenLastCalledWith(
    "orders",
    2,
    undefined,
    { orderId: "A-100" },
    expect.any(String),
  );
  // The repeat keeps its key. A different request gets a new one.
  const keys = start.mock.calls.map((call) => call[4]);
  expect(keys[2]).toBe(keys[1]);
  expect(keys[1]).not.toBe(keys[0]);
  expect(output).toHaveBeenCalledWith("run", "source");
});
