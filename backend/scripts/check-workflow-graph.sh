#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")/.."
build_dir="$(mktemp -d)"
trap 'rm -rf "$build_dir"' EXIT
compile() {
  if command -v javac >/dev/null 2>&1; then
    javac --release 21 "$@"
  else
    java -m jdk.compiler/com.sun.tools.javac.Main -source 21 -target 21 "$@"
  fi
}
compile -d "$build_dir" \
  src/main/java/com/flowgrid/definition/WorkflowTask.java \
  src/main/java/com/flowgrid/definition/WorkflowGraph.java \
  src/test/java/com/flowgrid/definition/WorkflowGraphChecks.java
java -cp "$build_dir" com.flowgrid.definition.WorkflowGraphChecks
