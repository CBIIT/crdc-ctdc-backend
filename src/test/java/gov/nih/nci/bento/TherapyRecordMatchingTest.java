package gov.nih.nci.bento;

import gov.nih.nci.bento.model.search.MultipleRequests;
import gov.nih.nci.bento.service.ESService;
import gov.nih.nci.bento_ri.model.PrivateESDataFetcher;
import graphql.ExecutionResult;
import graphql.GraphQL;
import graphql.schema.idl.SchemaGenerator;
import graphql.schema.idl.SchemaParser;
import graphql.schema.idl.TypeDefinitionRegistry;
import org.junit.jupiter.api.Test;
import org.opensearch.index.query.BoolQueryBuilder;
import org.opensearch.index.query.NestedQueryBuilder;
import org.opensearch.index.query.QueryBuilder;
import org.opensearch.index.query.TermsQueryBuilder;
import org.opensearch.search.aggregations.AggregationBuilder;
import org.opensearch.search.aggregations.bucket.composite.CompositeAggregation;
import org.opensearch.search.aggregations.bucket.terms.TermsAggregationBuilder;
import org.opensearch.search.builder.SearchSourceBuilder;
import org.opensearch.search.sort.FieldSortBuilder;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Request-level contract for CTDC-2332/2333/2335 therapy fixes.
 */
class TherapyRecordMatchingTest {

    private static final String RECORDS = "therapy_records";
    private static final Set<String> PARTICIPANT_LEVEL_INDICES = Set.of(
            "widgets_facets_counts", "tab_participants", "tab_biospecimens", "tab_data_files", "biospecimen_data_file");
    private static final Set<String> THERAPY_ROW_INDICES = Set.of("tab_therapies", "therapy_data_file");
    // GraphQL argument -> indexed therapy-record field
    private static final Map<String, String> THERAPY_FIELDS = orderedMap(
            "therapy_name", "therapy_drugs",
            "therapy_type", "therapy_type",
            "therapy_category", "therapy_category",
            "therapy_dose_units", "therapy_dose_units",
            "therapy_frequency", "therapy_frequency",
            "best_response_to_therapy", "best_response_to_therapy",
            "current_response_to_therapy", "current_response_to_therapy");

    private static final String TICKET_ARGS = """
            study_short_name: ["CMB"]
            therapy_name: ["Lenalidomide"]
            best_response_to_therapy: ["Complete Response"]""";
    private static final Map<String, List<String>> TICKET_THERAPY_FILTERS = Map.of(
            "therapy_name", List.of("Lenalidomide"),
            "best_response_to_therapy", List.of("Complete Response"));
    private static final Map<String, List<String>> TICKET_OTHER_FILTERS = Map.of("study_short_name", List.of("CMB"));

    // ---- Fix 1: same therapy record, same participants on every tab ----

    @Test
    void ticketFiltersMatchOneTherapyRecordOnEveryTab() throws Exception {
        CompositeAggregation pages = participantPage("P1");
        doReturn(pages.getBuckets(), participantPage("P2").getBuckets()).when(pages).getBuckets();
        when(pages.afterKey()).thenReturn(Map.of("participant_id", "P1")).thenReturn(null);
        List<MultipleRequests> requests = execute("""
                {
                  participantOverview(%1$s first: 1000) { participant_id }
                  biospecimenOverview(%1$s first: 1000) { participant_id specimen_id }
                  fileOverview(%1$s first: 1000) { participant_id data_file_uuid }
                  participant_data_files(%1$s first: 1000) { data_file_uuid }
                  biospecimen_data_files(%1$s first: 1000) { data_file_uuid }
                  therapyOverview(%1$s first: 1000) { participant_id dose_records }
                  searchParticipants(%1$s) {
                    numberOfParticipants numberOfSpecimens numberOfFiles numberOfTherapyByDose
                  }
                }
                """.formatted(TICKET_ARGS), Map.of("matchingTherapyParticipants", pages));

        Set<String> covered = new java.util.HashSet<>();
        for (String name : List.of("participantOverview", "biospecimenOverview", "fileOverview",
                "participant_data_files", "biospecimen_data_files",
                "numberOfParticipants", "numberOfSpecimens", "numberOfFiles")) {
            MultipleRequests request = named(requests, name);
            covered.add(index(request));
            Map<String, List<Object>> expected = new HashMap<>(Map.of(
                    "study_short_name", List.of("CMB"), "participant_id", List.of("P1", "P2")));
            if ("participant_data_files".equals(name)) {
                expected.put("association", List.of("participant", "biospecimen"));
            }
            assertEquals(expected, topLevelTerms(request), name);
        }
        assertTrue(covered.containsAll(PARTICIPANT_LEVEL_INDICES), "Every participant tab must be exercised: " + covered);
        MultipleRequests lookup = named(requests, "matchingTherapyParticipants");
        assertEquals("tab_therapies", index(lookup));
        assertEquals(topLevelTerms(named(requests, "therapyOverview")), topLevelTerms(lookup));
        assertEquals(topLevelTerms(named(requests, "numberOfTherapyByDose")), topLevelTerms(lookup));
        List<MultipleRequests> lookupPages = requests.stream()
                .filter(r -> "matchingTherapyParticipants".equals(r.getName())).toList();
        assertEquals(2, lookupPages.size(), "Only one paginated lookup is shared across the tabs and counts");
        assertTrue(lookupPages.get(1).getRequest().source().toString().contains("\"after\":{\"participant_id\":\"P1\"}"));
    }

