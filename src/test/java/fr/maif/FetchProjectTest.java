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
