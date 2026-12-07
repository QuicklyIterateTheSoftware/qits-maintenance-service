package eu.wohlben.qits.maintenance.dto;

import java.util.List;

/**
 * One event a call publishes, and the calls that react to it (qits-3316).
 *
 * @param event the event name, the {@code QitsEvent} class name the golden masters record
 * @param reactions every deployed consumer pact interaction on the estate triggered by this event
 *     ({@code qits-trigger} kind {@code event}), as calls
 * @param cycle true when the event is already on the path from the root: emitted once more and its
 *     reactions not expanded
 */
public record PublishedEventDto(String event, List<CallDto> reactions, boolean cycle) {}
