package gov.nih.nci.bento;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Ticket acceptance figures (CTDC-2332/2333/2335) against a reindexed backend.
 * Run with: mvn test -Dtest=TherapyAcceptanceIntegrationTest -Dtherapy.acceptance.graphql.url=http://localhost:8080/v1/graphql/
 */
class TherapyAcceptanceIntegrationTest {
    private static final String TICKET_ARGS =
            "study_short_name: [\"CMB\"] therapy_name: [\"Lenalidomide\"] best_response_to_therapy: [\"Complete Response\"]";
    private final Gson gson = new Gson();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private String url;

    @BeforeEach
    void requireBackend() {
        url = System.getProperty("therapy.acceptance.graphql.url");
        assumeTrue(url != null, "Requires a backend whose indices were rebuilt from the current projections");
    }

    @Test
    void ticketFiltersReturnTheSameThirtyThreeParticipantsOnEveryTab() throws Exception {
        JsonObject data = query("""
                {
                  therapyOverview(%1$s first: 10000) { participant_id }
                  participantOverview(%1$s first: 10000) { participant_id }
                  biospecimenOverview(%1$s first: 10000) { participant_id }
                  searchParticipants(%1$s) {
                    numberOfParticipants numberOfSpecimens numberOfFiles numberOfTherapies numberOfTherapyByDose
                  }
                }
                """.formatted(TICKET_ARGS));

        JsonArray therapyRows = data.getAsJsonArray("therapyOverview");
        Set<String> therapyParticipants = participants(therapyRows);
        assertEquals(92, therapyRows.size());
        assertEquals(33, therapyParticipants.size());
        assertEquals(therapyParticipants, participants(data.getAsJsonArray("participantOverview")),
                "Participants tab must contain exactly the therapy tab participants");
        assertTrue(therapyParticipants.containsAll(participants(data.getAsJsonArray("biospecimenOverview"))));
        assertFalse(therapyParticipants.contains("MSB-00902"),
                "Complete Response belongs to a different therapy than Lenalidomide for MSB-00902");

        JsonObject counts = data.getAsJsonObject("searchParticipants");
        assertEquals(33, counts.get("numberOfParticipants").getAsInt());
        assertEquals(343, counts.get("numberOfSpecimens").getAsInt());
        assertEquals(65, counts.get("numberOfFiles").getAsInt());
        assertEquals(2, counts.get("numberOfTherapies").getAsInt());
        assertEquals(92, counts.get("numberOfTherapyByDose").getAsInt());
    }

    @Test
    void dashboardChartsUseTheSameTherapyMatchedParticipantsAsTheTabs() throws Exception {
        JsonObject search = query("""
                {
                  searchParticipants(%s) {
                    participantCountBySex { group subjects }
                    diagnosesAndStageOfDiseases { program caseSize }
                    timepointsAndBiospecimensTypes { program caseSize }
                    dataFileCountByDataFileType { group subjects }
                  }
                }
                """.formatted(TICKET_ARGS)).getAsJsonObject("searchParticipants");

        JsonArray sex = search.getAsJsonArray("participantCountBySex");
        Map<String, Integer> sexCounts = StreamSupport.stream(sex.spliterator(), false)
                .map(JsonElement::getAsJsonObject)
                .collect(Collectors.toMap(bucket -> bucket.get("group").getAsString(),
                        bucket -> bucket.get("subjects").getAsInt()));
        assertEquals(Map.of("Male", 17, "Female", 16), sexCounts);
        assertEquals(33, sum(search.getAsJsonArray("diagnosesAndStageOfDiseases"), "caseSize"));
        assertEquals(343, sum(search.getAsJsonArray("timepointsAndBiospecimensTypes"), "caseSize"));
        assertEquals(65, sum(search.getAsJsonArray("dataFileCountByDataFileType"), "subjects"));
    }

    @Test
    void wrongTherapyResponseDoesNotPopulateDashboardCharts() throws Exception {
        String participantFilters = "participant_id: [\"MSB-00902\"] " + TICKET_ARGS;
        JsonObject data = query("""
                {
                  therapyOverview(%1$s first: 100) { participant_id }
                  participantOverview(%1$s first: 100) { participant_id }
                  biospecimenOverview(%1$s first: 100) { participant_id }
                  searchParticipants(%1$s) {
                    numberOfParticipants numberOfSpecimens numberOfFiles
                    participantCountBySex { group subjects }
                    diagnosesAndStageOfDiseases { program caseSize }
                    timepointsAndBiospecimensTypes { program caseSize }
                    dataFileCountByDataFileType { group subjects }
                  }
                }
                """.formatted(participantFilters));
        assertEquals(0, data.getAsJsonArray("therapyOverview").size());
        assertEquals(0, data.getAsJsonArray("participantOverview").size());
        assertEquals(0, data.getAsJsonArray("biospecimenOverview").size());
        JsonObject search = data.getAsJsonObject("searchParticipants");
        assertEquals(0, search.get("numberOfParticipants").getAsInt());
        assertEquals(0, search.get("numberOfSpecimens").getAsInt());
        assertEquals(0, search.get("numberOfFiles").getAsInt());
        assertEquals(0, search.getAsJsonArray("participantCountBySex").size());
        assertEquals(0, search.getAsJsonArray("diagnosesAndStageOfDiseases").size());
        assertEquals(0, search.getAsJsonArray("timepointsAndBiospecimensTypes").size());
        assertEquals(0, search.getAsJsonArray("dataFileCountByDataFileType").size());
    }

