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
import java.util.HashSet;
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
                    numberOfParticipants numberOfSpecimens numberOfFiles numberOfTherapyByDose
                  }
                }
                """.formatted(TICKET_ARGS));

        JsonArray therapyRows = data.getAsJsonArray("therapyOverview");
        Set<String> therapyParticipants = participants(therapyRows);
        assertEquals(91, therapyRows.size());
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
        assertEquals(91, counts.get("numberOfTherapyByDose").getAsInt());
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
    void selectingBortezomibMatchesOnlyItsOwnRowsBecauseNamesSplitOnPipesOnly() throws Exception {
        JsonObject data = query("""
                {
                  therapyOverview(therapy_name: ["Bortezomib"] first: 10000) { participant_id therapy_name }
                  searchParticipants(therapy_name: ["Bortezomib"]) { numberOfTherapyByDose numberOfParticipants }
                }
                """);
        JsonArray rows = data.getAsJsonArray("therapyOverview");
        Set<String> participants = participants(rows);
        assertEquals(456, rows.size());
        assertEquals(208, participants.size());
        assertFalse(participants.contains("MSB-03226"), "Comma-joined combinations are not split");
        assertTrue(StreamSupport.stream(rows.spliterator(), false)
                        .allMatch(row -> row.getAsJsonObject().get("therapy_name").getAsString().equals("Bortezomib")),
                "Only rows submitted as Bortezomib match");
        JsonObject counts = data.getAsJsonObject("searchParticipants");
        assertEquals(456, counts.get("numberOfTherapyByDose").getAsInt());
        assertEquals(208, counts.get("numberOfParticipants").getAsInt());
    }

    @Test
    void therapyFacetSplitsPipedNamesAndKeepsCommaCombinationsWhole() throws Exception {
        JsonArray buckets = query("{ searchParticipants { therapyCountByTherapy { group subjects } } }")
                .getAsJsonObject("searchParticipants").getAsJsonArray("therapyCountByTherapy");
        Map<String, Integer> counts = StreamSupport.stream(buckets.spliterator(), false)
                .map(JsonElement::getAsJsonObject)
                .collect(Collectors.toMap(b -> b.get("group").getAsString(), b -> b.get("subjects").getAsInt()));
        assertEquals(250, counts.size());
        assertTrue(counts.keySet().stream().noneMatch(group -> group.contains("|")), "Piped names must be split");
        assertTrue(counts.keySet().stream().anyMatch(group -> group.contains(",")), "Comma combinations stay whole");
        assertEquals(456, counts.get("Bortezomib"));
    }

    private Set<String> participants(JsonArray rows) {
        Set<String> ids = new HashSet<>();
        rows.forEach(row -> ids.add(row.getAsJsonObject().get("participant_id").getAsString()));
        return ids;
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