    @Test
    void everyTherapyFilterAppliesToTheLookupAndNonTherapyFiltersStayOnTheTable() throws Exception {
        Map<String, List<String>> selected = new LinkedHashMap<>();
        THERAPY_FIELDS.keySet().forEach(arg -> selected.put(arg, List.of("value-" + arg)));
        StringBuilder args = new StringBuilder("sex: [\"Female\"]");
        selected.forEach((arg, values) -> args.append(' ').append(arg).append(": [\"").append(values.get(0)).append("\"]"));

        List<MultipleRequests> requests = execute("""
                {
                  participantOverview(%1$s) { participant_id }
                  therapyOverview(%1$s) { participant_id }
                  searchParticipants(%1$s) { numberOfParticipants }
                }
                """.formatted(args), Map.of("matchingTherapyParticipants", participantPage("P1")));

        assertEquals(selected, topLevelTerms(named(requests, "matchingTherapyParticipants")));
        for (String name : List.of("participantOverview", "numberOfParticipants")) {
            assertEquals(Map.of("sex", List.of("Female"), "participant_id", List.of("P1")),
                    topLevelTerms(named(requests, name)));
        }
    }

    @Test
    void aliasOmittingATherapyFilterStillUsesTheRequestVariable() throws Exception {
        List<MultipleRequests> requests = new ArrayList<>();
        ExecutionResult result = run("""
                query search($study_short_name: [String], $therapy_name: [String],
                             $best_response_to_therapy: [String], $files_association: [String]) {
                  filesTabCount: searchParticipants(study_short_name: $study_short_name
                      best_response_to_therapy: $best_response_to_therapy association: $files_association) {
                    numberOfFiles
                  }
                  participantOverview(study_short_name: $study_short_name therapy_name: $therapy_name
                      best_response_to_therapy: $best_response_to_therapy) { participant_id }
                }
                """, Map.of("study_short_name", List.of("CMB"), "therapy_name", List.of("Lenalidomide"),
                        "best_response_to_therapy", List.of("Complete Response"),
                        "files_association", List.of("participant", "biospecimen")),
                Map.of("matchingTherapyParticipants", participantPage("P1")), requests);
        assertTrue(result.getErrors().isEmpty(), () -> result.getErrors().toString());

        assertEquals(Map.of("study_short_name", List.of("CMB"), "therapy_name", List.of("Lenalidomide"),
                        "best_response_to_therapy", List.of("Complete Response")),
                topLevelTerms(named(requests, "matchingTherapyParticipants")));
        assertEquals(Map.of("study_short_name", List.of("CMB"), "participant_id", List.of("P1"),
                        "association", List.of("participant", "biospecimen")),
                topLevelTerms(named(requests, "numberOfFiles")));
    }

