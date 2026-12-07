package fr.maif;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import fr.maif.http.ResponseUtils;
import fr.maif.requests.IzanamiConnectionInformation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static fr.maif.Mocks.*;
import static fr.maif.requests.FeatureRequest.newFeatureRequest;
import static org.assertj.core.api.Assertions.assertThat;

class FetchProjectTest {
    private WireMockServer server;
    private IzanamiClient client;

    @BeforeEach
    void start() {
        server = new WireMockServer(options().dynamicPort());
        server.start();
        client = IzanamiClient.newBuilder(IzanamiConnectionInformation.connectionInformation()
                        .withUrl(server.baseUrl() + "/api").withClientId("client").withClientSecret("secret"))
                .withCacheConfiguration(FeatureCacheConfiguration.newBuilder().enabled(true).build())
                .build();
    }

    @AfterEach
    void stop() {
        client.close().join();
        server.stop();
    }

    private ObjectNode featureWithProject(String project, boolean active, boolean script) {
        var feature = feature("flag", active).withOverload(
                script ? overload(active).withScript("wasm") : overload(active));
        ObjectNode node = ResponseUtils.mapper.valueToTree(feature);
        if (project != null) {
            node.put("projectId", project);
        }
        return node;
    }

    private String response(String id, ObjectNode feature) {
        return ResponseUtils.mapper.createObjectNode().set(id, feature).toString();
    }

    @Test
    void caches_features_returned_by_project() {
        server.stubFor(get(urlPathEqualTo("/api/v2/features"))
                .withQueryParam("projects", equalTo("p"))
                .willReturn(okJson(response("flag", featureWithProject("p", true, false)))));

        var request = newFeatureRequest().withProject("p");
        assertThat(client.featureValues(request).join().booleanValue("flag")).isTrue();
        assertThat(client.featureValues(request).join().booleanValue("flag")).isTrue();
        server.verify(1, getRequestedFor(urlPathEqualTo("/api/v2/features")));
    }

    @Test
    void recomputes_cached_project_and_named_features_including_null_values() {
        ObjectNode contextual = ResponseUtils.mapper.valueToTree(feature("contextual", false)
                .withOverload(overload(false)).withOverload("enabled", overload(true)));
        contextual.put("projectId", "p");
        ObjectNode nullable = ResponseUtils.mapper.valueToTree(feature("nullable", "value")
                .withOverload(overload("value", false)));
        nullable.putNull("active");
        nullable.put("projectId", "p");
        var features = ResponseUtils.mapper.createObjectNode();
        features.set("contextual", contextual);
        features.set("nullable", nullable);
        server.stubFor(get(urlPathEqualTo("/api/v2/features"))
                .withQueryParam("projects", equalTo("p"))
                .willReturn(okJson(features.toString())));

        assertThat(client.featureValues(newFeatureRequest().withProject("p")).join().stringValue("nullable")).isNull();
        var cached = client.featureValues(newFeatureRequest().withProject("p")
                .withFeature("nullable").withContext("enabled")).join();
        assertThat(cached.booleanValue("contextual")).isTrue();
        assertThat(cached.stringValue("nullable")).isNull();
        server.verify(1, getRequestedFor(urlPathEqualTo("/api/v2/features")));
    }

    @Test
    void recomputes_last_known_feature_with_request_context_after_fetch_failure() {
        var contextual = feature("flag", false)
                .withOverload(overload(false)).withOverload("enabled", overload(true));
        server.stubFor(get(urlPathEqualTo("/api/v2/features"))
                .willReturn(okJson(newResponse().withFeature("flag", contextual).toJson())));
        assertThat(client.featureValues(newFeatureRequest().withFeature("flag")).join().booleanValue("flag")).isFalse();

        server.resetAll();
        var request = newFeatureRequest().withFeature("flag").withContext("enabled").ignoreCache(true);
        assertThat(client.featureValues(request).join().booleanValue("flag")).isTrue();
    }

    @Test
    void applies_error_strategy_when_last_known_feature_is_a_script() {
        var script = feature("flag", true).withOverload(overload(true).withScript("wasm"));
        server.stubFor(get(urlPathEqualTo("/api/v2/features"))
                .willReturn(okJson(newResponse().withFeature("flag", script).toJson())));
        assertThat(client.featureValues(newFeatureRequest().withFeature("flag")).join().booleanValue("flag")).isTrue();

        server.resetAll();
        var request = newFeatureRequest().withFeature("flag").ignoreCache(true)
                .withErrorStrategy(FeatureClientErrorStrategy.defaultValueStrategy(false, null, null));
        assertThat(client.featureValues(request).join().booleanValue("flag")).isFalse();
    }

    @Test
    void evaluates_project_scripts_remotely_on_initial_and_subsequent_requests() {
        server.stubFor(get(urlPathEqualTo("/api/v2/features"))
                .withQueryParam("projects", equalTo("p"))
                .withQueryParam("user", equalTo("alice"))
                .willReturn(okJson(response("script", featureWithProject("p", true, true)))));
        server.stubFor(get(urlPathEqualTo("/api/v2/features"))
                .withQueryParam("features", equalTo("script"))
                .withQueryParam("projects", absent())
                .withQueryParam("user", equalTo("bob"))
                .willReturn(okJson(response("script", featureWithProject("p", false, true)))));

        assertThat(client.featureValues(newFeatureRequest().withProject("p").withUser("alice"))
                .join().booleanValue("script")).isTrue();
        assertThat(client.featureValues(newFeatureRequest().withProject("p").withUser("bob"))
                .join().booleanValue("script")).isFalse();
        assertThat(client.featureValues(newFeatureRequest().withProject("p").withFeature("script").withUser("bob"))
                .join().booleanValue("script")).isFalse();
        server.verify(1, getRequestedFor(urlPathEqualTo("/api/v2/features"))
                .withQueryParam("projects", equalTo("p")));
        server.verify(2, getRequestedFor(urlPathEqualTo("/api/v2/features"))
                .withQueryParam("features", equalTo("script")));
    }

    @Test
    void retries_project_requests_when_server_does_not_return_project_ids() {
        server.stubFor(get(urlPathEqualTo("/api/v2/features"))
                .withQueryParam("projects", equalTo("p"))
                .willReturn(okJson(response("script", featureWithProject(null, true, true)))));

        var request = newFeatureRequest().withProject("p");
        assertThat(client.featureValues(request).join().booleanValue("script")).isTrue();
        assertThat(client.featureValues(request).join().booleanValue("script")).isTrue();
        server.verify(2, getRequestedFor(urlPathEqualTo("/api/v2/features"))
                .withQueryParam("projects", equalTo("p")));
    }
}
