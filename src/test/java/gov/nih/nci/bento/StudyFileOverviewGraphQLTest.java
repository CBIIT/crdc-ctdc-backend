package gov.nih.nci.bento;

import gov.nih.nci.bento.controller.GraphQLController;
import gov.nih.nci.bento.graphql.BentoGraphQL;
import gov.nih.nci.bento.model.ConfigurationDAO;
import gov.nih.nci.bento.model.search.MultipleRequests;
import gov.nih.nci.bento.service.ESService;
import gov.nih.nci.bento_ri.model.PrivateESDataFetcher;
import graphql.ExecutionInput;
import graphql.ExecutionResult;
import graphql.GraphQL;
import graphql.schema.idl.SchemaGenerator;
import graphql.schema.idl.SchemaParser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.opensearch.action.search.SearchResponse;
import org.opensearch.index.query.BoolQueryBuilder;
import org.opensearch.search.aggregations.Aggregations;
import org.opensearch.search.aggregations.metrics.Sum;
import org.opensearch.search.aggregations.metrics.SumAggregationBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.opensearch.index.query.QueryBuilders.matchAllQuery;
import static org.opensearch.index.query.QueryBuilders.termsQuery;

/**
 * Tests for study file overview queries, file counts, and filtered data volume.
 */
@ExtendWith(MockitoExtension.class)
public class StudyFileOverviewGraphQLTest {

    @Mock
    private ConfigurationDAO config;

    @Mock
    private BentoGraphQL bentoGraphQL;

    @Mock
    private GraphQL graphQL;

    @Mock
    private ExecutionResult executionResult;

    private GraphQLController controller;

    @BeforeEach
    public void setUp() {
        controller = new GraphQLController(config, bentoGraphQL);
    }

