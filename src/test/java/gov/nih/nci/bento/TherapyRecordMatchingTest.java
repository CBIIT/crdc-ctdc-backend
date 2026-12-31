package gov.nih.nci.bento;

import gov.nih.nci.bento.model.search.MultipleRequests;
import gov.nih.nci.bento.model.ConfigurationDAO;
import gov.nih.nci.bento.service.ESService;
import gov.nih.nci.bento_ri.model.PrivateESDataFetcher;
import graphql.ExecutionResult;
import graphql.GraphQL;
import graphql.schema.idl.SchemaGenerator;
import graphql.schema.idl.SchemaParser;
import graphql.schema.idl.TypeDefinitionRegistry;
import org.junit.jupiter.api.Test;
import org.opensearch.index.query.BoolQueryBuilder;
import org.opensearch.index.query.QueryBuilder;
import org.opensearch.index.query.TermsQueryBuilder;
import org.opensearch.search.aggregations.AggregationBuilder;
import org.opensearch.search.aggregations.bucket.composite.CompositeAggregation;
import org.opensearch.search.aggregations.bucket.terms.TermsAggregationBuilder;
import org.opensearch.search.builder.SearchSourceBuilder;
import org.opensearch.search.sort.FieldSortBuilder;
import org.opensearch.search.sort.SortOrder;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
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
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Request-level contract for CTDC-2332/2333/2335 therapy fixes.
 */
class TherapyRecordMatchingTest {