    @Test
    void noMatchingTherapiesReturnsEmptyTabsAndZeroCountsWithoutSearchingOtherIndices() throws Exception {
        List<MultipleRequests> requests = new ArrayList<>();
        ExecutionResult result = run("""
                {
                  participantOverview(%1$s) { participant_id }
                  searchParticipants(%1$s) { participants: numberOfParticipants numberOfFiles }
                }
                """.formatted(TICKET_ARGS), Map.of(), requests);
        assertTrue(result.getErrors().isEmpty(), () -> result.getErrors().toString());
        assertEquals(Map.of("participantOverview", List.of(),
                "searchParticipants", Map.of("participants", 0, "numberOfFiles", 0)), result.getData());
        assertEquals(List.of("matchingTherapyParticipants"), requests.stream().map(MultipleRequests::getName).toList());
    }

    private static CompositeAggregation participantPage(String... ids) {
        CompositeAggregation page = mock(CompositeAggregation.class);
        List<CompositeAggregation.Bucket> buckets = new ArrayList<>();
        for (String id : ids) {
            CompositeAggregation.Bucket bucket = mock(CompositeAggregation.Bucket.class);
            when(bucket.getKey()).thenReturn(Map.of("participant_id", id));
            buckets.add(bucket);
        }
        doReturn(buckets).when(page).getBuckets();
        return page;
    }

    @Test
    void selfExcludingTherapyFacetsKeepOtherTherapyFiltersOnTheSameRecord() throws Exception {
        List<MultipleRequests> requests = execute("""
                { searchParticipants(%s) {
                    filterParticipantCountByTherapy { group subjects }
                    filterParticipantCountByBestResponseToTherapy { group subjects }
                    filterTherapyCountByTherapy { group subjects }
                } }
                """.formatted(TICKET_ARGS), Map.of());

        assertTherapyFilters(named(requests, "filterParticipantCountByTherapy"),
                Map.of("best_response_to_therapy", List.of("Complete Response")), TICKET_OTHER_FILTERS);
        assertTherapyFilters(named(requests, "filterParticipantCountByBestResponseToTherapy"),
                Map.of("therapy_name", List.of("Lenalidomide")), TICKET_OTHER_FILTERS);
        assertTherapyFilters(named(requests, "filterTherapyCountByTherapy"),
                Map.of("best_response_to_therapy", List.of("Complete Response")), TICKET_OTHER_FILTERS);
    }

    @Test
    void participantLevelIndicesProjectNestedTherapyRecords() {
        for (String name : PARTICIPANT_LEVEL_INDICES) {
            Map<String, Object> index = index(name);
            Map<?, ?> records = (Map<?, ?>) ((Map<?, ?>) index.get("mapping")).get(RECORDS);
            assertNotNull(records, name + " must map " + RECORDS);
            assertEquals("nested", records.get("type"), name);
            Map<?, ?> properties = (Map<?, ?>) records.get("properties");
            for (String field : THERAPY_FIELDS.values()) {
                assertEquals("keyword", mappedType(properties, field, name + "." + RECORDS));
            }
            assertTrue(cypher(name).contains(" AS " + RECORDS), name + " cypher must return " + RECORDS);
        }
    }

    // ---- Fix 2: totals and pagination count grouped therapy rows ----

    @Test
    void therapyRowTotalCountsGroupedDocumentsWithTheTableQuery() throws Exception {
        List<MultipleRequests> requests = new ArrayList<>();
        ExecutionResult result = run("""
                {
                  therapyOverview(participant_id: ["MSB-00047"], therapy_frequency: ["Daily"], first: 2, offset: 4) {
                    participant_id
                  }
                  filters: searchParticipants(participant_id: ["MSB-00047"], therapy_frequency: ["Daily"],
                      association: ["participant"]) {
                    numberOfTherapyByDose
                  }
                }
                """, Map.of("numberOfTherapyByDose", 12001L), requests);
        assertTrue(result.getErrors().isEmpty(), () -> result.getErrors().toString());
        Map<String, Object> data = result.getData();
        assertEquals(Map.of("numberOfTherapyByDose", 12001), data.get("filters"));

        MultipleRequests table = named(requests, "therapyOverview");
        MultipleRequests total = named(requests, "numberOfTherapyByDose");
        assertEquals("tab_therapies", index(total));
        assertEquals(table.getRequest().source().query(), total.getRequest().source().query(),
                "The total must count exactly the documents the paginated table returns");
        assertNull(total.getRequest().source().aggregations(),
                "The count must use matching documents, not a terms aggregation");
        assertEquals(0, total.getRequest().source().size(),
                "The total count must not fetch table rows");
        assertEquals(Integer.MAX_VALUE, total.getRequest().source().trackTotalHitsUpTo(),
                "The count must request an exact total");
    }

