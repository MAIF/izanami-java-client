package fr.maif;

import fr.maif.http.ResponseUtils;
import fr.maif.requests.FeatureRequest;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

import static fr.maif.requests.IzanamiConnectionInformation.connectionInformation;
import static java.util.concurrent.TimeUnit.SECONDS;

public class Sandbox {
    @Test
    public void foo() throws URISyntaxException, IOException, InterruptedException {
        String clientId = "maif_Rc3KTj8u1ZuGUWer";
        String clientSecret = "m4yWJLZsFuvhAjzOcXGZ6QoTBok5V9F4uEEWBOiLBkQnNwuvVBGuJr8B95yeqgnp";
        String f1 = "a674aa99-572f-4199-ab3a-db43fd82dafe";

        var client = IzanamiClient.newBuilder(
                connectionInformation()
                        .withUrl("http://localhost:9000/api")
                        .withClientId(clientId)
                        .withClientSecret(clientSecret)
        ).withCacheConfiguration(
                FeatureCacheConfiguration.newBuilder()
                .shouldUseServerSentEvent(true)
                .withServerSentEventKeepAliveInterval(Duration.ofSeconds(3L))
                .build()
        )
        .build();

        client.isLoaded().join();
        System.out.println("Client is loaded");

        var result = client.booleanValue(FeatureRequest.newSingleFeatureRequest(f1)).join();

        System.out.println(result.booleanValue());

        result = client.booleanValue(FeatureRequest.newSingleFeatureRequest(f1).withUser("clement")).join();
        System.out.println(result.booleanValue());
        Thread.sleep(60_000);
    }


}
