package fr.maif.requests;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import fr.maif.ClientConfiguration;
import fr.maif.errors.IzanamiError;
import fr.maif.errors.IzanamiException;
import fr.maif.features.Feature;
import fr.maif.features.results.IzanamiResult;
import fr.maif.features.results.IzanamiResult.Result;
import fr.maif.features.results.IzanamiResult.Success;
import fr.maif.features.values.FeatureValue;
import fr.maif.features.values.NullValue;
import fr.maif.requests.events.IzanamiEvent;
import fr.maif.requests.events.SSEClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

public class SSEFeatureService implements FeatureService {
    private static final Logger LOGGER = LoggerFactory.getLogger(SSEFeatureService.class);
    private final SSEClient sseClient;
    private final Cache<String, Feature> cache;
    private FeatureRequest scope = FeatureRequest.newFeatureRequest();
    private FetchFeatureService underlying;
    private ClientConfiguration configuration;

    public SSEFeatureService(ClientConfiguration clientConfiguration) {
        this.configuration = clientConfiguration;
        this.sseClient = new SSEClient(clientConfiguration);
        this.cache = Caffeine.newBuilder().build();
        this.underlying = new FetchFeatureService(clientConfiguration);
    }

    private void processEvent(IzanamiEvent event) {
        LOGGER.debug("Processing event {}", event);
        if (event instanceof IzanamiEvent.FeatureStates) {
            cache.invalidateAll();
            var featureStates = (IzanamiEvent.FeatureStates) event;
            featureStates.features.forEach(cache::put);
            LOGGER.debug("Done updating cache with feature states");
        } else if (event instanceof IzanamiEvent.FeatureCreated) {
            var featureCreated = (IzanamiEvent.FeatureCreated) event;
            cache.put(featureCreated.feature.id, featureCreated.feature);
        } else if (event instanceof IzanamiEvent.FeatureUpdated) {
            var featureUpdated = (IzanamiEvent.FeatureUpdated) event;
            cache.put(featureUpdated.feature.id, featureUpdated.feature);
        } else if (event instanceof IzanamiEvent.FeatureDeleted) {
            cache.invalidate(((IzanamiEvent.FeatureDeleted) event).feature);
        }
    }

    @Override
    public CompletableFuture<Void> disconnect() {
        return this.sseClient.close();
    }

    private void evaluateCachedFeature(FeatureRequest request, SpecificFeatureRequest selection, Feature feature,
                                       Map<String, Result> activation, Map<String, SpecificFeatureRequest> scripts) {
        Optional<FeatureValue> value = feature.value(request.context.orElse(null), request.user, request.groups);
        if (value == null) {
            activation.put(feature.id, new Success(new NullValue()));
        } else if (value.isPresent()) {
            activation.put(feature.id, new Success(value.get()));
        } else {
            scripts.put(selection.feature, selection);
        }
    }

    private CompletableFuture<Map<String, Result>> fetchScripts(FeatureRequest request,
                                                               Map<String, SpecificFeatureRequest> scripts) {
        if (scripts.isEmpty()) {
            return CompletableFuture.completedFuture(Collections.emptyMap());
        }
        var scriptRequest = request.copy().clearFeatures().withSpecificFeatures(new HashSet<>(scripts.values()));
        scriptRequest.projects.clear();
        return underlying.featureValues(scriptRequest).thenApply(result -> result.results);
    }