    @Test
    void therapyPagesWalkGroupedRowsInAStableOrder() throws Exception {
        List<MultipleRequests> requests = execute("""
                {
                  page1: therapyOverview(participant_id: ["MSB-00047"] first: 2 offset: 0) { participant_id }
                  page2: therapyOverview(participant_id: ["MSB-00047"] first: 2 offset: 2) { participant_id }
                  page3: therapyOverview(participant_id: ["MSB-00047"] first: 2 offset: 4) { participant_id }
                  searchParticipants(participant_id: ["MSB-00047"]) { numberOfTherapyByDose }
                }
                """, Map.of());

        List<MultipleRequests> pages = requests.stream()
                .filter(request -> "therapyOverview".equals(request.getName())).toList();
        assertEquals(3, pages.size());
        QueryBuilder totalQuery = named(requests, "numberOfTherapyByDose").getRequest().source().query();
        for (int page = 0; page < pages.size(); page++) {
            SearchSourceBuilder source = pages.get(page).getRequest().source();
            assertEquals("tab_therapies", index(pages.get(page)), "Each page must read grouped row documents");
            assertEquals(page * 2, source.from(), "offset must count grouped rows");
            assertEquals(2, source.size(), "first must count grouped rows");
            assertEquals(totalQuery, source.query(), "Pages and the total must cover the same grouped rows");

            List<String> sortFields = source.sorts().stream()
                    .map(sort -> assertInstanceOf(FieldSortBuilder.class, sort).getFieldName()).toList();
            assertEquals(List.of("participant_id", "therapy_row_id"), sortFields,
                    "A participant has several grouped rows; therapy_row_id must break ties so no row repeats or "
                            + "is skipped between pages");
        }
    }

    @Test
    void therapyRowIndicesIndexOneRowKeyAndKeepSourceRecordCounts() {
        for (String name : THERAPY_ROW_INDICES) {
            Map<?, ?> mapping = (Map<?, ?>) index(name).get("mapping");
            assertEquals("keyword", mappedType(mapping, "therapy_row_id", name));
            assertEquals("integer", mappedType(mapping, "dose_records", name));
            String cypher = cypher(name);
            assertTrue(cypher.matches("(?s).*(AS therapy_row_id\\b|[\\s,]therapy_row_id[\\s,]).*"),
                    name + " must return therapy_row_id");
        }
        assertTrue(cypher("tab_therapies").contains("count(DISTINCT therapy) AS dose_records"),
                "dose_records must still count the source records merged into each row");
    }

    // ---- Fix 3: individual drugs for matching and facets (Race pattern) ----

    @Test
    void therapyRowIndicesSplitCombinationsIntoIndividualDrugsAndKeepTheSubmittedName() {
        for (String name : THERAPY_ROW_INDICES) {
            Map<?, ?> mapping = (Map<?, ?>) index(name).get("mapping");
            assertEquals("keyword", mappedType(mapping, "therapy_drugs", name));
            assertEquals("keyword", mappedType(mapping, "therapy_name", name));
            String cypher = cypher(name);
            assertTrue(cypher.contains("split(") && cypher.contains("','"), name + " must split combinations on commas");
            assertTrue(cypher.matches("(?s).*(AS therapy_drugs\\b|[\\s,]therapy_drugs[\\s,]).*"),
                    name + " must return therapy_drugs");
            assertTrue(cypher.contains("therapy_name AS therapy_string"), name + " must keep the submitted name");
        }
        assertTrue(((Map<?, ?>) index("widgets_facets_counts").get("mapping")).containsKey("therapy_drugs"),
                "Participant therapy facets need individual drugs on the widget index");
    }

    @Test
    void selectingOneDrugMatchesItsCombinationRowsOnTheTherapyTab() throws Exception {
        List<MultipleRequests> requests = execute("""
                { therapyOverview(therapy_name: ["Bortezomib"] first: 1000) { participant_id therapy_name } }
                """, Map.of());

        Map<String, List<Object>> filters = topLevelTerms(named(requests, "therapyOverview"));
        assertEquals(Map.of("therapy_drugs", List.of("Bortezomib")), filters,
                "Bortezomib must match rows whose submitted name is a combination containing it");
    }

