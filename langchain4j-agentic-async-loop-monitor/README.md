# AgentMonitor loses track of an async agent invoked twice concurrently in one scope

Reproducer for [langchain4j/langchain4j#7615](https://github.com/langchain4j/langchain4j/issues/7615) (unique `invocationId` and `parentInvocationId` on `AgentRequest`, `AgentResponse` and `AgentInvocationError`), against `langchain4j-agentic` `1.25.0-beta35` (also fails on `main`).

It shows that the same agent can run twice concurrently in one scope without a parallel mapper, so the fix of [#7586](https://github.com/langchain4j/langchain4j/issues/7586) doesn't cover it.

## Scenario

A `@LoopAgent` (2 iterations) runs a sequence `plan -> notify`, where `notify` is an **async** agent and nothing in
the loop reads its output. Each iteration submits `notify`, so two invocations of the **same agent** (same
`agentId`, `notify$1$0`) are in flight at the same time in **one scope**. No parallel mapper is involved.

`AgentMonitor` / `MonitoredExecution` keys ongoing invocations by `agentId`, so the second submission replaces the
first one. When the two `notify` invocations complete, the first `afterAgentInvocation` consumes the only entry, and
the second fails:

```
ERROR: afterAgentInvocation listener for agent notify failed: No ongoing invocation found for agent ID: notify$1$0
java.lang.IllegalStateException: No ongoing invocation found for agent ID: notify$1$0
```

`ListenerNotifierUtil` only logs that exception, so the run itself succeeds, but the monitor (and the HTML report)
is left with a wrong tree. The same pairing problem hits any `AgentListener` that correlates `before`/`after` by
`(memoryId, agentId)`, e.g. one that opens and closes tracing spans.

## Run

```
cd langchain4j-agentic-async-loop-monitor
mvn test
```

Expected: each loop iteration shows its own `notify` invocation with its own output
(`notified release-1`, `notified release-2`).
Actual: `IllegalStateException: No ongoing invocation found for agent ID: notify$1$0` from the monitor.