    @Test
    void therapyTotalsCountGroupedRows() throws Exception {
        JsonObject all = query("{ searchParticipants { numberOfTherapyByDose } }");
        assertEquals(6895, all.getAsJsonObject("searchParticipants").get("numberOfTherapyByDose").getAsInt());

        JsonObject one = query("""
                {
                  therapyOverview(participant_id: ["MSB-00047"] first: 100) { participant_id dose_records }
                  searchParticipants(participant_id: ["MSB-00047"]) { numberOfTherapyByDose }
                }
                """);
        JsonArray rows = one.getAsJsonArray("therapyOverview");
        assertEquals(5, rows.size());
        assertEquals(5, one.getAsJsonObject("searchParticipants").get("numberOfTherapyByDose").getAsInt());
        int sourceRecords = StreamSupport.stream(rows.spliterator(), false)
                .mapToInt(row -> row.getAsJsonObject().get("dose_records").getAsInt()).sum();
        assertEquals(6, sourceRecords, "dose_records keeps the merged source-record count");
    }

    @Test
    void uniqueTherapyCountCountsOrderInsensitiveCombinations() throws Exception {
        JsonObject study = query("""
                { searchParticipants(study_short_name: ["CMB"]) { numberOfTherapies } }
                """).getAsJsonObject("searchParticipants");
        assertEquals(238, study.get("numberOfTherapies").getAsInt());

        JsonObject bortezomib = query("""
                { searchParticipants(therapy_name: ["Bortezomib"]) { numberOfTherapies } }
                """).getAsJsonObject("searchParticipants");
        assertEquals(4, bortezomib.get("numberOfTherapies").getAsInt());
    }

    @Test
    void courseNumbersSortNumericallyAndRemainOrderedAcrossPages() throws Exception {
        JsonArray allRows = query("""
                { therapyOverview(order_by: "course_number", sort_direction: "ASC", first: 10000) {
                    course_number
                  } }
                """).getAsJsonArray("therapyOverview");
        List<String> allCourses = values(allRows, "course_number");
        List<Double> numericCourses = allCourses.stream().map(TherapyAcceptanceIntegrationTest::numericValue)
                .filter(java.util.Objects::nonNull).toList();
        assertEquals(numericCourses.stream().sorted().toList(), numericCourses);
        int courseTwo = firstIndexOfCourse(allCourses, 2.0);
        int courseTwelve = firstIndexOfCourse(allCourses, 12.0);
        assertNotEquals(-1, courseTwo);
        assertNotEquals(-1, courseTwelve);
        assertTrue(courseTwo < courseTwelve,
                "Numeric course ordering should place course 2 before course 12");

        JsonArray descendingRows = query("""
                { therapyOverview(order_by: "course_number", sort_direction: "DESC", first: 10000) {
                    course_number
                  } }
                """).getAsJsonArray("therapyOverview");
        List<String> descendingCourses = values(descendingRows, "course_number");
        List<Double> descendingNumericCourses = descendingCourses.stream()
                .map(TherapyAcceptanceIntegrationTest::numericValue)
                .filter(java.util.Objects::nonNull).toList();
        assertEquals(descendingNumericCourses.stream().sorted(java.util.Comparator.reverseOrder()).toList(),
                descendingNumericCourses);
        int descendingCourseTwelve = firstIndexOfCourse(descendingCourses, 12.0);
        int descendingCourseTwo = firstIndexOfCourse(descendingCourses, 2.0);
        assertNotEquals(-1, descendingCourseTwelve);
        assertNotEquals(-1, descendingCourseTwo);
        assertTrue(descendingCourseTwelve < descendingCourseTwo,
                "Numeric course ordering should place course 12 before course 2 descending");

        List<String> pagedCourses = new ArrayList<>();
        for (int offset = 0; offset < allCourses.size(); offset += 1000) {
            JsonArray page = query("""
                    { therapyOverview(order_by: "course_number", sort_direction: "ASC", first: 1000, offset: %d) {
                        course_number
                      } }
                    """.formatted(offset)).getAsJsonArray("therapyOverview");
            pagedCourses.addAll(values(page, "course_number"));
        }
        assertEquals(allCourses, pagedCourses, "Pagination must retain the numeric sort order");
    }