    @Test
    void therapyFacetsAggregateIndividualDrugsAndAreReturnedUnchanged() throws Exception {
        List<Map<String, Object>> buckets = List.of(
                Map.of("group", "Bortezomib", "subjects", 460),
                Map.of("group", "Lenalidomide", "subjects", 300));
        List<MultipleRequests> requests = new ArrayList<>();
        ExecutionResult result = run("""
                { searchParticipants {
                    therapyCountByTherapy { group subjects }
                    filterTherapyCountByTherapy { group subjects }
                    participantCountByTherapy { group subjects }
                    filterParticipantCountByTherapy { group subjects }
                } }
                """, Map.of("therapyCountByTherapy", buckets), requests);

        assertTrue(result.getErrors().isEmpty(), () -> result.getErrors().toString());
        Map<?, ?> search = (Map<?, ?>) ((Map<?, ?>) result.getData()).get("searchParticipants");
        assertEquals(buckets, search.get("therapyCountByTherapy"), "Buckets must not need frontend reconstruction");

        Map<String, String> expectedIndex = Map.of(
                "therapyCountByTherapy", "tab_therapies",
                "filterTherapyCountByTherapy", "tab_therapies",
                "participantCountByTherapy", "widgets_facets_counts",
                "filterParticipantCountByTherapy", "widgets_facets_counts");
        expectedIndex.forEach((name, indexName) -> {
            MultipleRequests request = named(requests, name);
            assertEquals(indexName, index(request), name);
            assertEquals("therapy_drugs", onlyTermsAggregation(request).field(), name);
        });
    }

    // ---- request inspection ----

    private static void assertTherapyFilters(MultipleRequests request, Map<String, List<String>> therapy,
                                             Map<String, List<String>> other) {
        String name = request.getName() + " on " + index(request);
        List<QueryBuilder> clauses = topLevelClauses(request);
        List<NestedQueryBuilder> nested = clauses.stream().filter(NestedQueryBuilder.class::isInstance)
                .map(NestedQueryBuilder.class::cast).toList();
        Map<String, List<Object>> topLevel = termsOf(clauses);

        Map<String, List<Object>> expectedOther = new HashMap<>();
        other.forEach((field, values) -> expectedOther.put(field, List.copyOf(values)));
        if (PARTICIPANT_LEVEL_INDICES.contains(index(request))) {
            assertEquals(expectedOther, topLevel, name + ": therapy fields must not be top-level participant filters");
            if (therapy.isEmpty()) {
                assertTrue(nested.isEmpty(), name);
                return;
            }
            assertEquals(1, nested.size(), name + ": all therapy filters must share one nested record query");
            assertEquals(RECORDS, nested.get(0).path(), name);
            Map<String, List<Object>> expectedNested = new HashMap<>();
            therapy.forEach((arg, values) -> expectedNested.put(RECORDS + "." + THERAPY_FIELDS.get(arg), List.copyOf(values)));
            assertEquals(expectedNested, termsOf(clauses(nested.get(0).query())), name);
        } else if (THERAPY_ROW_INDICES.contains(index(request))) {
            assertTrue(nested.stream().noneMatch(query -> RECORDS.equals(query.path())), name);
            therapy.forEach((arg, values) -> expectedOther.put(THERAPY_FIELDS.get(arg), List.copyOf(values)));
            assertEquals(expectedOther, topLevel, name);
        } else {
            fail("Unexpected index for " + name);
        }
    }

    private static Map<String, List<Object>> topLevelTerms(MultipleRequests request) {
        return termsOf(topLevelClauses(request));
    }

    private static List<QueryBuilder> topLevelClauses(MultipleRequests request) {
        return clauses(request.getRequest().source().query());
    }

    private static List<QueryBuilder> clauses(QueryBuilder query) {
        if (!(query instanceof BoolQueryBuilder bool)) return List.of();
        List<QueryBuilder> clauses = new ArrayList<>(bool.filter());
        clauses.addAll(bool.must());
        return clauses;
    }

