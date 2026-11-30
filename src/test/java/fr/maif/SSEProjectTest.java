package fr.maif;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import fr.maif.errors.IzanamiException;
import fr.maif.http.ResponseUtils;
import fr.maif.features.results.IzanamiResult;
import fr.maif.requests.FeatureRequest;
import fr.maif.requests.IzanamiConnectionInformation;
import fr.maif.requests.SpecificFeatureRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Set;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static fr.maif.Mocks.*;
import static fr.maif.requests.FeatureRequest.newFeatureRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class SSEProjectTest {
    private WireMockServer server;
    private IzanamiClient client;

    @BeforeEach
    void start() {
        server = new WireMockServer(options().dynamicPort());
        server.start();
    }

    @AfterEach
    void stop() {
        if (client != null) {
            client.close().join();
        }
        server.stop();
    }

    private void createClient(int maxUrlSize) {
        client = IzanamiClient.newBuilder(IzanamiConnectionInformation.connectionInformation()
                        .withUrl(server.baseUrl() + "/api").withClientId("client").withClientSecret("secret"))
                .withCacheConfiguration(FeatureCacheConfiguration.newBuilder().shouldUseServerSentEvent(true).build())
                .withCallTimeout(Duration.ofSeconds(3))
                .withErrorStrategy(FeatureClientErrorStrategy.nullValueStrategy())
                .withMaxUrlSize(maxUrlSize)
                .build();
    }

    private ObjectNode featureWithProject(String project, boolean active) {
        ObjectNode node = ResponseUtils.mapper.valueToTree(feature("flag", active).withOverload(overload(active)));
        if (project != null) {
            node.put("projectId", project);
        }
        return node;
    }

    private ObjectNode state(String id, ObjectNode feature) {
        return ResponseUtils.mapper.createObjectNode().set(id, feature);
    }

    private String event(String type, ObjectNode payload) {
        return "event:" + type + "\ndata:{\"payload\":" + payload + "}\n\n";
    }

    private String update(String type, String id, ObjectNode feature) {
        return "event:" + type + "\ndata:{\"id\":\"" + id + "\",\"payload\":" + feature + "}\n\n";
    }

    private void stubState(String projects, String features, ObjectNode state) {
        server.stubFor(get(urlPathEqualTo("/api/v2/events"))
                .withQueryParam("projects", projects == null ? absent() : equalTo(projects))
                .withQueryParam("features", features == null ? absent() : equalTo(features))
                .willReturn(okForContentType("text/event-stream", event("FEATURE_STATES", state))));
    }

    @Test
    void accumulates_scope_but_returns_only_requested_projects_and_named_features() {
        var a = featureWithProject("p1", true);
        var b = featureWithProject("p2", false);
        var named = featureWithProject("other", true);
        var initial = state("a", a);
        initial.set("unrelated", featureWithProject("other", true));
        stubState("p1", null, initial);
        var combined = state("a", a);
        combined.set("b", b);
        combined.set("named", named);
        stubState("p1,p2", "named", combined);
        var extended = combined.deepCopy();
        extended.set("extra", featureWithProject("other", false));
        stubState("p1,p2", "extra,named", extended);
        createClient(2000);

        assertThat(client.featureValues(newFeatureRequest().withProject("p1")).join().results).containsOnlyKeys("a");
        var mixed = client.featureValues(newFeatureRequest().withProject("p2").withFeature("named")).join();
        assertThat(mixed.results).containsOnlyKeys("b", "named");
        assertThat(mixed.booleanValue("b")).isFalse();
        assertThat(mixed.booleanValue("named")).isTrue();
        assertThat(client.featureValues(newFeatureRequest().withProject("p1")).join().results).containsOnlyKeys("a");
        assertThat(client.featureValues(newFeatureRequest().withFeature("named")).join().results).containsOnlyKeys("named");
        assertThat(client.featureValues(newFeatureRequest().withFeature("extra")).join().results).containsOnlyKeys("extra");
        assertThat(client.featureValues(newFeatureRequest().withProjects("p1", "p2")).join().results).containsOnlyKeys("a", "b");
        assertThat(client.featureValues(newFeatureRequest()).join().results).isEmpty();
        server.verify(3, getRequestedFor(urlPathEqualTo("/api/v2/events")));
        server.verify(getRequestedFor(urlPathEqualTo("/api/v2/events"))
                .withQueryParam("projects", equalTo("p1,p2")).withQueryParam("features", equalTo("extra,named")));
    }

    @Test
    void follows_project_creation_update_deletion_and_filters_other_projects() {
        var initial = state("updated", featureWithProject("p", false));
        initial.set("deleted", featureWithProject("p", true));
        String stream = event("FEATURE_STATES", initial)
                + update("FEATURE_CREATED", "created", featureWithProject("p", true))
                + update("FEATURE_CREATED", "other", featureWithProject("other", true))
                + update("FEATURE_UPDATED", "updated", featureWithProject("p", true))
                + "event:FEATURE_DELETED\ndata:{\"payload\":\"deleted\"}\n\n";
        server.stubFor(get(urlPathEqualTo("/api/v2/events"))
                .willReturn(okForContentType("text/event-stream", stream)));
        createClient(2000);
        client.featureValues(newFeatureRequest().withProject("p")).join();

        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
            var result = client.featureValues(newFeatureRequest().withProject("p")).join();
            assertThat(result.results).containsOnlyKeys("updated", "created");
            assertThat(result.booleanValue("updated")).isTrue();
            assertThat(result.booleanValue("created")).isTrue();
        });
        server.verify(1, getRequestedFor(urlPathEqualTo("/api/v2/events")));
    }

    @Test
    void does_not_return_project_features_removed_from_the_new_initial_state() {
        stubState("p1", null, state("removed", featureWithProject("p1", true)));
        stubState("p1,p2", null, state("new", featureWithProject("p2", true)));
        createClient(2000);
        assertThat(client.featureValues(newFeatureRequest().withProject("p1")).join().results).containsOnlyKeys("removed");
        assertThat(client.featureValues(newFeatureRequest().withProjects("p1", "p2")).join().results).containsOnlyKeys("new");
    }

    @Test
    void accepts_an_empty_initial_project_state_without_reconnecting_on_next_query() {
        stubState("empty", null, ResponseUtils.mapper.createObjectNode());
        createClient(2000);
        assertThat(client.featureValues(newFeatureRequest().withProject("empty")).join().results).isEmpty();
        assertThat(client.featureValues(newFeatureRequest().withProject("empty")).join().results).isEmpty();
        server.verify(1, getRequestedFor(urlPathEqualTo("/api/v2/events")));
    }

    @Test
    void recomputes_project_values_locally_for_the_requested_context_including_null_values() {
        ObjectNode contextual = ResponseUtils.mapper.valueToTree(feature("contextual", false)
                .withOverload(overload(false)).withOverload("enabled", overload(true)));
        contextual.put("projectId", "p");
        ObjectNode nullable = ResponseUtils.mapper.valueToTree(feature("nullable", "value")
                .withOverload(overload("value", false)));
        nullable.putNull("active");
        nullable.put("projectId", "p");
        var initial = state("contextual", contextual);
        initial.set("nullable", nullable);
        stubState("p", null, initial);
        createClient(2000);
        var first = client.featureValues(newFeatureRequest().withProject("p")).join();
        assertThat(first.booleanValue("contextual")).isFalse();
        assertThat(first.stringValue("nullable")).isNull();

        var contextualResult = client.featureValues(newFeatureRequest().withProject("p").withContext("enabled")).join();
        assertThat(contextualResult.booleanValue("contextual")).isTrue();
        assertThat(contextualResult.stringValue("nullable")).isNull();
        server.verify(1, getRequestedFor(urlPathEqualTo("/api/v2/events")));
    }

    @Test
    void keeps_named_feature_error_strategies_in_mixed_project_results() {
        stubState("p", "missing", state("a", featureWithProject("p", true)));
        createClient(2000);
        var result = client.featureValues(newFeatureRequest().withProject("p")
                .withFeature(SpecificFeatureRequest.feature("missing")
                        .withErrorStrategy(FeatureClientErrorStrategy.defaultValueStrategy(false, "fallback", null))))
                .join();
        assertThat(result.results).containsOnlyKeys("a", "missing");
        assertThat(result.booleanValue("a")).isTrue();
        assertThat(result.booleanValue("missing")).isFalse();
    }

    @Test
    void sends_projects_in_post_body_when_url_is_too_long() {
        var response = state("a", featureWithProject("p", true));
        server.stubFor(post(urlPathEqualTo("/api/v2/_events"))
                .withQueryParam("projects", absent())
                .withRequestBody(equalToJson("{\"request\":{\"features\":[],\"projects\":[\"p\"]}}"))
                .willReturn(okForContentType("text/event-stream", event("FEATURE_STATES", response))));
        createClient(10);
        assertThat(client.featureValues(newFeatureRequest().withProject("p")).join().booleanValue("a")).isTrue();
        server.verify(1, postRequestedFor(urlPathEqualTo("/api/v2/_events")));
    }

    @Test
    void preserves_payload_and_mixed_selection_in_long_url_post_body() {
        var response = state("a", featureWithProject("p", true));
        response.set("named", featureWithProject("other", false));
        server.stubFor(post(urlPathEqualTo("/api/v2/_events"))
                .withQueryParam("projects", absent())
                .withRequestBody(equalToJson("{\"request\":{\"features\":[\"named\"],\"projects\":[\"p\"]},\"payload\":{\"key\":42}}"))
                .willReturn(okForContentType("text/event-stream", event("FEATURE_STATES", response))));
        createClient(10);
        var result = client.featureValues(newFeatureRequest().withProject("p").withFeature("named")
                .withPayload("{\"key\":42}")).join();
        assertThat(result.results).containsOnlyKeys("a", "named");
        assertThat(result.booleanValue("named")).isFalse();
        server.verify(1, postRequestedFor(urlPathEqualTo("/api/v2/_events")));
    }

    @Test
    void sends_projects_in_query_for_payload_post_without_moving_the_payload() {
        server.stubFor(post(urlPathEqualTo("/api/v2/events"))
                .withQueryParam("projects", equalTo("p"))
                .withRequestBody(equalToJson("{\"key\":42}"))
                .willReturn(okForContentType("text/event-stream",
                        event("FEATURE_STATES", state("a", featureWithProject("p", true))))));
        createClient(2000);
        assertThat(client.featureValues(newFeatureRequest().withProject("p").withPayload("{\"key\":42}"))
                .join().booleanValue("a")).isTrue();
        server.verify(1, postRequestedFor(urlPathEqualTo("/api/v2/events")));
    }

    private void checkScriptEvaluation(int maxUrlSize) {
        ObjectNode script = ResponseUtils.mapper.valueToTree(
                feature("script", false).withOverload(overload(false).withScript("wasm")));
        script.put("projectId", "p");
        server.stubFor(any(urlPathMatching("/api/v2/_?events"))
                .willReturn(okForContentType("text/event-stream", event("FEATURE_STATES", state("script", script)))));
        script.put("active", true);
        var fetch = post(urlPathEqualTo(maxUrlSize == 10 ? "/api/v2/_features" : "/api/v2/features"))
                .withQueryParam("projects", absent())
                .withQueryParam("user", equalTo("alice"))
                .withQueryParam("context", equalTo("context"))
                .withQueryParam("groups", equalTo("group"))
                .withRequestBody(equalToJson(maxUrlSize == 10
                        ? "{\"request\":{\"features\":[\"script\"]},\"payload\":{\"key\":42}}"
                        : "{\"key\":42}"));
        server.stubFor(fetch.willReturn(okJson(state("script", script).toString())));
        createClient(maxUrlSize);

        FeatureRequest request = newFeatureRequest().withProject("p").withUser("alice").withContext("context")
                .withGroups(Set.of("group")).withPayload("{\"key\":42}");
        assertThat(client.featureValues(request).join().booleanValue("script")).isTrue();
        assertThat(client.featureValues(request).join().booleanValue("script")).isTrue();
        assertThat(client.featureValues(request.withFeature("script")).join().results).containsOnlyKeys("script");
        server.verify(3, postRequestedFor(urlPathEqualTo(maxUrlSize == 10 ? "/api/v2/_features" : "/api/v2/features")));
        server.verify(1, anyRequestedFor(urlPathMatching("/api/v2/_?events")));
    }

    @Test
    void reevaluates_project_scripts_via_fetch_with_request_parameters() {
        checkScriptEvaluation(2000);
    }

    @Test
    void reevaluates_project_scripts_via_fetch_with_long_url_post() {
        checkScriptEvaluation(10);
    }

    @Test
    void uses_fetch_after_an_sse_update_turns_a_project_feature_into_a_script() {
        ObjectNode script = ResponseUtils.mapper.valueToTree(
                feature("script", true).withOverload(overload(true).withScript("wasm")));
        script.put("projectId", "p");
        String stream = event("FEATURE_STATES", state("script", featureWithProject("p", true)))
                + update("FEATURE_UPDATED", "script", script);
        server.stubFor(get(urlPathEqualTo("/api/v2/events"))
                .willReturn(okForContentType("text/event-stream", stream)));
        script.put("active", false);
        server.stubFor(get(urlPathEqualTo("/api/v2/features"))
                .withQueryParam("features", equalTo("script")).withQueryParam("projects", absent())
                .willReturn(okJson(state("script", script).toString())));
        createClient(2000);
        assertThat(client.featureValues(newFeatureRequest().withProject("p")).join().booleanValue("script")).isTrue();

        await().atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                assertThat(client.featureValues(newFeatureRequest().withProject("p")).join().booleanValue("script")).isFalse());
        server.verify(getRequestedFor(urlPathEqualTo("/api/v2/features"))
                .withQueryParam("features", equalTo("script")).withQueryParam("projects", absent()));
        server.verify(1, getRequestedFor(urlPathEqualTo("/api/v2/events")));
    }

    @Test
    void deduplicates_mixed_scripts_and_preserves_named_values_and_error_strategies() {
        ObjectNode script = ResponseUtils.mapper.valueToTree(
                feature("script", true).withOverload(overload(true).withScript("wasm")));
        script.put("projectId", "p");
        var initial = state("script", script);
        initial.set("a", featureWithProject("p", true));
        initial.set("named", featureWithProject("other", false));
        stubState("p", "missing,named,script", initial);
        server.stubFor(get(urlPathEqualTo("/api/v2/features"))
                .withQueryParam("features", equalTo("script")).withQueryParam("projects", absent())
                .willReturn(okJson("{}")));
        createClient(2000);
        var request = newFeatureRequest().withProject("p").withFeature("named")
                .withFeature(SpecificFeatureRequest.feature("script")
                        .withErrorStrategy(FeatureClientErrorStrategy.defaultValueStrategy(true, "script fallback", null)))
                .withFeature(SpecificFeatureRequest.feature("missing")
                        .withErrorStrategy(FeatureClientErrorStrategy.defaultValueStrategy(false, "missing fallback", null)))
                .withErrorStrategy(FeatureClientErrorStrategy.failStrategy());

        var result = client.featureValues(request).join();
        assertThat(result.results).containsOnlyKeys("a", "named", "script", "missing");
        assertThat(result.results.get("script")).isInstanceOf(IzanamiResult.Error.class);
        assertThat(result.booleanValue("script")).isTrue();
        assertThat(result.booleanValue("named")).isFalse();
        assertThat(result.booleanValue("a")).isTrue();
        assertThat(result.stringValue("missing")).isEqualTo("missing fallback");
        server.verify(1, getRequestedFor(urlPathEqualTo("/api/v2/features"))
                .withQueryParam("features", equalTo("script")).withQueryParam("projects", absent()));

        script.put("active", false);
        server.stubFor(get(urlPathEqualTo("/api/v2/features"))
                .withQueryParam("features", equalTo("script")).withQueryParam("projects", absent())
                .willReturn(okJson(state("script", script).toString())));
        var next = client.featureValues(request).join();
        assertThat(next.results).containsOnlyKeys("a", "named", "script", "missing");
        assertThat(next.booleanValue("script")).isFalse();
        assertThat(next.booleanValue("named")).isFalse();
        assertThat(next.stringValue("missing")).isEqualTo("missing fallback");
        server.verify(2, getRequestedFor(urlPathEqualTo("/api/v2/features")));
    }

    @Test
    void keeps_project_script_errors_even_if_the_script_is_deleted_while_fetch_is_pending() {
        ObjectNode script = ResponseUtils.mapper.valueToTree(
                feature("script", true).withOverload(overload(true).withScript("wasm")));
        script.put("projectId", "p");
        var initial = state("script", script);
        initial.set("a", featureWithProject("p", true));
        server.stubFor(get(urlPathEqualTo("/api/v2/events")).willReturn(okForContentType("text/event-stream",
                event("FEATURE_STATES", initial)
                        + "event:FEATURE_DELETED\ndata:{\"payload\":\"script\"}\n\n")));
        server.stubFor(get(urlPathEqualTo("/api/v2/features"))
                .withQueryParam("features", equalTo("script"))
                .willReturn(aResponse().withStatus(500).withFixedDelay(100)));
        createClient(2000);

        var result = client.featureValues(newFeatureRequest().withProject("p")
                .withErrorStrategy(FeatureClientErrorStrategy.failStrategy())).join();
        assertThat(result.results).containsOnlyKeys("a", "script");
        assertThat(result.results.get("script")).isInstanceOf(IzanamiResult.Error.class);
        assertThatThrownBy(() -> result.booleanValue("script")).hasRootCauseInstanceOf(IzanamiException.class);
        server.verify(1, getRequestedFor(urlPathEqualTo("/api/v2/features")));
    }

    @Test
    void preserves_cache_and_restores_scope_when_events_precede_an_invalid_project_state() {
        var original = state("legacy", featureWithProject(null, true));
        original.set("kept", featureWithProject(null, true));
        server.stubFor(get(urlPathEqualTo("/api/v2/events"))
                .withQueryParam("projects", absent()).withQueryParam("features", equalTo("kept,legacy"))
                .inScenario("rollback").whenScenarioStateIs(STARTED).willSetStateTo("restoring")
                .willReturn(okForContentType("text/event-stream", event("FEATURE_STATES", original))));
        server.stubFor(get(urlPathEqualTo("/api/v2/events"))
                .withQueryParam("projects", absent()).withQueryParam("features", equalTo("kept,legacy"))
                .inScenario("rollback").whenScenarioStateIs("restoring")
                .willReturn(okForContentType("text/event-stream", ":keepalive\n\n")));
        String invalidStream = update("FEATURE_UPDATED", "legacy", featureWithProject("other", false))
                + "event:FEATURE_DELETED\ndata:{\"payload\":\"kept\"}\n\n"
                + update("FEATURE_CREATED", "poison", featureWithProject("p", true))
                + event("FEATURE_STATES", state("invalid", featureWithProject(null, true)));
        server.stubFor(get(urlPathEqualTo("/api/v2/events"))
                .withQueryParam("projects", equalTo("p")).withQueryParam("features", equalTo("kept,legacy"))
                .willReturn(okForContentType("text/event-stream", invalidStream)));
        var recovered = original.deepCopy();
        recovered.set("poison", featureWithProject(null, false));
        stubState(null, "kept,legacy,poison", recovered);
        createClient(2000);
        client.featureValues(newFeatureRequest().withFeatures("legacy", "kept")).join();

        assertThatThrownBy(() -> client.featureValues(newFeatureRequest().withProject("p")).join())
                .hasRootCauseInstanceOf(IzanamiException.class);
        var cached = client.featureValues(newFeatureRequest().withFeatures("legacy", "kept")).join();
        assertThat(cached.booleanValue("legacy")).isTrue();
        assertThat(cached.booleanValue("kept")).isTrue();
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> server.verify(2,
                getRequestedFor(urlPathEqualTo("/api/v2/events")).withQueryParam("projects", absent())
                        .withQueryParam("features", equalTo("kept,legacy"))));
        assertThat(client.featureValues(newFeatureRequest().withFeature("poison")).join().booleanValue("poison")).isFalse();
        server.verify(getRequestedFor(urlPathEqualTo("/api/v2/events")).withQueryParam("projects", absent())
                .withQueryParam("features", equalTo("kept,legacy,poison")));
    }

    private void checkInvalidInitialState(ObjectNode invalidFeature) {
        stubState(null, "legacy", state("legacy", featureWithProject(null, true)));
        var invalid = state("legacy", featureWithProject("other", false));
        invalid.set("project-feature", featureWithProject("p", true));
        invalid.set("named", invalidFeature);
        stubState("p", "legacy,named", invalid);
        var recovered = state("legacy", featureWithProject(null, true));
        recovered.set("named", featureWithProject(null, false));
        recovered.set("project-feature", featureWithProject(null, false));
        stubState(null, "legacy,named,project-feature", recovered);
        createClient(2000);
        assertThat(client.featureValues(newFeatureRequest().withFeature("legacy")).join().booleanValue("legacy")).isTrue();

        var request = newFeatureRequest().withProject("p")
                .withFeature(SpecificFeatureRequest.feature("named").withErrorStrategy(FeatureClientErrorStrategy.nullValueStrategy()))
                .withErrorStrategy(FeatureClientErrorStrategy.defaultValueStrategy(true, "fallback", null));
        assertThatThrownBy(() -> client.featureValues(request).join()).hasRootCauseInstanceOf(IzanamiException.class);
        assertThat(client.featureValues(newFeatureRequest().withFeature("legacy")).join().booleanValue("legacy")).isTrue();
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> server.verify(2,
                getRequestedFor(urlPathEqualTo("/api/v2/events"))
                        .withQueryParam("features", equalTo("legacy")).withQueryParam("projects", absent())));

        var afterRollback = client.featureValues(newFeatureRequest().withFeatures("named", "project-feature")).join();
        assertThat(afterRollback.booleanValue("named")).isFalse();
        assertThat(afterRollback.booleanValue("project-feature")).isFalse();
        server.verify(getRequestedFor(urlPathEqualTo("/api/v2/events"))
                .withQueryParam("features", equalTo("legacy,named,project-feature")).withQueryParam("projects", absent()));

        var valid = state("legacy", featureWithProject("other", true));
        valid.set("named", featureWithProject("other", false));
        valid.set("project-feature", featureWithProject("p", true));
        stubState("p", "legacy,named,project-feature", valid);
        assertThat(client.featureValues(newFeatureRequest().withProject("p")).join().results).containsOnlyKeys("project-feature");
    }

    @Test
    void rejects_missing_project_id_even_on_named_features_and_restores_scope() {
        checkInvalidInitialState(featureWithProject(null, true));
    }

    @Test
    void rejects_json_null_project_id_and_restores_scope() {
        var invalid = featureWithProject("p", true);
        invalid.putNull("projectId");
        checkInvalidInitialState(invalid);
    }

    @Test
    void rejects_empty_project_id_and_restores_scope() {
        checkInvalidInitialState(featureWithProject("", true));
    }

    @Test
    void rejects_blank_project_id_and_restores_scope() {
        checkInvalidInitialState(featureWithProject(" \t ", true));
    }

    @Test
    void can_query_by_feature_after_rejecting_the_very_first_project_request() {
        stubState("p", null, state("a", featureWithProject(null, true)));
        stubState(null, null, ResponseUtils.mapper.createObjectNode());
        stubState(null, "a", state("a", featureWithProject(null, false)));
        createClient(2000);
        assertThatThrownBy(() -> client.featureValues(newFeatureRequest().withProject("p")).join())
                .hasRootCauseInstanceOf(IzanamiException.class);
        assertThat(client.featureValues(newFeatureRequest().withFeature("a")).join().booleanValue("a")).isFalse();
        server.verify(getRequestedFor(urlPathEqualTo("/api/v2/events"))
                .withQueryParam("features", equalTo("a")).withQueryParam("projects", absent()));
    }
}
