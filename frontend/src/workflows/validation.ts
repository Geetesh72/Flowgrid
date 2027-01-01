import type { Draft, Task } from "../shared/api";

const MAX_TIMEOUT_MS = 86_400_000;
export const methods = ["GET", "POST", "PUT", "PATCH", "DELETE"];

// Checked when saving, not while typing. The API applies the full rules.
function httpError(tasks: Task[]) {
  for (const { id, http } of tasks) {
    if (!http) continue;
    if (!methods.includes(http.method))
      return "Choose a method for " + id + ".";
    if (!/^https?:\/\/[^/]/i.test(http.url ?? ""))
      return "Enter a full http or https URL for " + id + ".";
    if (http.body != null && ["GET", "DELETE"].includes(http.method))
      return http.method + " cannot have a body. Edit " + id + ".";
  }
}

export function depths(tasks: Task[]) {
  const levels = new Map<string, number>();
  const remaining = new Map<string, number>();
  const children = new Map<string, string[]>();
  for (const { id, dependsOn } of tasks) {
    remaining.set(id, dependsOn.length);
    for (const parent of dependsOn) {
      if (!children.has(parent)) children.set(parent, []);
      children.get(parent)!.push(id);
    }
  }
  const queue = tasks.filter((t) => !t.dependsOn.length).map((t) => t.id);
  for (const id of queue) {
    const depth = levels.get(id) ?? 0;
    levels.set(id, depth);
    for (const child of children.get(id) ?? []) {
      remaining.set(child, remaining.get(child)! - 1);
      if (!remaining.get(child)) {
        queue.push(child);
        levels.set(child, depth + 1);
      }
    }
  }
  return levels;
}
export function graphError(tasks: Task[]) {
  if (!tasks.length) return "Add at least one task.";
  const ids = new Set(tasks.map((task) => task.id));
  if (ids.size !== tasks.length) return "Task IDs must be unique.";
  for (const { id, dependsOn, timeoutMs } of tasks) {
    if (!id.trim()) return "Enter a task ID.";
    if (
      timeoutMs !== undefined &&
      (!Number.isInteger(timeoutMs) ||
        timeoutMs < 1 ||
        timeoutMs > MAX_TIMEOUT_MS)
    )
      return (
        "Timeout for " + id + " must be 1 to " + MAX_TIMEOUT_MS + " whole ms."
      );
    if (dependsOn.includes(id)) return "A task cannot depend on itself.";
    if (dependsOn.some((d) => !ids.has(d)))
      return "Unknown dependency for " + id + ".";
    if (new Set(dependsOn).size !== dependsOn.length)
      return "Duplicate dependency for " + id + ".";
  }
  if (depths(tasks).size !== tasks.length)
    return "Cycle detected. Remove a dependency to continue.";
}
export function validate(draft: Draft) {
  if (!/^[A-Za-z0-9_-][A-Za-z0-9._-]*$/.test(draft.id))
    return "Use letters, digits, underscores, dots or hyphens for the workflow ID. Do not start with a dot.";
  if (!draft.name.trim()) return "Enter a workflow name.";
  return graphError(draft.tasks) ?? httpError(draft.tasks);
}
export function parseTasks(json: string): Task[] {
  const tasks: unknown = JSON.parse(json);
  if (
    !Array.isArray(tasks) ||
    !tasks.every(
      (t) =>
        t &&
        typeof t.id === "string" &&
        Array.isArray(t.dependsOn) &&
        t.dependsOn.every((d: unknown) => typeof d === "string") &&
        (t.http === undefined ||
          (t.http !== null && typeof t.http === "object")) &&
        (t.inputs === undefined ||
          (t.inputs !== null && typeof t.inputs === "object")) &&
        (t.undo === undefined ||
          (t.undo !== null && typeof t.undo === "object")) &&
        (t.when === undefined || typeof t.when === "string") &&
        (t.timeoutMs === undefined || typeof t.timeoutMs === "number") &&
        Object.keys(t).every((key) =>
          [
            "id",
            "dependsOn",
            "timeoutMs",
            "http",
            "inputs",
            "when",
            "undo",
          ].includes(key),
        ),
    )
  )
    throw new Error(
      "Expected an array of tasks with only id, dependsOn and optional timeoutMs, http, inputs, when and undo fields.",
    );
  const error = graphError(tasks) ?? httpError(tasks);
  if (error) throw new Error(error);
  return tasks;
}
export function removeTask(tasks: Task[], id: string) {
  return tasks
    .filter((t) => t.id !== id)
    .map((t) => ({ ...t, dependsOn: t.dependsOn.filter((d) => d !== id) }));
}
