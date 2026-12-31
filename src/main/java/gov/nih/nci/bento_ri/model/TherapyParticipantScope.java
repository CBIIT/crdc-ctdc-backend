package gov.nih.nci.bento_ri.model;

import gov.nih.nci.bento.model.search.MultipleRequests;
import gov.nih.nci.bento.model.search.filter.FilterParam;
import gov.nih.nci.bento.model.search.query.QueryFactory;
import gov.nih.nci.bento.service.ESService;
import graphql.GraphQLContext;
import graphql.schema.DataFetchingEnvironment;
import graphql.schema.DataFetchingEnvironmentImpl;
import org.opensearch.action.search.SearchRequest;
import org.opensearch.search.aggregations.bucket.composite.CompositeAggregation;
import org.opensearch.search.aggregations.bucket.composite.CompositeAggregationBuilder;
import org.opensearch.search.aggregations.bucket.composite.TermsValuesSourceBuilder;
import org.opensearch.search.builder.SearchSourceBuilder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class TherapyParticipantScope {
    private static final String PARTICIPANT = "participant_id";
    private static final String LOOKUP = "matchingTherapyParticipants";
    private static final int PAGE_SIZE = 1000;
    private static final Set<String> THERAPY_FILTERS = Set.of(
            "therapy_name", "therapy_string", "therapy_category", "therapy_type", "therapy_dose_units",
            "therapy_frequency", "course_number", "therapy_record_id", "current_response_to_therapy",
            "best_response_to_therapy");
    private static final Set<String> LOOKUP_SCOPE = Set.of(
            PARTICIPANT, "study_short_name", "study_id", "study_accession", "program_name", "program_short_name");

    private final ESService esService;

    TherapyParticipantScope(ESService esService) {
        this.esService = esService;
    }

    DataFetchingEnvironment scope(DataFetchingEnvironment env) throws IOException {
        return scope(env, Set.of());
    }

    DataFetchingEnvironment scope(DataFetchingEnvironment env, Set<String> excludedTherapyFilters)
            throws IOException {
        Map<String, Object> arguments = env.getArguments();
        Map<String, Object> activeFilters = therapyFilters(env, Set.of());
        if (activeFilters.isEmpty()) {
            return env;
        }

        Map<String, Object> therapyFilters = therapyFilters(env, excludedTherapyFilters);
        if (therapyFilters.isEmpty()) {
            Map<String, Object> unfiltered = new HashMap<>(arguments);
            THERAPY_FILTERS.forEach(unfiltered::remove);
            return DataFetchingEnvironmentImpl.newDataFetchingEnvironment(env).arguments(unfiltered).build();
        }

        Map<String, Object> lookup = new HashMap<>(therapyFilters);
        arguments.forEach((name, value) -> {
            if (LOOKUP_SCOPE.contains(name) && hasValues(value)) {
                lookup.put(name, value);
            }
        });
        List<String> participants = matchingParticipants(env.getGraphQlContext(), Map.copyOf(lookup));
        if (participants.isEmpty()) return null;

        Map<String, Object> scoped = new HashMap<>(arguments);
        THERAPY_FILTERS.forEach(scoped::remove);
        scoped.put(PARTICIPANT, participants);
        return DataFetchingEnvironmentImpl.newDataFetchingEnvironment(env).arguments(scoped).build();
    }

    boolean hasTherapyFilter(DataFetchingEnvironment env, String name) {
        return therapyFilters(env, Set.of()).containsKey(name);
    }

    boolean hasTherapyFilters(DataFetchingEnvironment env) {
        return !therapyFilters(env, Set.of()).isEmpty();
    }

    List<?> selectedTherapyNames(DataFetchingEnvironment env) {
        Object value = therapyFilters(env, Set.of()).get("therapy_name");
        return value instanceof List<?> names ? names : List.of();
    }

    /**
     * Therapy filters passed to this field, plus any the field omits but the request supplies as a
     * same-named variable, so sibling aliases (e.g. filesTabCount) share one therapy criterion.
     */
    private static Map<String, Object> therapyFilters(DataFetchingEnvironment env, Set<String> excluded) {
        Set<String> passed = new java.util.HashSet<>();
        if (env.getField() != null) {
            env.getField().getArguments().forEach(argument -> passed.add(argument.getName()));
        }
        Map<String, Object> variables = env.getVariables() == null ? Map.of() : env.getVariables();
        Map<String, Object> filters = new HashMap<>();
        for (String name : THERAPY_FILTERS) {
            if (excluded.contains(name)) continue;
            Object value = passed.contains(name) ? env.getArguments().get(name) : variables.get(name);
            if (hasValues(value)) filters.put(name, value);
        }
        return filters;
    }

    private static boolean hasValues(Object value) {
        return value instanceof List<?> list && !list.isEmpty();
    }

    private List<String> matchingParticipants(GraphQLContext context, Map<String, Object> lookup) throws IOException {
        Map<Map<String, Object>, List<String>> cache;
        synchronized (context) {
            cache = context.get(TherapyParticipantScope.class);
            if (cache == null) {
                cache = new HashMap<>();
                context.put(TherapyParticipantScope.class, cache);
            }
        }
        synchronized (cache) {
            List<String> ids = cache.get(lookup);
            if (ids == null) {
                ids = findParticipants(lookup);
                cache.put(lookup, ids);
            }
            return ids;
        }
    }

    private List<String> findParticipants(Map<String, Object> lookup) throws IOException {
        var query = new QueryFactory(FilterParam.builder().args(lookup).build()).getQuery();
        List<String> ids = new ArrayList<>();
        Map<String, Object> after = null;
        do {
            var buckets = new CompositeAggregationBuilder(LOOKUP,
                    List.of(new TermsValuesSourceBuilder(PARTICIPANT).field(PARTICIPANT))).size(PAGE_SIZE);
            if (after != null) buckets.aggregateAfter(after);
            var request = MultipleRequests.builder()
                    .name(LOOKUP)
                    .request(new SearchRequest("tab_therapies").allowPartialSearchResults(false)
                            .source(new SearchSourceBuilder().size(0).query(query).aggregation(buckets)))
                    .typeMapper(response -> {
                        if (response == null || response.isTimedOut() || response.getFailedShards() > 0) {
                            throw new IllegalStateException("Incomplete therapy participant lookup");
                        }
                        return response.getAggregations().<CompositeAggregation>get(LOOKUP);
                    }).build();
            CompositeAggregation page = esService.<CompositeAggregation>elasticMultiSend(List.of(request)).get(LOOKUP);
            if (page == null) throw new IOException("Missing therapy participant lookup response");
            var matches = page.getBuckets();
            if (matches.isEmpty()) break;
            for (var bucket : matches) {
                ids.add(bucket.getKey().get(PARTICIPANT).toString());
            }
            Map<String, Object> next = page.afterKey();
            if (next != null && next.equals(after)) {
                throw new IOException("Therapy participant lookup did not advance");
            }
            after = next;
        } while (after != null && !after.isEmpty());
        return List.copyOf(ids);
    }
}