    @Test
    public void studyAndParticipantCountsDoNotUseFileIndex() throws Exception {
        try (InputStream input = ClassLoader.getSystemResourceAsStream("yaml/facet_search_es.yml")) {
            assertNotNull(input);
            Map<?, ?> yaml = new Yaml().load(input);
            List<?> queries = (List<?>) yaml.get("queries");
            Map<?, ?> search = queries.stream().map(Map.class::cast)
                    .filter(query -> "searchParticipants".equals(query.get("name")))
                    .findFirst().orElseThrow();
            List<?> fields = (List<?>) search.get("returnFields");
            Map<?, ?> studies = fields.stream().map(Map.class::cast)
                    .filter(field -> "numberOfStudies".equals(field.get("name")))
                    .findFirst().orElseThrow();
            assertEquals(List.of("widgets_facets_counts"), studies.get("index"));
            Map<?, ?> filter = (Map<?, ?>) studies.get("filter");
            assertEquals("aggregation", filter.get("type"));
            assertEquals("study_short_name", filter.get("selectedField"));
            assertNotEquals(true, filter.get("ignoreSelectedField"));
            assertEquals("count_bucket_keys", ((Map<?, ?>) studies.get("result")).get("method"));

            for (String count : List.of("numberOfParticipants", "numberOfDiagnoses",
                    "numberOfTherapies", "numberOfSpecimens")) {
                Map<?, ?> field = fields.stream().map(Map.class::cast)
                        .filter(entry -> count.equals(entry.get("name"))).findFirst().orElseThrow();
                assertFalse(count + " must be counted from participant-level indices, not file documents",
                        ((List<?>) field.get("index")).contains("tab_data_files"));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void dataVolumeSumsFileSizesWithTheFileCountFilters(boolean filtered) throws Exception {
        ESService esService = mock(ESService.class);
        double totalBytes = filtered ? 0 : 3_000_000_000d;
        when(esService.elasticMultiSend(anyList())).thenAnswer(invocation -> {
            List<MultipleRequests> requests = invocation.getArgument(0);
            var volume = requests.stream().filter(r -> "totalDataVolume".equals(r.getName()))
                    .findFirst().orElseThrow();
            var count = requests.stream().filter(r -> "numberOfFiles".equals(r.getName()))
                    .findFirst().orElseThrow();
            var source = volume.getRequest().source();
            assertArrayEquals(new String[]{"tab_data_files"}, volume.getRequest().indices());
            assertEquals(count.getRequest().source().query(), source.query());
            if (filtered) {
                var clauses = ((BoolQueryBuilder) source.query()).filter();
                assertEquals(3, clauses.size());
                assertTrue(clauses.contains(termsQuery("program_short_name", List.of("CTDC"))));
                assertTrue(clauses.contains(termsQuery("specimen_type", List.of("Blood"))));
                assertTrue(clauses.contains(termsQuery("data_file_format", List.of("CSV"))));
            } else {
                assertEquals(matchAllQuery(), source.query());
            }
            var aggregation = (SumAggregationBuilder) source.aggregations().getAggregatorFactories()
                    .iterator().next();
            assertEquals("data_file_size", aggregation.field());

            Sum sum = mock(Sum.class);
            when(sum.getName()).thenReturn(aggregation.getName());
            when(sum.getValue()).thenReturn(totalBytes);
            SearchResponse response = mock(SearchResponse.class);
            when(response.getAggregations()).thenReturn(new Aggregations(List.of(sum)));
            return Map.of(volume.getName(), volume.getTypeMapper().get(response));
        });

        try (InputStream input = ClassLoader.getSystemResourceAsStream("graphql/crdc-ctdc-private-es.graphql")) {
            assertNotNull(input);
            var registry = new SchemaParser().parse(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            var wiring = new PrivateESDataFetcher(esService).buildRuntimeWiring();
            var schema = new SchemaGenerator().makeExecutableSchema(registry, wiring);
            String filters = filtered
                    ? "(program_short_name: [\"CTDC\"], specimen_type: [\"Blood\"], data_file_format: [\"CSV\"])"
                    : "";
            var result = GraphQL.newGraphQL(schema).build()
                    .execute("{ searchParticipants" + filters + " { totalDataVolume } }");
            assertTrue(result.getErrors().toString(), result.getErrors().isEmpty());
            assertEquals(Map.of("searchParticipants", Map.of("totalDataVolume", totalBytes)), result.getData());
        }
    }

    // --- StudyFileOverviewByStudyShortName ---

    @Test
    public void studyFileOverviewByStudyShortName_validQuery_returnsOk() {
        String requestBody = "{\"query\": \"{ StudyFileOverviewByStudyShortName(study_short_name: \\\"TEST\\\") { study_id data_file_name } }\", \"variables\": {}}";
        HttpEntity<String> httpEntity = new HttpEntity<>(requestBody);

        when(bentoGraphQL.getPrivateGraphQL()).thenReturn(graphQL);
        when(config.isAllowGraphQLQuery()).thenReturn(true);
        when(graphQL.execute(any(ExecutionInput.class))).thenReturn(executionResult);
        when(executionResult.toSpecification()).thenReturn(Map.of(
                "data", Map.of("StudyFileOverviewByStudyShortName", List.of(
                        Map.of("study_id", "S001", "data_file_name", "file1.csv")
                ))
        ));

        ResponseEntity<String> response = controller.getPrivateGraphQLResponse(httpEntity);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        verify(graphQL).execute(any(ExecutionInput.class));
    }

    @Test
    public void studyFileOverviewByStudyShortName_queriesDisabled_returnsForbidden() {
        String requestBody = "{\"query\": \"{ StudyFileOverviewByStudyShortName(study_short_name: \\\"TEST\\\") { study_id } }\", \"variables\": {}}";
        HttpEntity<String> httpEntity = new HttpEntity<>(requestBody);

        when(bentoGraphQL.getPrivateGraphQL()).thenReturn(graphQL);
        lenient().when(config.isAllowGraphQLQuery()).thenReturn(false);

        ResponseEntity<String> response = controller.getPrivateGraphQLResponse(httpEntity);

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertNotNull(response.getBody());
        assertTrue(response.getBody().contains("disabled"));
        verify(graphQL, never()).execute(any(ExecutionInput.class));
    }

    @Test
    public void studyFileOverviewByStudyShortName_returnsFileInfoNestedFields() {
        String requestBody = "{\"query\": \"{ StudyFileOverviewByStudyShortName(study_short_name: \\\"TEST\\\") { file_info { data_file_uuid data_file_format } } }\", \"variables\": {}}";
        HttpEntity<String> httpEntity = new HttpEntity<>(requestBody);

        when(bentoGraphQL.getPrivateGraphQL()).thenReturn(graphQL);
        when(config.isAllowGraphQLQuery()).thenReturn(true);
        when(graphQL.execute(any(ExecutionInput.class))).thenReturn(executionResult);
        when(executionResult.toSpecification()).thenReturn(Map.of(
                "data", Map.of("StudyFileOverviewByStudyShortName", List.of(
                        Map.of("file_info", List.of(
                                Map.of("data_file_uuid", "uuid-001", "data_file_format", "CSV")
                        ))
                ))
        ));

        ResponseEntity<String> response = controller.getPrivateGraphQLResponse(httpEntity);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        verify(graphQL).execute(any(ExecutionInput.class));
    }

    @Test
    public void studyFileOverviewByStudyShortName_returnsBiospecimenInfoNestedFields() {
        String requestBody = "{\"query\": \"{ StudyFileOverviewByStudyShortName(study_short_name: \\\"TEST\\\") { biospecimen_info { specimen_record_id } } }\", \"variables\": {}}";
        HttpEntity<String> httpEntity = new HttpEntity<>(requestBody);

        when(bentoGraphQL.getPrivateGraphQL()).thenReturn(graphQL);
        when(config.isAllowGraphQLQuery()).thenReturn(true);
        when(graphQL.execute(any(ExecutionInput.class))).thenReturn(executionResult);
        when(executionResult.toSpecification()).thenReturn(Map.of(
                "data", Map.of("StudyFileOverviewByStudyShortName", List.of(
                        Map.of("biospecimen_info", List.of(
                                Map.of("specimen_record_id", "spec-001")
                        ))
                ))
        ));

        ResponseEntity<String> response = controller.getPrivateGraphQLResponse(httpEntity);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        verify(graphQL).execute(any(ExecutionInput.class));
    }

    // --- numberOfStudyFiles ---

    @Test
    public void numberOfStudyFiles_validQuery_returnsCount() {
        String requestBody = "{\"query\": \"{ numberOfStudyFiles }\", \"variables\": {}}";
        HttpEntity<String> httpEntity = new HttpEntity<>(requestBody);

        when(bentoGraphQL.getPrivateGraphQL()).thenReturn(graphQL);
        when(config.isAllowGraphQLQuery()).thenReturn(true);
        when(graphQL.execute(any(ExecutionInput.class))).thenReturn(executionResult);
        when(executionResult.toSpecification()).thenReturn(Map.of(
                "data", Map.of("numberOfStudyFiles", 42)
        ));

        ResponseEntity<String> response = controller.getPrivateGraphQLResponse(httpEntity);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        verify(graphQL).execute(any(ExecutionInput.class));
    }

    // --- studyFileOverviewCountByDataFileType / Format ---

    @Test
    public void studyFileOverviewCountByDataFileType_validQuery_returnsGroupCounts() {
        String requestBody = "{\"query\": \"{ studyFileOverviewCountByDataFileType { group count } }\", \"variables\": {}}";
        HttpEntity<String> httpEntity = new HttpEntity<>(requestBody);

        when(bentoGraphQL.getPrivateGraphQL()).thenReturn(graphQL);
        when(config.isAllowGraphQLQuery()).thenReturn(true);
        when(graphQL.execute(any(ExecutionInput.class))).thenReturn(executionResult);
        when(executionResult.toSpecification()).thenReturn(Map.of(
                "data", Map.of("studyFileOverviewCountByDataFileType", List.of(
                        Map.of("group", "Clinical", "count", 10),
                        Map.of("group", "Genomic", "count", 5)
                ))
        ));

        ResponseEntity<String> response = controller.getPrivateGraphQLResponse(httpEntity);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        verify(graphQL).execute(any(ExecutionInput.class));
    }

    @Test
    public void studyFileOverviewCountByDataFileFormat_validQuery_returnsGroupCounts() {
        String requestBody = "{\"query\": \"{ studyFileOverviewCountByDataFileFormat { group count } }\", \"variables\": {}}";
        HttpEntity<String> httpEntity = new HttpEntity<>(requestBody);

        when(bentoGraphQL.getPrivateGraphQL()).thenReturn(graphQL);
        when(config.isAllowGraphQLQuery()).thenReturn(true);
        when(graphQL.execute(any(ExecutionInput.class))).thenReturn(executionResult);
        when(executionResult.toSpecification()).thenReturn(Map.of(
                "data", Map.of("studyFileOverviewCountByDataFileFormat", List.of(
                        Map.of("group", "CSV", "count", 8),
                        Map.of("group", "TSV", "count", 3)
                ))
        ));

        ResponseEntity<String> response = controller.getPrivateGraphQLResponse(httpEntity);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        verify(graphQL).execute(any(ExecutionInput.class));
    }

    // --- filterStudyFileOverviewCountByDataFileType / Format ---

    @Test
    public void filterStudyFileOverviewCountByDataFileType_validQuery_returnsFilteredGroupCounts() {
        String requestBody = "{\"query\": \"{ filterStudyFileOverviewCountByDataFileType { group count } }\", \"variables\": {}}";
        HttpEntity<String> httpEntity = new HttpEntity<>(requestBody);

        when(bentoGraphQL.getPrivateGraphQL()).thenReturn(graphQL);
        when(config.isAllowGraphQLQuery()).thenReturn(true);
        when(graphQL.execute(any(ExecutionInput.class))).thenReturn(executionResult);
        when(executionResult.toSpecification()).thenReturn(Map.of(
                "data", Map.of("filterStudyFileOverviewCountByDataFileType", List.of(
                        Map.of("group", "Clinical", "count", 4)
                ))
        ));

        ResponseEntity<String> response = controller.getPrivateGraphQLResponse(httpEntity);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        verify(graphQL).execute(any(ExecutionInput.class));
    }

    @Test
    public void filterStudyFileOverviewCountByDataFileFormat_validQuery_returnsFilteredGroupCounts() {
        String requestBody = "{\"query\": \"{ filterStudyFileOverviewCountByDataFileFormat { group count } }\", \"variables\": {}}";
        HttpEntity<String> httpEntity = new HttpEntity<>(requestBody);

        when(bentoGraphQL.getPrivateGraphQL()).thenReturn(graphQL);
        when(config.isAllowGraphQLQuery()).thenReturn(true);
        when(graphQL.execute(any(ExecutionInput.class))).thenReturn(executionResult);
        when(executionResult.toSpecification()).thenReturn(Map.of(
                "data", Map.of("filterStudyFileOverviewCountByDataFileFormat", List.of(
                        Map.of("group", "CSV", "count", 2)
                ))
        ));

        ResponseEntity<String> response = controller.getPrivateGraphQLResponse(httpEntity);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        verify(graphQL).execute(any(ExecutionInput.class));
    }

    // --- Parameter limit guard ---

    @Test
    public void studyFileOverviewByStudyShortName_parameterListExceedsLimit_returnsBadRequest() {
        java.util.List<String> largeList = new java.util.ArrayList<>();
        for (int i = 0; i < 1001; i++) {
            largeList.add("item" + i);
        }
        String largeListJson = largeList.toString().replace("[", "[\"").replace(", ", "\", \"").replace("]", "\"]");
        String requestBody = "{\"query\": \"{ StudyFileOverviewByStudyShortName(study_short_name: \\\"TEST\\\") { study_id } }\", \"variables\": {\"ids\": " + largeListJson + "}}";
        HttpEntity<String> httpEntity = new HttpEntity<>(requestBody);

        when(bentoGraphQL.getPrivateGraphQL()).thenReturn(graphQL);

        ResponseEntity<String> response = controller.getPrivateGraphQLResponse(httpEntity);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        verify(graphQL, never()).execute(any(ExecutionInput.class));
    }
}
