package dev.chargeflow.api.web;

import dev.chargeflow.api.model.AnomalyView;
import dev.chargeflow.api.model.PageResponse;
import dev.chargeflow.api.model.SessionView;
import dev.chargeflow.api.model.StationView;
import dev.chargeflow.api.query.AnomalyQueries;
import dev.chargeflow.api.query.CdrQueries;
import dev.chargeflow.api.query.SessionQueries;
import dev.chargeflow.api.query.StationReader;
import dev.chargeflow.api.query.StatsQueries;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Request parsing, validation and error shapes, with the data access mocked. */
@WebMvcTest
class ApiControllersTest {

    @Autowired
    MockMvc mvc;

    @MockitoBean
    StationReader stations;
    @MockitoBean
    SessionQueries sessions;
    @MockitoBean
    CdrQueries cdrs;
    @MockitoBean
    AnomalyQueries anomalies;
    @MockitoBean
    StatsQueries stats;

    private static StationView station(String id) {
        return new StationView(id, true, "AVAILABLE", null, null, null, null, null, null, null, null, List.of());
    }

    @Test
    void sessionsPassFiltersAndPagingToTheQuery() throws Exception {
        var view = new SessionView(UUID.randomUUID(), "CF-001", 7, 1, "CARD-1", "COMPLETED",
                Instant.parse("2026-03-01T10:00:00Z"), Instant.parse("2026-03-01T10:30:00Z"), 1000L, 2000L, 1000L);
        when(sessions.find(eq("CF-001"), eq(Instant.parse("2026-03-01T00:00:00Z")),
                eq(Instant.parse("2026-03-02T00:00:00Z")), eq(2), eq(5)))
                .thenReturn(PageResponse.of(List.of(view), 2, 5, 11));

        mvc.perform(get("/api/sessions").param("stationId", "CF-001").param("from", "2026-03-01T00:00:00Z")
                        .param("to", "2026-03-02T00:00:00Z").param("page", "2").param("size", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].stationId").value("CF-001"))
                .andExpect(jsonPath("$.items[0].energyWh").value(1000))
                .andExpect(jsonPath("$.items[0].startedAt").value("2026-03-01T10:00:00Z"))
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.size").value(5))
                .andExpect(jsonPath("$.totalItems").value(11))
                .andExpect(jsonPath("$.totalPages").value(3));
    }

    @Test
    void anomaliesPassTheRuleFilterAndPagingToTheQuery() throws Exception {
        var view = new AnomalyView(UUID.randomUUID(), UUID.randomUUID(), "IMPLAUSIBLE_POWER", "HIGH",
                java.util.Map.of("averagePowerKw", 600.0), Instant.parse("2026-03-01T10:00:00Z"), null);
        when(anomalies.find(eq("IMPLAUSIBLE_POWER"), eq(Instant.parse("2026-03-01T00:00:00Z")), org.mockito.ArgumentMatchers.isNull(), eq(1), eq(5)))
                .thenReturn(PageResponse.of(List.of(view), 1, 5, 6));

        mvc.perform(get("/api/anomalies").param("rule", "IMPLAUSIBLE_POWER").param("from", "2026-03-01T00:00:00Z")
                        .param("page", "1").param("size", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(6))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.items[0].rule").value("IMPLAUSIBLE_POWER"))
                .andExpect(jsonPath("$.items[0].severity").value("HIGH"))
                .andExpect(jsonPath("$.items[0].detail.averagePowerKw").value(600.0))
                .andExpect(jsonPath("$.items[0].explanation").doesNotExist());
    }

    @Test
    void anomaliesRejectBadPagingWithoutTouchingTheDatabase() throws Exception {
        mvc.perform(get("/api/anomalies").param("size", "101")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/anomalies").param("page", "-1")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/anomalies").param("from", "2026-03-02T00:00:00Z").param("to", "2026-03-01T00:00:00Z"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(anomalies);
    }

    @Test
    void pagingDefaultsToTheFirstPageOfTwenty() throws Exception {
        when(sessions.find(any(), any(), any(), eq(0), eq(20))).thenReturn(PageResponse.of(List.of(), 0, 20, 0));

        mvc.perform(get("/api/sessions")).andExpect(status().isOk()).andExpect(jsonPath("$.size").value(20));
        mvc.perform(get("/api/cdrs")).andExpect(status().isOk());
    }

    @Test
    void invalidPagingAndRangesAreRejectedAsProblemDocumentsWithoutTouchingTheDatabase() throws Exception {
        String[][] bad = {
                {"size", "0"}, {"size", "101"}, {"size", "-5"}, {"page", "-1"}, {"size", "many"}, {"from", "yesterday"}};
        for (String[] param : bad) {
            mvc.perform(get("/api/sessions").param(param[0], param[1]))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        }
        mvc.perform(get("/api/cdrs").param("from", "2026-03-02T00:00:00Z").param("to", "2026-03-01T00:00:00Z"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("from must be before to"));

        verifyNoInteractions(sessions);
        verifyNoInteractions(cdrs);
    }

    @Test
    void unknownStationIs404AsAProblemDocument() throws Exception {
        when(stations.find("CF-999")).thenReturn(Optional.empty());

        mvc.perform(get("/api/stations/CF-999"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Unknown station: CF-999"));
        verify(sessions, never()).findActive(any());
    }

    @Test
    void stationDetailsCombineLiveStateAndRunningSessions() throws Exception {
        when(stations.find("CF-001")).thenReturn(Optional.of(station("CF-001")));
        when(sessions.findActive("CF-001")).thenReturn(List.of());

        mvc.perform(get("/api/stations/CF-001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.station.id").value("CF-001"))
                .andExpect(jsonPath("$.station.online").value(true))
                .andExpect(jsonPath("$.activeSessions").isEmpty());
    }

    @Test
    void stationListIsReturnedAsAnArray() throws Exception {
        when(stations.findAll()).thenReturn(List.of(station("CF-001"), station("CF-002")));

        mvc.perform(get("/api/stations"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[1].id").value("CF-002"));
    }
}