    @Override
    public CompletableFuture<IzanamiResult> featureValues(FeatureRequest request) {
        LOGGER.debug("Feature states is requested for {}", String.join(",", request.features.keySet()));
        Set<SpecificFeatureRequest> missingFeatures = new HashSet<>();
        Set<String> missingProjects = new HashSet<>(request.projects);
        missingProjects.removeAll(scope.projects);
        Map<String, SpecificFeatureRequest> scriptFeatures = new HashMap<>();
        Set<String> selectedProjectFeatures = new HashSet<>();
        Map<String, IzanamiResult.Result> activation = new ConcurrentHashMap<>();

        cache.asMap().forEach((id, feature) -> {
            Optional<String> projectId = feature.projectId;
            if (projectId.filter(request.projects::contains).isPresent()) {
                selectedProjectFeatures.add(id);
                if (!request.features.containsKey(id)) {
                    evaluateCachedFeature(request, SpecificFeatureRequest.feature(id), feature, activation, scriptFeatures);
                }
            }
        });

        request.features.values().forEach(f -> {
            var maybeFeature = cache.getIfPresent(f.feature);
            if (Objects.isNull(maybeFeature)) {
                LOGGER.debug("Feature {} is absent from cache", f.feature);
                if (!scope.features.containsKey(f.feature)) {
                    LOGGER.debug("Feature {} is not in scope, adding it", f.feature);
                    missingFeatures.add(f);
                }
            } else {
                evaluateCachedFeature(request, f, maybeFeature, activation, scriptFeatures);
            }
        });

        LOGGER.debug("Activation is {}", activation);

        if (LOGGER.isDebugEnabled() && !missingFeatures.isEmpty()) {
            LOGGER.debug("Missing features in cache and current scope : {}", missingFeatures.stream().map(f -> f.feature).collect(Collectors.joining(",")));
        } else if(LOGGER.isDebugEnabled()) {
            LOGGER.debug("No missing features in cache");
        }

        List<CompletableFuture<Map<String, Result>>> results = new ArrayList<>();
        if (!missingFeatures.isEmpty() || !missingProjects.isEmpty()) {
            CompletableFuture<Map<String, Result>> missingFuture = new CompletableFuture<>();
            Duration timeout = request.getTimeout().orElse(configuration.callTimeout);
            missingFuture.completeOnTimeout(new HashMap<>(), timeout.getSeconds(), TimeUnit.SECONDS);

            results.add(missingFuture);
            AtomicBoolean isFirst = new AtomicBoolean(true);
            AtomicBoolean rejected = new AtomicBoolean(false);
            var previousScope = this.scope;
            var newScope = Optional.ofNullable(this.scope)
                    .map(s -> s.copy().withSpecificFeatures(missingFeatures).withProjects(missingProjects).withContext(request.context.orElse(null)).withGroups(request.groups).withUser(request.user).withPayload(request.payload.orElse(null)))
                    .orElseGet(() -> request);
            this.scope = newScope;

            LOGGER.debug("Requesting {} missing features", missingFeatures.size());
            this.sseClient.reconnectWith(newScope, (connId, evtId, event) -> {
                if (rejected.get()) {
                    return;
                }
                LOGGER.debug("Received {} event in client", event.getClass().getSimpleName());
                if (!missingProjects.isEmpty() && isFirst.get()
                        && !(event instanceof IzanamiEvent.FeatureStates && connId.equals(evtId))) {
                    // The initial snapshot supersedes preceding events; keep the old cache untouched until validation.
                    return;
                }
                if(isFirst.get() && event instanceof IzanamiEvent.FeatureStates && connId.equals(evtId)) {
                    LOGGER.debug("Receiving response for missing features");
                    isFirst.set(false);
                    var states = (IzanamiEvent.FeatureStates) event;
                    if (!missingProjects.isEmpty() && states.features.values().stream().anyMatch(feature -> {
                        Optional<String> projectId = feature.projectId;
                        return projectId.isEmpty() || projectId.get().isBlank();
                    })) {
                        rejected.set(true);
                        this.scope = previousScope;
                        // Reject the whole snapshot before touching the cache, then restore the previous subscription.
                        this.sseClient.reconnectWith(previousScope, (connection, eventId, restoredEvent) -> processEvent(restoredEvent));
                        missingFuture.completeExceptionally(new IzanamiException(
                                "SSE project requests require a non-blank projectId on every feature in the initial state"));
                        return;
                    }
                    this.processEvent(event);
                    Map<String, IzanamiResult.Result> missingResults = new HashMap<>();
                    try {
                        if (!request.projects.isEmpty()) {
                            selectedProjectFeatures.clear();
                            scriptFeatures.clear();
                        }
                        states.features.forEach((key, value) -> {
                            LOGGER.debug("Received {} for feature {}", value.active, key);
                            Optional<String> projectId = value.projectId;
                            boolean selectedByProject = projectId.filter(request.projects::contains).isPresent();
                            if (selectedByProject) {
                                selectedProjectFeatures.add(key);
                            }
                            if (request.features.containsKey(key) || selectedByProject) {
                                if (!request.projects.isEmpty()) {
                                    Optional<FeatureValue> localValue = value.value(request.context.orElse(null), request.user, request.groups);
                                    if (localValue != null && localValue.isEmpty()) {
                                        scriptFeatures.put(key, request.features.getOrDefault(key, SpecificFeatureRequest.feature(key)));
                                        return;
                                    }
                                }
                                missingResults.put(key, new IzanamiResult.Success(value.active));
                            }
                        });
                        missingFuture.complete(missingResults);
                    } catch (RuntimeException error) {
                        missingFuture.completeExceptionally(error);
                    }
                } else {
                    this.processEvent(event);
                }
            }).exceptionally(e -> {
                // On intentional cancellation (disconnect() during reconnect),
                // don't complete missingFuture with empty map — the new connection's
                // FEATURE_STATES event can still deliver real data.
                // completeOnTimeout (above) acts as safety net.
                if (e instanceof CancellationException ||
                    (e.getCause() instanceof CancellationException)) {
                    LOGGER.debug("SSE reconnection cancelled previous connection");
                    return null;
                }
                LOGGER.error("Received exception while requesting missing features", e);
                missingFuture.complete(new HashMap<>());
                return null;
            });
        }

        if (request.projects.isEmpty() && !scriptFeatures.isEmpty()) {
            results.add(fetchScripts(request, scriptFeatures));
        }

        LOGGER.debug("Will wait for {} queries", results.size());
        return CompletableFuture.allOf(results.toArray(new CompletableFuture[0])).thenCompose(useless -> {
            results.forEach(cf -> {
                var act = cf.join();
                act.entrySet().stream()
                        .filter(entry -> Objects.nonNull(entry.getValue()) && Objects.nonNull(entry.getKey()))
                        .forEach(entry -> activation.put(entry.getKey(), entry.getValue()));
            });
            // Project snapshots may discover scripts on the first request. Fetch them once, after validation,
            // and merge last so neither their values nor their errors can be replaced by SSE activations.
            return request.projects.isEmpty()
                    ? CompletableFuture.<Map<String, Result>>completedFuture(Collections.emptyMap())
                    : fetchScripts(request, scriptFeatures);
        }).thenApply(scriptResults -> {
            activation.putAll(scriptResults);
            // ConcurrentHashMap does not support null values, therefore we switch to a simple HashMap
            var activationWithMaybeNulls = new HashMap<String, Result>();
            activation.forEach((id, result) -> {
                if (request.features.containsKey(id) || selectedProjectFeatures.contains(id)) {
                    activationWithMaybeNulls.put(id, result);
                }
            });
            request.features.values().stream().map(f -> f.feature).forEach(id -> {
                if (!activation.containsKey(id)) {
                    var errorStrategy = request.errorStrategyFor(id).orElseGet(() -> configuration.errorStrategy);
                    String errorMessage = "Missing feature in Izanami response : " + id + ". Either this feature has been deleted or your key is not authorized for it.";
                    activationWithMaybeNulls.put(id, new IzanamiResult.Error(errorStrategy, new IzanamiError(errorMessage)));
                } else {
                    activationWithMaybeNulls.put(id, activation.get(id));
                }
            });
            return new IzanamiResult(activationWithMaybeNulls, configuration.castStrategy, configuration.errorStrategy);
        });
    }

    @Override
    public ClientConfiguration configuration() {
        return configuration;
    }
}
