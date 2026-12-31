import { useState, type ReactNode } from "react";
import { useQuery, type UseQueryResult } from "@tanstack/react-query";
import {
  ArrowLeft,
  ArrowRight,
  Inbox,
  LoaderCircle,
  TriangleAlert,
} from "lucide-react";
import { api } from "./api";
export const useWorkflows = () =>
  useQuery({ queryKey: ["workflows"], queryFn: api.workflows });
export const useVersion = (id: string, v: number) =>
  useQuery({
    queryKey: ["version", id, v],
    queryFn: () => api.workflow(id, v),
    staleTime: Infinity,
  });
export const date = (iso: string) =>
  new Date(iso).toLocaleString(undefined, {
    month: "short",
    day: "numeric",
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
    hour12: false,
  });
export const human = (s: string) => s.toLowerCase().replaceAll("_", " ");
export function Badge({ value }: { value: string }) {
  return <span className={"badge " + value}>{human(value)}</span>;
}
export function Title({
  title,
  subtitle,
  children,
}: {
  title: ReactNode;
  subtitle: ReactNode;
  children?: ReactNode;
}) {
  return (
    <div className="spread mb-6">
      <div className="min-w-0">
        <h1>{title}</h1>
        <div className="muted">{subtitle}</div>
      </div>
      <div className="row">{children}</div>
    </div>
  );
}
export function Failure({
  error,
  retry,
}: {
  error: Error;
  retry?: () => void;
}) {
  return (
    <div className="notice" role="alert">
      <TriangleAlert size={17} />
      {error.message}
      {retry && <button onClick={retry}>Try again</button>}
    </div>
  );
}
export function Data<T>({
  query,
  children,
}: {
  query: UseQueryResult<T>;
  children: (data: T) => ReactNode;
}) {
  if (query.isPending)
    return (
      <div className="empty" role="status">
        <LoaderCircle className="animate-spin" />
        Loading…
      </div>
    );
  return (
    <>
      {query.error && (
        <Failure error={query.error} retry={() => query.refetch()} />
      )}
      {query.data !== undefined && children(query.data)}
    </>
  );
}
export function Empty({ children }: { children: ReactNode }) {
  return (
    <div className="empty">
      <Inbox />
      {children}
    </div>
  );
}
export function usePager() {
  const [stack, set] = useState([""]);
  return {
    cursor: stack[stack.length - 1],
    reset: () => set([""]),
    controls: (next: string | null) =>
      stack.length > 1 || next ? (
        <div className="row justify-end mt-4">
          <button
            disabled={stack.length === 1}
            onClick={() => set(stack.slice(0, -1))}
          >
            <ArrowLeft />
            Previous
          </button>
          Page {stack.length}
          <button
            disabled={!next}
            onClick={() => next && set([...stack, next])}
          >
            Next
            <ArrowRight />
          </button>
        </div>
      ) : null,
  };
}