    private static final Set<String> PARTICIPANT_LEVEL_INDICES = Set.of(
            "widgets_facets_counts", "tab_participants", "tab_biospecimens", "tab_data_files", "biospecimen_data_file");
    private static final Set<String> THERAPY_ROW_INDICES = Set.of("tab_therapies", "therapy_data_file");
    // GraphQL argument -> indexed therapy-record field
    private static final Map<String, String> THERAPY_FIELDS = orderedMap(
            "therapy_name", "therapy_name",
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
    void everyTherapyProjectionSplitsCommaAndPipedNames() {
        for (String name : List.of("widgets_facets_counts", "tab_therapies", "therapy_data_file", "tab_participants",
                "tab_biospecimens", "tab_data_files", "cart_data_files", "biospecimen_data_file",
                "study_file_overview", "home_page")) {
            String query = index(name).get("cypher_query").toString().replaceAll("\\s+", " ");
            assertTrue(query.matches(".*split\\(replace\\((n|s|toString\\((x|t|therapy\\.therapy_name)\\)|coalesce\\(therapy_name, ''\\)), ',', '\\|'\\), '\\|'\\).*"),
                    name + " must split therapy names on comma and |");
            assertTrue(query.contains("trim(d)") || query.contains("trim(x)") || query.contains("trim(drug)"),
                    name + " must trim split therapy names");
        }
    }

    @Test
    void therapyRowsDisplayTheSubmittedNameWhileTheIndexedNameHoldsSplitTherapies() throws Exception {
        Map<String, Object> row = Map.of("participant_id", "P1",
                "therapy_name", List.of("Dexamethasone", "Lenalidomide"),
                "therapy_string", "Lenalidomide|Dexamethasone");
        List<MultipleRequests> requests = new ArrayList<>();
        ExecutionResult result = run("""
                { therapyOverview(therapy_name: ["Lenalidomide"]) { therapy_name therapy_string } }
                """, Map.of("therapyOverview", List.of(row)), requests);
        assertTrue(result.getErrors().isEmpty(), () -> result.getErrors().toString());
        assertEquals(Map.of("therapyOverview", List.of(Map.of(
                        "therapy_name", "Lenalidomide|Dexamethasone", "therapy_string", "Lenalidomide|Dexamethasone"))),
                result.getData());
        assertEquals(Map.of("therapy_name", List.of("Lenalidomide")), topLevelTerms(named(requests, "therapyOverview")));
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
    void selfExcludingTherapyFacetsDropOnlyTheirOwnSelection() throws Exception {
        List<MultipleRequests> requests = execute("""
                { searchParticipants(%s) {
                    filterParticipantCountByTherapy { group subjects }
                    filterParticipantCountByBestResponseToTherapy { group subjects }
                    filterTherapyCountByTherapy { group subjects }
                } }
                """.formatted(TICKET_ARGS), Map.of());

        Map<String, Map<String, List<Object>>> expected = Map.of(
                "filterParticipantCountByTherapy", Map.of("study_short_name", List.of("CMB"),
                        "best_response_to_therapy", List.of("Complete Response")),
                "filterParticipantCountByBestResponseToTherapy", Map.of("study_short_name", List.of("CMB"),
                        "therapy_name", List.of("Lenalidomide")),
                "filterTherapyCountByTherapy", Map.of("study_short_name", List.of("CMB"),
                        "best_response_to_therapy", List.of("Complete Response")));
        expected.forEach((name, filters) -> assertEquals(filters, topLevelTerms(named(requests, name)), name));
    }

    @Test
    void participantDashboardFacetsUseSameRecordParticipantScopeAndSelfExcludeTherapySelection()
            throws Exception {
        List<MultipleRequests> requests = execute("""
                {
                  searchParticipants(study_short_name: ["CMB"], therapy_name: ["Lenalidomide"],
                    best_response_to_therapy: ["Complete Response"]) {
                    participantCountBySex { group subjects }
                    filterParticipantCountByBestResponseToTherapy { group subjects }
                    therapyCountByTherapy { group subjects }
                  }
                }
                """, Map.of("matchingTherapyParticipants", participantPage("P1")));

        List<MultipleRequests> lookups = requests.stream()
                .filter(request -> "matchingTherapyParticipants".equals(request.getName())).toList();
        assertEquals(2, lookups.size(), "Normal dashboard and response-self-excluding scopes differ");
        assertEquals(Map.of("therapy_name", List.of("Lenalidomide"),
                        "best_response_to_therapy", List.of("Complete Response"),
                        "study_short_name", List.of("CMB")),
                topLevelTerms(lookups.get(0)));
        assertEquals(Map.of("therapy_name", List.of("Lenalidomide"),
                        "study_short_name", List.of("CMB")),
                topLevelTerms(lookups.get(1)));

        List<MultipleRequests> sexFacets = requests.stream()
                .filter(request -> "participantCountBySex".equals(request.getName())).toList();
        assertTrue(sexFacets.stream().anyMatch(request -> {
            Map<String, List<Object>> terms = topLevelTerms(request);
            return terms.containsKey("participant_id")
                    && !terms.containsKey("therapy_name")
                    && !terms.containsKey("best_response_to_therapy");
        }), "Dashboard participant facets must use scoped IDs instead of flattened therapy fields: "
                + sexFacets.stream().map(TherapyRecordMatchingTest::topLevelTerms).toList());
        assertTrue(requests.stream().filter(request -> "therapyCountByTherapy".equals(request.getName()))
                        .anyMatch(request -> topLevelTerms(request).containsKey("therapy_name")),
                "Grouped therapy facets keep their original row-level therapy filters");
    }

    @Test
    void noMatchingTherapyParticipantsReturnZeroDashboardCharts() throws Exception {
        List<MultipleRequests> requests = new ArrayList<>();
        ExecutionResult result = run("""
                {
                  searchParticipants(participant_id: ["MSB-00902"], study_short_name: ["CMB"],
                    therapy_name: ["Lenalidomide"], best_response_to_therapy: ["Complete Response"]) {
                    numberOfParticipants
                    numberOfSpecimens
                    numberOfFiles
                    participantCountBySex { group subjects }
                    participantCountByTherapy { group subjects }
                    participantCountByCtepDiseaseTerm { group subjects }
                    participantCountByAssessmentTimepoint { group subjects }
                    dataFileCountByDataFileType { group subjects }
                  }
                }
                """, Map.of("matchingTherapyParticipants", participantPage()), requests);
        assertTrue(result.getErrors().isEmpty(), () -> result.getErrors().toString());
        Map<?, ?> search = (Map<?, ?>) ((Map<?, ?>) result.getData()).get("searchParticipants");
        assertEquals(0, search.get("numberOfParticipants"));
        assertEquals(0, search.get("numberOfSpecimens"));
        assertEquals(0, search.get("numberOfFiles"));
        assertEquals(List.of(), search.get("participantCountBySex"));
        assertEquals(List.of(), search.get("participantCountByTherapy"));
        assertEquals(List.of(), search.get("participantCountByCtepDiseaseTerm"));
        assertEquals(List.of(), search.get("participantCountByAssessmentTimepoint"));
        assertEquals(List.of(), search.get("dataFileCountByDataFileType"));
    }

    @Test
    void participantTherapyFacetShowsOnlySelectedTherapiesButKeepsAvailableOptions() throws Exception {
        List<Map<String, Object>> buckets = List.of(
                Map.of("group", "Lenalidomide", "subjects", 33),
                Map.of("group", "Bortezomib", "subjects", 28),
                Map.of("group", "Daratumumab", "subjects", 21));
        List<MultipleRequests> requests = new ArrayList<>();
        ExecutionResult result = run("""
                {
                  one: searchParticipants(therapy_name: ["Lenalidomide"]) {
                    participantCountByTherapy { group subjects }
                    filterParticipantCountByTherapy { group subjects }
                  }
                  multiple: searchParticipants(therapy_name: ["Lenalidomide", "Bortezomib"]) {
                    participantCountByTherapy { group subjects }
                  }
                  all: searchParticipants {
                    participantCountByTherapy { group subjects }
                  }
                }
                """, Map.of(
                        "matchingTherapyParticipants", participantPage("P1"),
                        "participantCountByTherapy", buckets,
                        "filterParticipantCountByTherapy", buckets), requests);
        assertTrue(result.getErrors().isEmpty(), () -> result.getErrors().toString());
        Map<?, ?> data = result.getData();
        Map<?, ?> one = (Map<?, ?>) data.get("one");
        assertEquals(buckets.subList(0, 1), one.get("participantCountByTherapy"));
        assertEquals(buckets, one.get("filterParticipantCountByTherapy"));
        assertEquals(buckets.subList(0, 2), ((Map<?, ?>) data.get("multiple")).get("participantCountByTherapy"));
        assertEquals(buckets, ((Map<?, ?>) data.get("all")).get("participantCountByTherapy"));
    }

    @Test
    void participantTherapyFacetUsesSameNamedVariableWhenArgumentIsOmitted() throws Exception {
        List<Map<String, Object>> buckets = List.of(
                Map.of("group", "Lenalidomide", "subjects", 33),
                Map.of("group", "Bortezomib", "subjects", 28));
        ExecutionResult result = run("""
                query($therapy_name: [String]) {
                  searchParticipants { participantCountByTherapy { group subjects } }
                  therapyOverview(therapy_name: $therapy_name) { participant_id }
                }
                """, Map.of("therapy_name", List.of("Lenalidomide")),
                Map.of("matchingTherapyParticipants", participantPage("P1"),
                        "participantCountByTherapy", buckets), new ArrayList<>());
        assertTrue(result.getErrors().isEmpty(), () -> result.getErrors().toString());
        Map<?, ?> search = (Map<?, ?>) ((Map<?, ?>) result.getData()).get("searchParticipants");
        assertEquals(buckets.subList(0, 1), search.get("participantCountByTherapy"));
    }

    @Test
    void liveDashboardParticipantWidgetsMatchStatsAndExplicitParticipantScope() throws Exception {
        assumeTrue(Boolean.getBoolean("therapy.test.localOpensearch"),
                "Requires local OpenSearch data: -Dtherapy.test.localOpensearch=true");
        ConfigurationDAO config = mock(ConfigurationDAO.class);
        when(config.getEsHost()).thenReturn("localhost");
        when(config.getEsPort()).thenReturn(9200);
        when(config.getEsScheme()).thenReturn("http");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(ESService.class, () -> new ESService(config));
            context.refresh();
            GraphQL graphQL = GraphQL.newGraphQL(new SchemaGenerator().makeExecutableSchema(
                    schema(), new PrivateESDataFetcher(context.getBean(ESService.class)).buildRuntimeWiring())).build();
            String fields = """
                    numberOfStudies numberOfParticipants numberOfDiagnoses numberOfSpecimens numberOfFiles
                    participantCountBySex { group subjects }
                    participantCountByRace { group subjects }
                    participantCountByEthnicity { group subjects }
                    participantCountByCtepDiseaseTerm { group subjects }
                    diagnosesAndStageOfDiseases { program caseSize children { arm size caseSize } }
                    timepointsAndBiospecimensTypes { program caseSize children { arm size caseSize } }
                    dataFileCountByDataFileType { group subjects }
                    """;
            ExecutionResult result = graphQL.execute("""
                    {
                      participantOverview(%1$s first: 1000) { participant_id }
                      searchParticipants(%1$s) { %2$s }
                    }
                    """.formatted(TICKET_ARGS, fields));
            assertTrue(result.getErrors().isEmpty(), () -> result.getErrors().toString());
            Map<?, ?> data = result.getData();
            List<?> participants = (List<?>) data.get("participantOverview");
            List<String> ids = participants.stream()
                    .map(row -> (String) ((Map<?, ?>) row).get("participant_id")).toList();
            assertEquals(33, ids.size());
            Map<?, ?> scoped = (Map<?, ?>) data.get("searchParticipants");
            assertEquals(1, scoped.get("numberOfStudies"));
            assertEquals(33, scoped.get("numberOfParticipants"));
            assertEquals(1, scoped.get("numberOfDiagnoses"));
            assertEquals(343, scoped.get("numberOfSpecimens"));
            assertEquals(65, scoped.get("numberOfFiles"));
            assertEquals(Set.of(Map.of("group", "Male", "subjects", 17),
                            Map.of("group", "Female", "subjects", 16)),
                    Set.copyOf((List<?>) scoped.get("participantCountBySex")));
            assertEquals(33, sumCounts((List<?>) scoped.get("diagnosesAndStageOfDiseases"), "caseSize"));
            assertEquals(343, sumCounts((List<?>) scoped.get("timepointsAndBiospecimensTypes"), "caseSize"));
            assertEquals(65, sumCounts((List<?>) scoped.get("dataFileCountByDataFileType"), "subjects"));

            ExecutionResult therapyFacets = graphQL.execute("""
                    {
                      searchParticipants(%s) {
                        participantCountByTherapy { group subjects }
                        filterParticipantCountByTherapy { group subjects }
                      }
                    }
                    """.formatted(TICKET_ARGS));
            assertTrue(therapyFacets.getErrors().isEmpty(), () -> therapyFacets.getErrors().toString());
            Map<?, ?> therapySearch = (Map<?, ?>) ((Map<?, ?>) therapyFacets.getData()).get("searchParticipants");
            assertEquals(List.of(Map.of("group", "Lenalidomide", "subjects", 33)),
                    therapySearch.get("participantCountByTherapy"));
            assertTrue(((List<?>) therapySearch.get("filterParticipantCountByTherapy")).stream()
                    .map(bucket -> ((Map<?, ?>) bucket).get("group"))
                    .anyMatch(group -> !"Lenalidomide".equals(group)));

            ExecutionResult explicit = graphQL.execute(graphql.ExecutionInput.newExecutionInput("""
                    query($ids: [String]) {
                      searchParticipants(study_short_name: ["CMB"], participant_id: $ids) { %s }
                    }
                    """.formatted(fields)).variables(Map.of("ids", ids)).build());
            assertTrue(explicit.getErrors().isEmpty(), () -> explicit.getErrors().toString());
            assertEquals(scoped, ((Map<?, ?>) explicit.getData()).get("searchParticipants"),
                    "Widgets and facets must match an explicit lookup of the same participant IDs");

            ExecutionResult excluded = graphQL.execute("""
                    {
                      searchParticipants(participant_id: ["MSB-00902"], %s) {
                        numberOfParticipants participantCountBySex { group subjects }
                        diagnosesAndStageOfDiseases { program caseSize }
                      }
                    }
                    """.formatted(TICKET_ARGS));
            assertTrue(excluded.getErrors().isEmpty(), () -> excluded.getErrors().toString());
            Map<?, ?> empty = (Map<?, ?>) ((Map<?, ?>) excluded.getData()).get("searchParticipants");
            assertEquals(0, empty.get("numberOfParticipants"));
            assertEquals(List.of(), empty.get("participantCountBySex"));
            assertEquals(List.of(), empty.get("diagnosesAndStageOfDiseases"));
        }
    }

    private static int sumCounts(List<?> buckets, String countField) {
        return buckets.stream().mapToInt(bucket -> ((Number) ((Map<?, ?>) bucket).get(countField)).intValue()).sum();
    }

    @Test
    void courseNumberSortUsesNumericFieldAndKeepsMissingValuesLast() throws Exception {
        List<MultipleRequests> courseRequests = execute("""
                { therapyOverview(order_by: "course_number", sort_direction: "ASC", first: 3, offset: 2) {
                    course_number
                  } }
                """, Map.of());
        SearchSourceBuilder course = named(courseRequests, "therapyOverview").getRequest().source();
        assertEquals(2, course.from());
        assertEquals(3, course.size());
        FieldSortBuilder courseSort = assertInstanceOf(FieldSortBuilder.class, course.sorts().get(0));
        assertEquals("course_number_sort", courseSort.getFieldName());
        assertEquals(SortOrder.ASC, courseSort.order());
        assertEquals("_last", courseSort.missing());

    }

    @Test
    void therapyIndicesExposeNullableNumericSortFields() {
        for (String name : THERAPY_ROW_INDICES) {
            Map<?, ?> mapping = (Map<?, ?>) index(name).get("mapping");
            assertEquals("double", mappedType(mapping, "course_number_sort", name));
            String projection = cypher(name);
            assertTrue(projection.contains("toFloatOrNull(toString(therapy.course_number)) AS course_number_sort"),
                    name + " must keep missing/non-numeric course numbers null");
            int firstReturn = projection.indexOf(" RETURN ");
            int firstCallEnd = projection.indexOf(" } CALL {", firstReturn);
            assertTrue(firstReturn >= 0 && firstCallEnd > firstReturn, name + " must return the therapy subquery");
            assertTrue(projection.substring(firstReturn, firstCallEnd).matches("(?s).*\\bcourse_number_sort\\b.*"),
                    name + " must carry course_number_sort out of the therapy subquery");
            int finalReturn = projection.lastIndexOf(" RETURN ");
            assertTrue(finalReturn > firstReturn, name + " must have an outer return");
            assertTrue(projection.substring(finalReturn).matches("(?s).*\\bcourse_number_sort\\b.*"),
                    name + " must return course_number_sort to the index loader");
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

            // The submodule's pagination applies only the primary sort; secondSortField is not used.
            assertEquals("participant_id",
                    assertInstanceOf(FieldSortBuilder.class, source.sorts().get(0)).getFieldName());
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
            assertEquals("keyword", mappedType(mapping, "therapy_name", name));
            assertEquals("keyword", mappedType(mapping, "therapy_string", name));
            String cypher = cypher(name);
            assertTrue(cypher.contains("split(replace(coalesce(therapy_name, ''), ',', '|'), '|')"),
                    name + " must split names on comma and |");
            assertTrue(cypher.contains("drugs AS therapy_name"), name + " must index the individual therapies");
            assertTrue(cypher.contains("therapy_name AS therapy_string"), name + " must keep the submitted name");
        }
    }

    @Test
    void selectingOneDrugMatchesItsCombinationRowsOnTheTherapyTab() throws Exception {
        List<MultipleRequests> requests = execute("""
                { therapyOverview(therapy_name: ["Bortezomib"] first: 1000) { participant_id therapy_name } }
                """, Map.of());

        Map<String, List<Object>> filters = topLevelTerms(named(requests, "therapyOverview"));
        assertEquals(Map.of("therapy_name", List.of("Bortezomib")), filters,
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
            assertEquals("therapy_name", onlyTermsAggregation(request).field(), name);
        });
    }

    // ---- request inspection ----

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