    private static Map<String, List<Object>> termsOf(List<QueryBuilder> clauses) {
        Map<String, List<Object>> terms = new HashMap<>();
        clauses.stream().filter(TermsQueryBuilder.class::isInstance).map(TermsQueryBuilder.class::cast)
                .forEach(filter -> assertNull(terms.put(filter.fieldName(), filter.values()),
                        "Duplicate filter " + filter.fieldName()));
        return terms;
    }

    private static TermsAggregationBuilder onlyTermsAggregation(MultipleRequests request) {
        var aggregations = request.getRequest().source().aggregations().getAggregatorFactories();
        assertEquals(1, aggregations.size(), request.getName());
        AggregationBuilder aggregation = aggregations.iterator().next();
        return assertInstanceOf(TermsAggregationBuilder.class, aggregation, request.getName());
    }

    private static String index(MultipleRequests request) {
        String[] indices = request.getRequest().indices();
        assertEquals(1, indices.length, request.getName());
        return indices[0];
    }

    private static MultipleRequests named(List<MultipleRequests> requests, String name) {
        return requests.stream().filter(request -> name.equals(request.getName())).findFirst()
                .orElseThrow(() -> new AssertionError(name + " request is missing"));
    }

    // ---- execution through the real schema, YAML queries and request builders ----

    private static List<MultipleRequests> execute(String query, Map<String, Object> responses) throws Exception {
        List<MultipleRequests> requests = new ArrayList<>();
        ExecutionResult result = run(query, responses, requests);
        assertTrue(result.getErrors().isEmpty(), () -> result.getErrors().toString());
        return requests;
    }

    private static ExecutionResult run(String query, Map<String, Object> responses,
                                       List<MultipleRequests> captured) throws Exception {
        return run(query, Map.of(), responses, captured);
    }

    private static ExecutionResult run(String query, Map<String, Object> variables, Map<String, Object> responses,
                                       List<MultipleRequests> captured) throws Exception {
        ESService esService = mock(ESService.class);
        when(esService.<Object>elasticMultiSend(anyList())).thenAnswer(invocation -> {
            List<MultipleRequests> requests = invocation.getArgument(0);
            captured.addAll(requests);
            Map<String, Object> result = new HashMap<>();
            for (MultipleRequests request : requests) {
                String name = request.getName();
                Object defaultResponse = name.startsWith("number") ? 0 : List.of();
                if ("numberOfTherapyByDose".equals(name)) defaultResponse = 0L;
                if ("matchingTherapyParticipants".equals(name) && !responses.containsKey(name)) {
                    defaultResponse = participantPage();
                }
                result.put(name, responses.getOrDefault(name, defaultResponse));
            }
            return result;
        });
        GraphQL graphQL = GraphQL.newGraphQL(new SchemaGenerator().makeExecutableSchema(
                schema(), new PrivateESDataFetcher(esService).buildRuntimeWiring())).build();
        return graphQL.execute(graphql.ExecutionInput.newExecutionInput(query).variables(variables).build());
    }

    private static TypeDefinitionRegistry schema() throws Exception {
        try (InputStream input = ClassLoader.getSystemResourceAsStream("graphql/crdc-ctdc-private-es.graphql")) {
            assertNotNull(input);
            return new SchemaParser().parse(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> index(String name) {
        try (InputStream input = ClassLoader.getSystemResourceAsStream("yaml/es_indices_ctdc.yml")) {
            assertNotNull(input);
            Map<String, Object> config = new Yaml().load(input);
            return ((List<Map<String, Object>>) config.get("Indices")).stream()
                    .filter(entry -> name.equals(entry.get("index_name"))).findFirst()
                    .orElseThrow(() -> new AssertionError(name + " index is missing"));
        } catch (Exception e) {
            throw new AssertionError("Unable to load index configuration", e);
        }
    }

    private static Object mappedType(Map<?, ?> mapping, String field, String owner) {
        Map<?, ?> definition = (Map<?, ?>) mapping.get(field);
        assertNotNull(definition, owner + " must map " + field);
        return definition.get("type");
    }

    private static String cypher(String indexName) {
        return ((String) index(indexName).get("cypher_query")).replaceAll("\\s+", " ");
    }

    private static Map<String, String> orderedMap(String... pairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) map.put(pairs[i], pairs[i + 1]);
        return map;
    }
}
