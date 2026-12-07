package eu.wohlben.qits.maintenance.dto;

import java.util.List;

/**
 * <b>Where a consumer's UI interactions reach on the estate</b> (qits-3316): for every {@code ui}
 * interaction of the consumer's deployed pacts, the calls it makes, what each call publishes, who
 * reacts and what the providers call in turn — read off the deployed pact jars and the providers'
 * golden masters. The join rules are in the README, "The userflow trace".
 *
 * <p>An object around the list, never a bare array: see AGENTS.md "Give a consumer an object".
 *
 * @param consumer the consumer repository asked about, trimmed
 * @param traces one per UI interaction, ordered by its slug; empty for a consumer that declares no
 *     pact
 * @param unresolved every pact jar the trace needed and could not read, one sentence each, sorted;
 *     a trace is partial where one of these would have joined in
 */
public record UserflowTracesDto(String consumer, List<TraceDto> traces, List<String> unresolved) {}
