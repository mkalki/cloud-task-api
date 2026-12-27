package com.mkalki.cloudtaskapi.workflow;

import com.mkalki.cloudtaskapi.job.exception.InvalidJobRequestException;
import com.mkalki.cloudtaskapi.workflow.DagValidator.Dag;
import com.mkalki.cloudtaskapi.workflow.DagValidator.Edge;
import com.mkalki.cloudtaskapi.workflow.exception.WorkflowCycleException;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.RepetitionInfo;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** The graph rules, plus property-style checks over random DAGs and random cycles (fixed seeds, so repeatable). */
class DagValidatorTest {

    private final DagValidator validator = new DagValidator();

    private static Edge edge(String from, String to) {
        return new Edge(from, to);
    }

    // ---------- accepted graphs ----------

    @Test
    void aDiamondIsAcceptedAndEveryJobComesAfterItsParents() {
        Dag dag = validator.validate(
                List.of("d", "c", "b", "a"),
                List.of(edge("a", "b"), edge("a", "c"), edge("b", "d"), edge("c", "d")));

        assertThat(dag.order()).hasSize(4);
        assertThat(dag.order().get(0)).isEqualTo("a");
        assertThat(dag.order().get(3)).isEqualTo("d");
        assertThat(dag.parents().get("a")).isEmpty();
        assertThat(dag.parents().get("d")).containsExactlyInAnyOrder("b", "c");
    }

    @Test
    void independentJobsNeedNoDependencies() {
        Dag dag = validator.validate(List.of("x", "y", "z"), List.of());

        assertThat(dag.order()).containsExactly("x", "y", "z");
        assertThat(dag.parents().values()).allMatch(List::isEmpty);
    }

    @Test
    void exactlyTheLimitsAreAccepted() {
        List<String> keys = IntStream.range(0, DagValidator.MAX_JOBS).mapToObj(i -> "j" + i).toList();
        List<Edge> edges = new ArrayList<>();
        // 500 forward edges between distinct pairs: from j(i) to j(i+1..i+5), never backwards.
        for (int i = 0; i < DagValidator.MAX_JOBS && edges.size() < DagValidator.MAX_EDGES; i++) {
            for (int step = 1; step <= 6 && i + step < DagValidator.MAX_JOBS
                    && edges.size() < DagValidator.MAX_EDGES; step++) {
                edges.add(edge("j" + i, "j" + (i + step)));
            }
        }
        assertThat(edges).hasSize(DagValidator.MAX_EDGES);

        assertThat(validator.validate(keys, edges).order()).hasSize(DagValidator.MAX_JOBS);
    }

    // ---------- rejected graphs ----------

    @Test
    void aCycleIsRejectedWithTheKeysOnItInRunOrder() {
        WorkflowCycleException e = catchThrowableOfType(WorkflowCycleException.class, () -> validator.validate(
                List.of("start", "a", "b", "c"),
                List.of(edge("start", "a"), edge("a", "b"), edge("b", "c"), edge("c", "a"))));

        assertThat(e.getCycle()).hasSize(4);
        assertThat(e.getCycle().get(0)).isEqualTo(e.getCycle().get(3));
        assertThat(new HashSet<>(e.getCycle())).containsExactlyInAnyOrder("a", "b", "c");
        assertIsCycleOf(e.getCycle(), List.of(edge("start", "a"), edge("a", "b"), edge("b", "c"), edge("c", "a")));
        assertThat(e.getMessage()).startsWith("Workflow has a cycle: ").contains(" -> ");
        assertThat(e.getMessage()).doesNotContain("start");
    }

    @Test
    void aTwoJobCycleIsRejected() {
        WorkflowCycleException e = catchThrowableOfType(WorkflowCycleException.class,
                () -> validator.validate(List.of("a", "b"), List.of(edge("a", "b"), edge("b", "a"))));

        assertThat(e.getCycle()).hasSize(3);
        assertThat(new HashSet<>(e.getCycle())).containsExactlyInAnyOrder("a", "b");
    }