    @Test
    void therapyPagesReturnEachGroupedRowExactlyOnce() throws Exception {
        java.util.List<String> seen = new java.util.ArrayList<>();
        for (int offset = 0; offset < 6; offset += 2) {
            JsonArray page = query("""
                    { therapyOverview(participant_id: ["MSB-00047"] first: 2 offset: %d) { therapy_record_id } }
                    """.formatted(offset)).getAsJsonArray("therapyOverview");
            page.forEach(row -> {
                java.util.List<String> ids = new java.util.ArrayList<>();
                row.getAsJsonObject().getAsJsonArray("therapy_record_id").forEach(id -> ids.add(id.getAsString()));
                java.util.Collections.sort(ids);
                seen.add(String.join("|", ids));
            });
        }
        assertEquals(5, seen.size(), "Pages of 2 must cover the 5 grouped rows");
        assertEquals(5, new HashSet<>(seen).size(), "No grouped row may repeat or be skipped across pages: " + seen);
    }

    @Test
    void selectingBortezomibIncludesCommaCombinations() throws Exception {
        JsonObject data = query("""
                {
                  therapyOverview(therapy_name: ["Bortezomib"] first: 10000) { participant_id therapy_name }
                  searchParticipants(therapy_name: ["Bortezomib"]) { numberOfTherapyByDose numberOfParticipants }
                }
                """);
        JsonArray rows = data.getAsJsonArray("therapyOverview");
        Set<String> participants = participants(rows);
        assertEquals(460, rows.size());
        assertEquals(212, participants.size());
        assertTrue(participants.contains("MSB-03226"));
        assertTrue(StreamSupport.stream(rows.spliterator(), false)
                        .anyMatch(row -> row.getAsJsonObject().get("therapy_name").getAsString().contains(",")),
                "Combination names must still be displayed as submitted");
        JsonObject counts = data.getAsJsonObject("searchParticipants");
        assertEquals(460, counts.get("numberOfTherapyByDose").getAsInt());
        assertEquals(212, counts.get("numberOfParticipants").getAsInt());
    }

    @Test
    void therapyFacetSplitsPipedAndCommaNames() throws Exception {
        JsonArray buckets = query("{ searchParticipants { therapyCountByTherapy { group subjects } } }")
                .getAsJsonObject("searchParticipants").getAsJsonArray("therapyCountByTherapy");
        Map<String, Integer> counts = StreamSupport.stream(buckets.spliterator(), false)
                .map(JsonElement::getAsJsonObject)
                .collect(Collectors.toMap(b -> b.get("group").getAsString(), b -> b.get("subjects").getAsInt()));
        assertEquals(199, counts.size());
        assertTrue(counts.keySet().stream().noneMatch(group -> group.contains("|")), "Piped names must be split");
        assertTrue(counts.keySet().stream().noneMatch(group -> group.contains(",")), "Comma names must be split");
        assertEquals(460, counts.get("Bortezomib"));
    }

    private Set<String> participants(JsonArray rows) {
        Set<String> ids = new HashSet<>();
        rows.forEach(row -> ids.add(row.getAsJsonObject().get("participant_id").getAsString()));
        return ids;
    }

    private List<String> values(JsonArray rows, String field) {
        return StreamSupport.stream(rows.spliterator(), false)
                .map(row -> row.getAsJsonObject().get(field).getAsString())
                .toList();
    }

    private static Double numericValue(String value) {
        try {
            return Double.valueOf(value);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static int firstIndexOfCourse(List<String> courses, double target) {
        for (int i = 0; i < courses.size(); i++) {
            Double value = numericValue(courses.get(i));
            if (value != null && Double.compare(value, target) == 0) return i;
        }
        return -1;
    }

    private static int sum(JsonArray rows, String countField) {
        return StreamSupport.stream(rows.spliterator(), false)
                .mapToInt(row -> row.getAsJsonObject().get(countField).getAsInt()).sum();
    }

    private JsonObject query(String graphql) throws Exception {
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(2))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(Map.of("query", graphql, "variables", Map.of()))))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        JsonObject body = gson.fromJson(response.body(), JsonObject.class);
        assertFalse(body.has("errors") && !body.getAsJsonArray("errors").isEmpty(), () -> body.get("errors").toString());
        return body.getAsJsonObject("data");
    }
}
