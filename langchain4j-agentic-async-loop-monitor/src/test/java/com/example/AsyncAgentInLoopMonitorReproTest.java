package com.example;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.observability.AgentInvocation;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.agentic.observability.AgentRequest;
import dev.langchain4j.agentic.observability.HtmlReportGenerator;
import dev.langchain4j.agentic.observability.AgentResponse;
import dev.langchain4j.service.V;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Reproducer: an async agent inside a loop. Each iteration submits the same agent (same agentId), and nothing in
 * the loop reads its output, so both invocations are in flight at the same time in one scope. No parallel mapper.
 */
class AsyncAgentInLoopMonitorReproTest {

    static final CountDownLatch BOTH_SUBMITTED = new CountDownLatch(2);

    public static class Plan {
        private final AtomicInteger iteration = new AtomicInteger();

        @Agent(outputKey = "plan")
        public String plan(@V("input") String input) {
            return input + "-" + iteration.incrementAndGet();
        }
    }

    public static class Notify {
        @Agent(async = true, outputKey = "notified")
        public String notify(@V("plan") String plan) throws InterruptedException {
            BOTH_SUBMITTED.countDown();
            BOTH_SUBMITTED.await(5, SECONDS); // both invocations of this agent are running at once
            return "notified " + plan;
        }
    }

    /** Collects what the listener reports, so the failure is visible even if it is only logged. */
    static class Recorder extends AgentMonitor {
        final List<Throwable> listenerFailures = new CopyOnWriteArrayList<>();

        @Override
        public void beforeAgentInvocation(AgentRequest request) {
            try {
                super.beforeAgentInvocation(request);
            } catch (RuntimeException e) {
                listenerFailures.add(e);
                throw e;
            }
        }

        @Override
        public void afterAgentInvocation(AgentResponse response) {
            try {
                super.afterAgentInvocation(response);
            } catch (RuntimeException e) {
                listenerFailures.add(e);
                throw e;
            }
        }
    }

    @Test
    void each_iteration_shows_its_own_notify_invocation() {
        Recorder monitor = new Recorder();
        UntypedAgent step = AgenticServices.sequenceBuilder()
                .name("step")
                .subAgents(new Plan(), new Notify())
                .build();
        UntypedAgent root = AgenticServices.loopBuilder()
                .name("root")
                .subAgents(step)
                .maxIterations(2)
                .listener(monitor)
                .build();

        root.invoke(Map.of("input", "release"));

        await().atMost(10, SECONDS).until(() -> !monitor.successfulExecutions().isEmpty()
                || !monitor.failedExecutions().isEmpty()
                || !monitor.listenerFailures.isEmpty());
        // let the root finish too, so the report shows the whole run
        await().atMost(10, SECONDS).until(() -> !monitor.successfulExecutions().isEmpty()
                || !monitor.failedExecutions().isEmpty());

        Path report = Path.of("target", "agent-monitor-report.html").toAbsolutePath();
        HtmlReportGenerator.generateReport(monitor, report);
        System.out.println("Agent monitor report: " + report);

        assertThat(monitor.listenerFailures).isEmpty();
        assertThat(monitor.successfulExecutions()).hasSize(1);
        List<AgentInvocation> steps =
                monitor.successfulExecutions().get(0).topLevelInvocations().nestedInvocations();
        assertThat(steps).hasSize(2);
        // expected: iteration 1 -> [plan, notify("notified release-1")], iteration 2 -> [plan, notify("notified release-2")]
        assertThat(steps.get(0).nestedInvocations())
                .extracting(i -> i.agent().name())
                .containsExactly("plan", "notify");
        assertThat(steps.get(1).nestedInvocations())
                .extracting(i -> i.agent().name())
                .containsExactly("plan", "notify");
        assertThat(steps.get(0).nestedInvocations().get(1).output()).isEqualTo("notified release-1");
        assertThat(steps.get(1).nestedInvocations().get(1).output()).isEqualTo("notified release-2");
    }
}