    @Test
    void jobsDownstreamOfACycleAreNotReportedAsPartOfIt() {
        WorkflowCycleException e = catchThrowableOfType(WorkflowCycleException.class, () -> validator.validate(
                List.of("after", "a", "b"),
                List.of(edge("a", "b"), edge("b", "a"), edge("b", "after"))));

        assertThat(new HashSet<>(e.getCycle())).containsExactlyInAnyOrder("a", "b");
    }

    @Test
    void aSelfDependencyIsRejected() {
        assertThatThrownBy(() -> validator.validate(List.of("a"), List.of(edge("a", "a"))))
                .isInstanceOf(InvalidJobRequestException.class)
                .hasMessage("Job a cannot depend on itself");
    }

    @Test
    void anUnknownKeyIsRejectedAndNamed() {
        assertThatThrownBy(() -> validator.validate(List.of("a", "b"), List.of(edge("a", "ghost"))))
                .isInstanceOf(InvalidJobRequestException.class)
                .hasMessage("Dependency refers to an unknown job key: ghost");
        assertThatThrownBy(() -> validator.validate(List.of("a", "b"), List.of(edge("nobody", "b"))))
                .isInstanceOf(InvalidJobRequestException.class)
                .hasMessage("Dependency refers to an unknown job key: nobody");
    }

    @Test
    void anUnknownKeyWithStrangeCharactersIsNotEchoed() {
        assertThatThrownBy(() -> validator.validate(List.of("a"), List.of(edge("a", "<script>"))))
                .isInstanceOf(InvalidJobRequestException.class)
                .hasMessage("Dependency refers to an unknown job key");
    }

    @Test
    void duplicateKeysAndDuplicateEdgesAreRejected() {
        assertThatThrownBy(() -> validator.validate(List.of("a", "b", "a"), List.of()))
                .isInstanceOf(InvalidJobRequestException.class)
                .hasMessage("Duplicate job key: a");
        assertThatThrownBy(() -> validator.validate(List.of("a", "b"), List.of(edge("a", "b"), edge("a", "b"))))
                .isInstanceOf(InvalidJobRequestException.class)
                .hasMessage("Duplicate dependency: a -> b");
    }

    @Test
    void malformedKeysAndIncompleteEdgesAreRejected() {
        for (String bad : new String[]{null, "", " a", "-a", "a b", "x".repeat(65)}) {
            List<String> keys = new ArrayList<>();
            keys.add(bad);
            assertThatThrownBy(() -> validator.validate(keys, List.of()))
                    .as("key %s", bad)
                    .isInstanceOf(InvalidJobRequestException.class)
                    .hasMessage(DagValidator.KEY_RULE);
        }
        List<Edge> withNull = new ArrayList<>();
        withNull.add(null);
        assertThatThrownBy(() -> validator.validate(List.of("a"), withNull))
                .isInstanceOf(InvalidJobRequestException.class);
        assertThatThrownBy(() -> validator.validate(List.of("a", "b"), List.of(edge("a", null))))
                .isInstanceOf(InvalidJobRequestException.class)
                .hasMessage("Every dependency needs a from and a to key");
    }

    @Test
    void theLimitsAreEnforced() {
        assertThatThrownBy(() -> validator.validate(List.of(), List.of()))
                .isInstanceOf(InvalidJobRequestException.class)
                .hasMessage("A workflow needs at least one job");

        List<String> tooMany = IntStream.rangeClosed(0, DagValidator.MAX_JOBS).mapToObj(i -> "j" + i).toList();
        assertThatThrownBy(() -> validator.validate(tooMany, List.of()))
                .isInstanceOf(InvalidJobRequestException.class)
                .hasMessage("A workflow can have at most 100 jobs");

        List<Edge> tooManyEdges = IntStream.rangeClosed(0, DagValidator.MAX_EDGES)
                .mapToObj(i -> edge("a", "b")).toList();
        assertThatThrownBy(() -> validator.validate(List.of("a", "b"), tooManyEdges))
                .isInstanceOf(InvalidJobRequestException.class)
                .hasMessage("A workflow can have at most 500 dependencies");
    }

    // ---------- property-style ----------

