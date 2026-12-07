package eu.wohlben.qits.maintenance.dto;

import java.util.List;

/**
 * One call in a userflow trace (qits-3316): a consumer calling one provider operation, in every
 * state its pact verifies that operation in, with what the provider publishes and calls in turn.
 *
 * @param consumer the repository making the call
 * @param provider the repository called
 * @param operationId the provider operation, as the pact's {@code qits-call} names it; null for a
 *     pact interaction that does not say
 * @param method the HTTP method, upper case
 * @param path the concrete path of the pact interaction (the first, in path order, when the states
 *     ask different ones)
 * @param states the provider states the operation is verified in, sorted
 * @param pactVersion the consumer's deployed pact version the call is read from
 * @param via the library repository the call goes through ({@code qits-via}), null for a direct
 *     call
 * @param eventsRecorded whether the provider's newest golden masters record what each operation
 *     publishes ({@code publishesRecorded}); false means "not recorded", never "publishes nothing"
 * @param publishes the events the operation publishes in those states, by event name; empty when
 *     not recorded
 * @param calls what the provider calls in turn: its own pacts' interactions triggered by this
 *     operation ({@code qits-trigger} kind {@code operation})
 * @param unresolved why this node is incomplete — a jar or index that could not be read, a state
 *     the golden masters do not record, or {@code depth} past the depth cap — null when it is not
 * @param cycle true when the call is already on the path from the root: emitted once more and not
 *     expanded
 */
public record CallDto(
    String consumer,
    String provider,
    String operationId,
    String method,
    String path,
    List<String> states,
    String pactVersion,
    String via,
    boolean eventsRecorded,
    List<PublishedEventDto> publishes,
    List<CallDto> calls,
    String unresolved,
    boolean cycle) {}
