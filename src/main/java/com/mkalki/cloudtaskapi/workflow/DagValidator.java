package com.mkalki.cloudtaskapi.workflow;

import com.mkalki.cloudtaskapi.job.exception.InvalidJobRequestException;
import com.mkalki.cloudtaskapi.workflow.exception.WorkflowCycleException;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Checks that a workflow is a DAG and returns its jobs in a valid run order. Pure: no Spring, no database.
 *
 * <p>Rules: 1 to {@value #MAX_JOBS} jobs, at most {@value #MAX_EDGES} dependencies, unique well-formed keys, every
 * dependency names two known keys, no job depends on itself, no dependency twice, and no cycle.
 *
 * <p>The cycle check is Kahn's algorithm: repeatedly take a job that waits for nobody, and remove its outgoing
 * edges. If some jobs are never taken, each of them still waits for another untaken job, so following parents
 * from any of them must come back to a job already seen. That loop is reported.
 */
public class DagValidator {

    public static final int MAX_JOBS = 100;
    public static final int MAX_EDGES = 500;

    /** Letters, digits, '.', '_' and '-', starting with a letter or digit. Safe to repeat in an error message. */
    static final Pattern KEY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");

    static final String KEY_RULE =
            "Job keys must be 1 to 64 letters, digits, '.', '_' or '-', and start with a letter or digit";

    /** {@code to} runs only after {@code from} has succeeded. */
    public record Edge(String from, String to) {
    }

    /**
     * @param order   every key, each after all of its parents
     * @param parents for every key, the keys it waits for (empty for a root)
     */
    public record Dag(List<String> order, Map<String, List<String>> parents) {
    }

    public Dag validate(List<String> keys, List<Edge> edges) {
        if (keys.isEmpty()) {
            throw new InvalidJobRequestException("A workflow needs at least one job");
        }
        if (keys.size() > MAX_JOBS) {
            throw new InvalidJobRequestException("A workflow can have at most " + MAX_JOBS + " jobs");
        }
        if (edges.size() > MAX_EDGES) {
            throw new InvalidJobRequestException("A workflow can have at most " + MAX_EDGES + " dependencies");
        }

        Map<String, List<String>> parents = new LinkedHashMap<>();
        Map<String, List<String>> children = new HashMap<>();
        for (String key : keys) {
            if (key == null || !KEY.matcher(key).matches()) {
                throw new InvalidJobRequestException(KEY_RULE);
            }
            if (parents.containsKey(key)) {
                throw new InvalidJobRequestException("Duplicate job key: " + key);
            }
            parents.put(key, new ArrayList<>());
            children.put(key, new ArrayList<>());
        }

        Set<Edge> seen = new HashSet<>();
        for (Edge edge : edges) {
            if (edge == null || edge.from() == null || edge.to() == null) {
                throw new InvalidJobRequestException("Every dependency needs a from and a to key");
            }
            requireKnown(edge.from(), parents);
            requireKnown(edge.to(), parents);
            if (edge.from().equals(edge.to())) {
                throw new InvalidJobRequestException("Job " + edge.from() + " cannot depend on itself");
            }
            if (!seen.add(edge)) {
                throw new InvalidJobRequestException(
                        "Duplicate dependency: " + edge.from() + " -> " + edge.to());
            }
            parents.get(edge.to()).add(edge.from());
            children.get(edge.from()).add(edge.to());
        }

        Map<String, Integer> waitingFor = new HashMap<>();
        Deque<String> ready = new ArrayDeque<>();
        for (String key : keys) {
            waitingFor.put(key, parents.get(key).size());
            if (parents.get(key).isEmpty()) {
                ready.add(key);
            }
        }

        List<String> order = new ArrayList<>(keys.size());
        while (!ready.isEmpty()) {
            String key = ready.poll();
            order.add(key);
            for (String child : children.get(key)) {
                int left = waitingFor.merge(child, -1, Integer::sum);
                if (left == 0) {
                    ready.add(child);
                }
            }
        }

        if (order.size() < keys.size()) {
            throw new WorkflowCycleException(findCycle(keys, parents, waitingFor));
        }

        Map<String, List<String>> readOnlyParents = new LinkedHashMap<>();
        parents.forEach((key, list) -> readOnlyParents.put(key, List.copyOf(list)));
        return new Dag(List.copyOf(order), Collections.unmodifiableMap(readOnlyParents));
    }

    /** An unknown key is echoed only if it is well formed, so a message never carries arbitrary client text. */
    private static void requireKnown(String key, Map<String, List<String>> parents) {
        if (parents.containsKey(key)) {
            return;
        }
        if (KEY.matcher(key).matches()) {
            throw new InvalidJobRequestException("Dependency refers to an unknown job key: " + key);
        }
        throw new InvalidJobRequestException("Dependency refers to an unknown job key");
    }

    /**
     * The jobs Kahn's algorithm never took all still wait for at least one other untaken job. Walk from the first of
     * them to one of its untaken parents, again and again, until a job repeats: the walk from that job on is a cycle.
     * The walk goes against the edges, so it is reversed and closed to read in run order: a -> b -> c -> a.
     */
    static List<String> findCycle(
            List<String> keys, Map<String, List<String>> parents, Map<String, Integer> waitingFor) {
        String current = keys.stream().filter(k -> waitingFor.get(k) > 0).findFirst().orElseThrow();

        List<String> path = new ArrayList<>();
        Map<String, Integer> positionInPath = new HashMap<>();
        while (!positionInPath.containsKey(current)) {
            positionInPath.put(current, path.size());
            path.add(current);
            current = parents.get(current).stream()
                    .filter(parent -> waitingFor.get(parent) > 0)
                    .findFirst()
                    .orElseThrow();
        }

        List<String> cycle = new ArrayList<>(path.subList(positionInPath.get(current), path.size()));
        Collections.reverse(cycle);
        cycle.add(cycle.get(0));
        return List.copyOf(cycle);
    }
}
