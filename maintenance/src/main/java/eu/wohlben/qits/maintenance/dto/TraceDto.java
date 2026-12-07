package eu.wohlben.qits.maintenance.dto;

import java.util.List;

/**
 * One UI interaction of the consumer and every call it starts (qits-3316).
 *
 * @param interaction the {@code qits-trigger.interaction} slug
 * @param routes the distinct {@code qits-trigger.route} values its pact interactions name, sorted
 * @param calls the calls it makes, ordered by provider, then operationId
 */
public record TraceDto(String interaction, List<String> routes, List<CallDto> calls) {}
