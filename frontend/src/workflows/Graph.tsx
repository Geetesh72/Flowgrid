import {
  Background,
  Controls,
  MarkerType,
  Position,
  ReactFlow,
  type Node,
} from "@xyflow/react";
import "@xyflow/react/dist/style.css";
import { Boxes } from "lucide-react";
import type { Task, TaskRun } from "../shared/api";
import { Badge } from "../shared/ui";
import { depths } from "./validation";

export default function Graph({
  tasks,
  selected,
  onSelect,
  onConnect,
  runs,
}: {
  tasks: Task[];
  selected?: string;
  onSelect?: (id: string) => void;
  onConnect?: (from: string, to: string) => void;
  runs?: TaskRun[];
}) {
  const levels = depths(tasks);
  const indexes = new Map(tasks.map((t, i) => [t.id, String(i)]));
  const state = new Map(runs?.map((t) => [t.id, t.status]));
  const undone = new Map(runs?.map((t) => [t.undoOf, t.status]));
  const widths = new Map<number, number>();
  const rows = tasks.map(({ id }) => {
    const level = levels.get(id) ?? 0;
    const row = widths.get(level) ?? 0;
    widths.set(level, row + 1);
    return { level, row };
  });
  const nodes: Node[] = tasks.map(({ id, when }, i) => {
    const { level, row } = rows[i],
      status = state.get(id),
      undo = undone.get(id);
    return {
      id: String(i),
      position: {
        x: level * 244,
        y: (row - (widths.get(level)! - 1) / 2) * 112,
      },
      sourcePosition: Position.Right,
      targetPosition: Position.Left,
      className: selected === id ? "picked" : "",
      data: {
        label: (
          <div title={when ? id + "\nRuns only if " + when : id}>
            <div className="flex items-center gap-2">
              <Boxes size={15} />
              <code className="truncate">{id}</code>
            </div>
            {when && <div className="hint truncate">if {when}</div>}
            {status && <Badge value={status} />}
            {undo && (
              <div className="hint">
                undo <Badge value={undo} />
              </div>
            )}
          </div>
        ),
      },
    };
  });
  const edges = tasks.flatMap(({ dependsOn }, i) =>
    dependsOn.map((parent) => ({
      id: indexes.get(parent) + "-" + i,
      source: indexes.get(parent)!,
      target: String(i),
      markerEnd: { type: MarkerType.ArrowClosed },
      animated: state.get(parent) === "RUNNING",
    })),
  );
  return (
    <div className="canvas">
      <ReactFlow
        key={JSON.stringify(tasks)}
        nodes={nodes}
        edges={edges}
        nodesDraggable={false}
        nodesConnectable={!!onConnect}
        onConnect={({ source, target }) =>
          onConnect?.(tasks[Number(source)].id, tasks[Number(target)].id)
        }
        onNodeClick={(_, node) => onSelect?.(tasks[Number(node.id)].id)}
        fitView
        fitViewOptions={{ maxZoom: 1.15, padding: 0.17 }}
        minZoom={0.08}
        deleteKeyCode={null}
      >
        <Background gap={19} />
        <Controls showInteractive={false} />
      </ReactFlow>
    </div>
  );
}