    /**
     * A random DAG: random keys in random order, edges only from a lower to a higher index of a hidden ranking.
     * It must be accepted, and the returned order must put every job after all of its parents.
     */
    @RepeatedTest(200)
    void everyRandomDagIsAcceptedAndOrderedTopologically(RepetitionInfo repetition) {
        Random random = new Random(repetition.getCurrentRepetition());
        RandomGraph graph = randomDag(random);

        Dag dag = validator.validate(graph.keys(), graph.edges());

        assertThat(dag.order()).containsExactlyInAnyOrderElementsOf(graph.keys());
        Map<String, Integer> position = new HashMap<>();
        for (int i = 0; i < dag.order().size(); i++) {
            position.put(dag.order().get(i), i);
        }
        for (Edge e : graph.edges()) {
            assertThat(position.get(e.from())).as("%s before %s", e.from(), e.to()).isLessThan(position.get(e.to()));
        }
        for (String key : graph.keys()) {
            long parents = graph.edges().stream().filter(e -> e.to().equals(key)).count();
            assertThat(dag.parents().get(key)).hasSize((int) parents);
        }
    }

    /**
     * The same random DAG plus one back edge that closes a loop (from a job to one of its ancestors). It must be
     * rejected, and the reported keys must form a real cycle of the submitted edges.
     */
    @RepeatedTest(200)
    void everyRandomGraphWithACycleIsRejectedWithARealCycle(RepetitionInfo repetition) {
        Random random = new Random(10_000L + repetition.getCurrentRepetition());
        RandomGraph graph = randomDag(random);
        List<Edge> edges = new ArrayList<>(graph.edges());

        // Add a chain ranked[i] -> ranked[i+1] -> ... -> ranked[j], then close it with ranked[j] -> ranked[i].
        List<String> ranked = graph.ranked();
        int i = random.nextInt(ranked.size() - 1);
        int j = i + 1 + random.nextInt(ranked.size() - i - 1);
        for (int k = i; k < j; k++) {
            Edge forward = edge(ranked.get(k), ranked.get(k + 1));
            if (!edges.contains(forward)) {
                edges.add(forward);
            }
        }
        edges.add(edge(ranked.get(j), ranked.get(i)));
        Collections.shuffle(edges, random);

        WorkflowCycleException e = catchThrowableOfType(WorkflowCycleException.class,
                () -> validator.validate(graph.keys(), edges));

        assertThat(e).as("seed %d", repetition.getCurrentRepetition()).isNotNull();
        assertIsCycleOf(e.getCycle(), edges);
    }

    /** k0 -> k1 -> ... -> k0: closed, no repeated job inside, and every step is a submitted edge. */
    private static void assertIsCycleOf(List<String> cycle, List<Edge> edges) {
        assertThat(cycle.size()).isGreaterThanOrEqualTo(3);
        assertThat(cycle.get(0)).isEqualTo(cycle.get(cycle.size() - 1));
        List<String> open = cycle.subList(0, cycle.size() - 1);
        assertThat(new HashSet<>(open)).hasSize(open.size());
        Set<Edge> edgeSet = new HashSet<>(edges);
        for (int k = 0; k + 1 < cycle.size(); k++) {
            assertThat(edgeSet).as("edge %s -> %s", cycle.get(k), cycle.get(k + 1))
                    .contains(edge(cycle.get(k), cycle.get(k + 1)));
        }
    }

    /**
     * @param keys   the keys in the order they are submitted (shuffled)
     * @param ranked the hidden ranking: every edge goes from a lower to a higher rank
     */
    private record RandomGraph(List<String> keys, List<String> ranked, List<Edge> edges) {
    }

    private static RandomGraph randomDag(Random random) {
        int size = 2 + random.nextInt(29);
        List<String> ranked = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            ranked.add("k" + i + "_" + random.nextInt(1000));
        }
        List<Edge> edges = new ArrayList<>();
        double density = random.nextDouble() * 0.3;
        for (int from = 0; from < size; from++) {
            for (int to = from + 1; to < size; to++) {
                if (random.nextDouble() < density) {
                    edges.add(edge(ranked.get(from), ranked.get(to)));
                }
            }
        }
        List<String> keys = new ArrayList<>(ranked);
        Collections.shuffle(keys, random);
        Collections.shuffle(edges, random);
        return new RandomGraph(keys, List.copyOf(ranked), edges);
    }
}
