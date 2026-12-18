package gov.nih.nci.bento.service;

import gov.nih.nci.bento.constants.Const;
import gov.nih.nci.bento.model.search.MultipleRequests;
import gov.nih.nci.bento.model.search.filter.FilterParam;
import gov.nih.nci.bento.model.search.filter.PaginationFilter;
import gov.nih.nci.bento.model.search.mapper.TypeMapperImpl;
import org.apache.lucene.search.TotalHits;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.opensearch.action.search.*;
import org.opensearch.client.RestClient;
import org.opensearch.client.RestHighLevelClient;
import org.opensearch.core.common.bytes.BytesArray;
import org.opensearch.index.query.QueryBuilders;
import org.opensearch.search.SearchHit;
import org.opensearch.search.SearchHits;
import org.opensearch.search.aggregations.AggregationBuilders;
import org.opensearch.search.aggregations.Aggregations;
import org.opensearch.search.aggregations.metrics.Sum;
import org.opensearch.search.builder.SearchSourceBuilder;
import org.opensearch.search.sort.FieldSortBuilder;
import org.opensearch.search.sort.SortOrder;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ESServicePaginationTest {
    private RestHighLevelClient client;
    private ESService service;

    @BeforeEach
    void setup() {
        client = mock(RestHighLevelClient.class);
        service = new ESService(client, mock(RestClient.class));
    }

    private SearchResponse response(int start, int count, String scrollId) {
        return response(start, count, scrollId, 32017);
    }

    private SearchResponse response(int start, int count, String scrollId, long totalHits) {
        SearchHit[] hits = IntStream.range(start, start + count).mapToObj(i ->
                new SearchHit(i, "file-" + i, Map.of(), Map.of())
                        .sourceRef(new BytesArray("{\"data_file_uuid\":\"file-" + i + "\"}")))
                .toArray(SearchHit[]::new);
        SearchResponseSections sections = new SearchResponseSections(
                new SearchHits(hits, new TotalHits(totalHits, TotalHits.Relation.EQUAL_TO), Float.NaN),
                null, null, false, false, null, 1);
        return new SearchResponse(sections, scrollId, 1, 1, 0, 1,
                ShardSearchFailure.EMPTY_ARRAY, SearchResponse.Clusters.EMPTY);
    }

    private MultipleRequests request(String name, int offset, int size) {
        return MultipleRequests.builder().name(name)
                .request(new SearchRequest("tab_data_files").source(new SearchSourceBuilder()
                        .query(QueryBuilders.termQuery("study_short_name", "CMB"))
                        .sort("data_file_name", SortOrder.ASC).sort("data_file_uuid", SortOrder.ASC)
                        .fetchSource(new String[]{"data_file_uuid"}, null).from(offset).size(size)))
                .typeMapper(new TypeMapperImpl().getList(Set.of("data_file_uuid"))).build();
    }

    private List<String> read(int offset, int size) throws IOException {
        Map<String, List<Map<String, Object>>> results = service.elasticMultiSend(List.of(request("files", offset, size)));
        return results.get("files").stream().map(row -> (String) row.get("data_file_uuid")).toList();
    }

    @Test
    void keepsTheLastShallowPageInMultiSearch() throws Exception {
        when(client.msearch(any(), any())).thenReturn(new MultiSearchResponse(
                new MultiSearchResponse.Item[]{new MultiSearchResponse.Item(response(9900, 100, null), null)}, 1));
        assertEquals("file-9900", read(9900, 100).getFirst());
        verify(client, never()).search(any(SearchRequest.class), any());
        verify(client, never()).scroll(any(), any());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10000, 10001, Integer.MAX_VALUE})
    void returnsZeroRequestedRowsWithoutStartingAScroll(int offset) throws Exception {
        when(client.msearch(any(), any())).thenAnswer(invocation -> {
            MultiSearchRequest outgoing = invocation.getArgument(0);
            SearchSourceBuilder source = outgoing.requests().getFirst().source();
            // Model OpenSearch's result-window check, which also applies when size is zero.
            if ((long) source.from() + source.size() > Const.ES_UNITS.MAX_SIZE) {
                throw new IOException("Result window is too large");
            }
            return new MultiSearchResponse(
                    new MultiSearchResponse.Item[]{new MultiSearchResponse.Item(response(0, 0, null), null)}, 1);
        });
        MultipleRequests original = request("files", offset, 0);

        Map<String, List<Map<String, Object>>> results = service.elasticMultiSend(List.of(original));

        assertTrue(results.get("files").isEmpty());
        verify(client).msearch(argThat(r -> r.requests().getFirst().source().from() == 0
                && r.requests().getFirst().source().size() == 0), any());
        assertEquals(offset, original.getRequest().source().from());
        assertEquals(0, original.getRequest().source().size());
        verify(client, never()).search(any(SearchRequest.class), any());
        verify(client, never()).scroll(any(), any());
        verify(client, never()).clearScroll(any(), any());
    }

    @Test
    void preservesAggregationsAndCountsForZeroSizeRequests() throws Exception {
        SearchRequest original = request("files", 10001, 0).getRequest();
        original.routing("study-route").preference("_local").allowPartialSearchResults(false);
        original.source().trackTotalHits(true).aggregation(
                AggregationBuilders.sum(Const.ES_PARAMS.TERMS_AGGS).field("data_file_size"));
        String originalBody = original.source().toString();
        TypeMapperImpl mapper = new TypeMapperImpl();
        MultipleRequests sums = MultipleRequests.builder().name("sum").request(original)
                .typeMapper(mapper.getSumAggregate()).build();
        MultipleRequests counts = MultipleRequests.builder().name("count").request(original)
                .typeMapper(mapper.getIntTotal()).build();

        Sum sum = mock(Sum.class);
        when(sum.getName()).thenReturn(Const.ES_PARAMS.TERMS_AGGS);
        when(sum.getValue()).thenReturn(12345.0);
        SearchResponse response = mock(SearchResponse.class);
        when(response.getAggregations()).thenReturn(new Aggregations(List.of(sum)));
        when(response.getHits()).thenReturn(new SearchHits(new SearchHit[0],
                new TotalHits(57487, TotalHits.Relation.EQUAL_TO), Float.NaN));
        when(client.msearch(any(), any())).thenReturn(new MultiSearchResponse(
                new MultiSearchResponse.Item[]{new MultiSearchResponse.Item(response, null),
                        new MultiSearchResponse.Item(response, null)}, 1));

        Map<String, Object> results = service.elasticMultiSend(List.of(sums, counts));

        assertEquals(12345.0f, results.get("sum"));
        assertEquals(57487L, results.get("count"));
        ArgumentCaptor<MultiSearchRequest> sent = ArgumentCaptor.forClass(MultiSearchRequest.class);
        verify(client).msearch(sent.capture(), any());
        assertEquals(2, sent.getValue().requests().size());
        for (SearchRequest search : sent.getValue().requests()) {
            assertNotSame(original, search);
            assertNotSame(original.source(), search.source());
            assertEquals(0, search.source().from());
            assertEquals(0, search.source().size());
            assertEquals(original.source().query(), search.source().query());
            assertEquals(original.source().sorts(), search.source().sorts());
            assertEquals(original.source().fetchSource(), search.source().fetchSource());
            assertEquals(original.source().aggregations().toString(), search.source().aggregations().toString());
            assertEquals(original.source().trackTotalHitsUpTo(), search.source().trackTotalHitsUpTo());
            assertArrayEquals(original.indices(), search.indices());
            assertEquals(original.routing(), search.routing());
            assertEquals(original.preference(), search.preference());
            assertEquals(original.allowPartialSearchResults(), search.allowPartialSearchResults());
        }
        assertEquals(originalBody, original.source().toString());
        assertSame(original, sums.getRequest());
        assertSame(original, counts.getRequest());
        verify(client, never()).search(any(SearchRequest.class), any());
        verify(client, never()).scroll(any(), any());
        verify(client, never()).clearScroll(any(), any());
    }

    @Test
    void returnsTheNextPageAndPreservesQuerySortAndSourceSelection() throws Exception {
        when(client.search(any(SearchRequest.class), any())).thenReturn(response(0, 10000, "first"));
        when(client.scroll(any(), any())).thenReturn(response(10000, 10000, "second"));
        MultipleRequests original = request("files", 10000, 100);
        Map<String, List<Map<String, Object>>> results = service.elasticMultiSend(List.of(original));
        assertEquals(100, results.get("files").size());
        assertEquals("file-10000", results.get("files").getFirst().get("data_file_uuid"));
        assertEquals("file-10099", results.get("files").getLast().get("data_file_uuid"));
        verify(client).search(argThat((SearchRequest r) -> r.source().from() == 0
                && r.source().size() == 10000 && r.source().query().equals(original.getRequest().source().query())
                && r.source().sorts().equals(original.getRequest().source().sorts())
                && r.source().fetchSource().equals(original.getRequest().source().fetchSource())), any());
        assertEquals(10000, original.getRequest().source().from());
        assertEquals(100, original.getRequest().source().size());
        verify(client).clearScroll(argThat(r -> r.getScrollIds().equals(List.of("second"))), any());
    }

    @Test
    void handlesAPageCrossingTheWindowAtANonAlignedOffset() throws Exception {
        when(client.search(any(SearchRequest.class), any())).thenReturn(response(0, 10000, "first"));
        when(client.scroll(any(), any())).thenReturn(response(10000, 10000, "second"));
        List<String> ids = read(9950, 200);
        assertEquals(IntStream.range(9950, 10150).mapToObj(i -> "file-" + i).toList(), ids);
    }

    @Test
    void combinesMoreThanOneBatchForLargeExports() throws Exception {
        when(client.search(any(SearchRequest.class), any())).thenReturn(response(0, 10000, "first"));
        when(client.scroll(any(), any())).thenReturn(response(10000, 10000, "second"), response(20000, 10000, "third"));
        List<String> ids = read(9750, 15000);
        assertEquals(15000, ids.size());
        assertEquals(15000, new HashSet<>(ids).size());
        assertEquals("file-9750", ids.getFirst());
        assertEquals("file-24749", ids.getLast());
        verify(client).clearScroll(argThat(r -> r.getScrollIds().equals(List.of("third"))), any());
    }

    @Test
    void returnsEveryRecordAtTheApplicationCapAndClearsTheFinalScroll() throws Exception {
        // Mocked correctness coverage at the configured cap; this is not a load test.
        int limit = Const.ES_UNITS.MAX_PAGE_SIZE;
        int batchSize = Const.ES_UNITS.MAX_SIZE;
        when(client.search(any(SearchRequest.class), any()))
                .thenReturn(response(0, Math.min(batchSize, limit), "batch-0", limit));
        AtomicInteger nextOffset = new AtomicInteger(batchSize);
        when(client.scroll(any(), any())).thenAnswer(invocation -> {
            int start = nextOffset.getAndAdd(batchSize);
            int count = Math.max(0, Math.min(batchSize, limit - start));
            return response(start, count, "batch-" + start, limit);
        });

        List<String> ids = read(0, limit);

        assertEquals(limit, ids.size());
        assertEquals(IntStream.range(0, limit).mapToObj(i -> "file-" + i).toList(), ids);
        int dataBatches = (limit + batchSize - 1) / batchSize;
        verify(client).search(argThat((SearchRequest r) -> r.source().from() == 0
                && r.source().size() == batchSize), any());
        verify(client, times(dataBatches - 1)).scroll(any(), any());
        String finalScrollId = "batch-" + ((dataBatches - 1) * batchSize);
        verify(client).clearScroll(argThat(r -> r.getScrollIds().equals(List.of(finalScrollId))), any());
        verify(client, never()).msearch(any(), any());
    }

    @Test
    void returnsThePartialFinalPageAndAnEmptyPagePastTheEnd() throws Exception {
        when(client.search(any(SearchRequest.class), any())).thenReturn(response(0, 10000, "first"));
        when(client.scroll(any(), any())).thenReturn(response(10000, 17, "last"), response(10017, 0, "empty"));
        assertEquals(17, read(10000, 100).size());
        when(client.scroll(any(), any())).thenReturn(response(10000, 17, "last"), response(10017, 0, "empty"));
        assertTrue(read(10100, 100).isEmpty());
    }

    @Test
    void routesMaximumIntegerOffsetToScrollWithoutOverflow() throws Exception {
        when(client.search(any(SearchRequest.class), any())).thenReturn(response(0, 0, "empty", 0));

        assertTrue(read(Integer.MAX_VALUE, 100).isEmpty());

        verify(client).search(any(SearchRequest.class), any());
        verify(client, never()).msearch(any(), any());
        verify(client, never()).scroll(any(), any());
        verify(client).clearScroll(argThat(r -> r.getScrollIds().equals(List.of("empty"))), any());
    }

    @Test
    void mapsMixedShallowAndDeepRequestsToTheirOwnNames() throws Exception {
        when(client.msearch(any(), any())).thenReturn(new MultiSearchResponse(
                new MultiSearchResponse.Item[]{new MultiSearchResponse.Item(response(0, 1, null), null)}, 1));
        when(client.search(any(SearchRequest.class), any())).thenReturn(response(0, 10000, "first"));
        when(client.scroll(any(), any())).thenReturn(response(10000, 10000, "second"));
        Map<String, List<Map<String, Object>>> result = service.elasticMultiSend(List.of(
                request("deep", 10000, 1), request("shallow", 0, 1)));
        assertEquals("file-10000", result.get("deep").getFirst().get("data_file_uuid"));
        assertEquals("file-0", result.get("shallow").getFirst().get("data_file_uuid"));
    }

    @Test
    void clearsTheScrollIfFetchingTheNextBatchFails() throws Exception {
        when(client.search(any(SearchRequest.class), any())).thenReturn(response(0, 10000, "first"));
        when(client.scroll(any(), any())).thenThrow(new IOException("batch failed"));
        when(client.clearScroll(any(), any())).thenThrow(new IOException("cleanup failed"));
        IOException failure = assertThrows(IOException.class, () -> read(10000, 100));
        assertTrue(failure.getMessage().contains("batch failed"));
        verify(client).clearScroll(argThat(r -> r.getScrollIds().equals(List.of("first"))), any());
    }

    @Test
    void reportsMultiSearchFailuresInsteadOfDereferencingNull() throws Exception {
        when(client.msearch(any(), any())).thenReturn(new MultiSearchResponse(
                new MultiSearchResponse.Item[]{new MultiSearchResponse.Item(null, new IOException("query failed"))}, 1));
        IOException error = assertThrows(IOException.class, () -> read(0, 100));
        assertTrue(error.getMessage().contains("files"));
        assertTrue(error.getMessage().contains("query failed"));
    }

    @Test
    void rejectsTimedOutResponsesInsteadOfReturningIncompleteExports() throws Exception {
        SearchResponse partial = mock(SearchResponse.class);
        when(partial.getScrollId()).thenReturn("partial");
        when(partial.isTimedOut()).thenReturn(true);
        when(client.search(any(SearchRequest.class), any())).thenReturn(partial);
        assertThrows(IOException.class, () -> read(10000, 100));
        verify(client).clearScroll(argThat(r -> r.getScrollIds().equals(List.of("partial"))), any());
    }

    @Test
    void rejectsFailedShardsAndClearsTheLatestScroll() throws Exception {
        SearchResponse partial = mock(SearchResponse.class);
        when(partial.getScrollId()).thenReturn("failed-shard");
        when(partial.getFailedShards()).thenReturn(1);
        when(client.search(any(SearchRequest.class), any())).thenReturn(response(0, 10000, "first"));
        when(client.scroll(any(), any())).thenReturn(partial);

        IOException failure = assertThrows(IOException.class, () -> read(0, 15000));

        assertTrue(failure.getMessage().contains("incomplete search response"));
        verify(client).scroll(any(), any());
        verify(client).clearScroll(argThat(r -> r.getScrollIds().equals(List.of("failed-shard"))), any());
    }

    @Test
    void rejectsEarlyTerminationAndClearsTheLatestScroll() throws Exception {
        SearchResponse partial = mock(SearchResponse.class);
        when(partial.getScrollId()).thenReturn("terminated-early");
        when(partial.isTerminatedEarly()).thenReturn(true);
        when(client.search(any(SearchRequest.class), any())).thenReturn(response(0, 10000, "first"));
        when(client.scroll(any(), any())).thenReturn(partial);

        IOException failure = assertThrows(IOException.class, () -> read(0, 15000));

        assertTrue(failure.getMessage().contains("incomplete search response"));
        verify(client).scroll(any(), any());
        verify(client).clearScroll(argThat(r -> r.getScrollIds().equals(List.of("terminated-early"))), any());
    }

    @Test
    void rejectsRequestsAboveTheApplicationCapBeforeAccessingOpenSearch() {
        assertThrows(IOException.class, () -> read(0, Const.ES_UNITS.MAX_PAGE_SIZE + 1));
        verifyNoInteractions(client);
    }

    @Test
    void acceptsLargerFirstValuesWithoutChangingTheAggregationWindow() {
        FilterParam param = FilterParam.builder().args(Map.of("first", 60000, "offset", 10000))
                .defaultSortField("data_file_name").secondSortField("data_file_uuid").build();
        SearchSourceBuilder source = new PaginationFilter(param).getSourceFilter();
        assertEquals(60000, source.size());
        assertEquals(10000, source.from());
        assertEquals(2, source.sorts().size());
        assertEquals(10000, Const.ES_UNITS.MAX_SIZE);
        assertThrows(IllegalArgumentException.class, () -> FilterParam.builder().args(Map.of("first", 200001)).build());
        assertThrows(IllegalArgumentException.class, () -> FilterParam.builder().args(Map.of("first", -1)).build());
        assertThrows(IllegalArgumentException.class, () -> FilterParam.builder().args(Map.of("offset", -1)).build());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "data_file_name"})
    void omitsAbsentBlankOrDuplicateSecondarySort(String secondaryField) {
        FilterParam param = FilterParam.builder().args(Map.of("first", 100, "offset", 0))
                .defaultSortField("data_file_name").secondSortField(secondaryField).build();

        SearchSourceBuilder source = new PaginationFilter(param).getSourceFilter();

        assertEquals(1, source.sorts().size());
        FieldSortBuilder primarySort = assertInstanceOf(FieldSortBuilder.class, source.sorts().getFirst());
        assertEquals("data_file_name", primarySort.getFieldName());
    }

    @ParameterizedTest
    @EnumSource(SortOrder.class)
    void preservesPrimarySortAndUsesItsDirectionForSecondarySort(SortOrder direction) {
        FilterParam param = FilterParam.builder()
                .args(Map.of("first", 100, "offset", 0, "sort_direction", direction.name()))
                .defaultSortField("data_file_name").secondSortField("data_file_uuid").build();

        SearchSourceBuilder source = new PaginationFilter(param).getSourceFilter();

        assertEquals(2, source.sorts().size());
        FieldSortBuilder primarySort = assertInstanceOf(FieldSortBuilder.class, source.sorts().getFirst());
        FieldSortBuilder secondarySort = assertInstanceOf(FieldSortBuilder.class, source.sorts().get(1));
        assertEquals("data_file_name", primarySort.getFieldName());
        assertEquals("data_file_uuid", secondarySort.getFieldName());
        assertEquals(direction, primarySort.order());
        assertEquals(direction, secondarySort.order());
    }
}
