package fr.maif.requests;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import fr.maif.ClientConfiguration;
import fr.maif.FeatureClientErrorStrategy;
import fr.maif.features.Feature;
import fr.maif.features.results.IzanamiResult;
import fr.maif.features.results.IzanamiResult.Result;
import fr.maif.features.results.IzanamiResult.Success;
import fr.maif.http.HttpRequester;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

import static fr.maif.requests.FeatureRequest.newFeatureRequest;


public class FetchFeatureService implements FeatureService {
    protected ClientConfiguration configuration;
    private static final Logger LOGGER = LoggerFactory.getLogger(FetchFeatureService.class);
    private final Cache<String, Feature<?>> cache;
    private final Optional<ScheduledExecutorService> refreshScheduler;
    private final Set<String> requestedProjects;

    public FetchFeatureService(ClientConfiguration configuration) {
        this.configuration = configuration;
        this.cache = Caffeine.newBuilder()
                .build();
        this.requestedProjects = new HashSet<>();

        if(configuration.cacheConfiguration.enabled) {
            var scheduler = Executors.newScheduledThreadPool(1);
            scheduler.scheduleAtFixedRate(
                    this::refreshCache,
                    0,
                    configuration.cacheConfiguration.refreshInterval.getSeconds(), TimeUnit.SECONDS
            );
            refreshScheduler = Optional.of(scheduler);
        } else {
            refreshScheduler = Optional.empty();
        }
    }

    private void putValuesInCache(Map<String, Feature<?>> features) {
        features.forEach(cache::put);
    }

    private void refreshCache() {
        Set<String> features = cache.asMap().keySet();
        LOGGER.debug("Refreshing cache for {}", String.join(",", features));
        if(features.isEmpty() && requestedProjects.isEmpty()) {
            return;
        }
        var request = new FeatureRequest().withFeatures(features).withProjects(requestedProjects);

        HttpRequester
                .performRequest(configuration, request)
                .thenAccept(result -> {
                    if(!result.isError()) {
                        LOGGER.debug("Received following features for cache refresh {}", String.join("," + result.value.entrySet()));
                        cache.invalidateAll();
                        putValuesInCache(result.value);
                    } else {
                        LOGGER.error("Failed to refresh cache : {}", result.error.get());
                    }
                });
    }

    @Override
    public ClientConfiguration configuration() {
        return configuration;
    }

    @Override
    public CompletableFuture<Void> disconnect() {
        refreshScheduler.ifPresent(ExecutorService::shutdown);
        return CompletableFuture.completedFuture(null);
    }

    private Result errorOrLastKnown(String id, FeatureRequest request, FeatureClientErrorStrategy<?> strategy, String message) {
        if (!strategy.lastKnownFallbackAllowed) {
            return FeatureEvaluation.error(strategy, message);
        }
        return Optional.ofNullable(cache.getIfPresent(id))
                .flatMap(feature -> FeatureEvaluation.evaluateValue(feature, request))
                .<Result>map(Success::new)
                .orElseGet(() -> FeatureEvaluation.error(strategy, message));
    }

    @Override
    public CompletableFuture<IzanamiResult> featureValues(FeatureRequest request) {
        LOGGER.debug("Feature activation request for {}", String.join(",", request.features.keySet()));
        Set<SpecificFeatureRequest> missingFeatures = new HashSet<>();
        Set<String> missingProjects = new HashSet<>(); // TODO SpecificProjectRequest ?
        Map<String, Result> activation  = new HashMap<>();

        // Identification of missing project & features
        request.getProjects().stream().forEach(project -> {
            boolean shouldIgnoreCache = !configuration.cacheConfiguration.enabled;
            if(shouldIgnoreCache || !requestedProjects.contains(project)) {
                missingProjects.add(project);
            } else {
                cache.asMap().entrySet().stream().filter(entry -> entry.getValue().projectId.map(project::equals).orElse(false)).forEach(entry -> {
                    if(!activation.containsKey(entry.getKey())) {
                        var result = FeatureEvaluation.evaluate(entry.getValue(), request);
                        if (result.isPresent()) {
                            activation.put(entry.getKey(), result.get());
                        } else if (!request.features.containsKey(entry.getKey())) {
                            missingFeatures.add(SpecificFeatureRequest.feature(entry.getKey()));
                        }
                    }
                });
            }
        });
        request.features.values()
                .forEach(f -> {
                    boolean shouldIgnoreCache = request.isCacheIgnoredFor(f.feature)
                            .orElseGet(() -> !configuration.cacheConfiguration.enabled);
                    if(shouldIgnoreCache) {
                        missingFeatures.add(f);
                    } else {
                       Optional<Feature<?>> maybeCachedFeature = Optional.ofNullable(cache.getIfPresent(f.feature));
                       if(maybeCachedFeature.isEmpty()) {
                           missingFeatures.add(f);
                       } else {
                           var feature = maybeCachedFeature.get();
                           var result = FeatureEvaluation.evaluate(feature, request);
                           if (result.isPresent()) {
                               activation.put(f.feature, result.get());
                           } else {
                               missingFeatures.add(f);
                           }

                       }
                    }
                });
        if(LOGGER.isDebugEnabled()) {
            LOGGER.debug("Some features are missing in cache: {}", missingFeatures.stream().map(f -> f.feature).collect(Collectors.joining(",")));
        }


        if(missingFeatures.isEmpty() && missingProjects.isEmpty()) {
            return CompletableFuture
                    .completedFuture(new IzanamiResult(activation, request.castStrategy.orElse(null), request.errorStrategy.orElse(configuration.errorStrategy)));
        } else {
            var missingRequest = newFeatureRequest().withSpecificFeatures(missingFeatures)
                    .withProjects(missingProjects)
                    .withErrorStrategy(request.errorStrategy.orElse(null))
                    .withCallTimeout(request.getTimeout().orElse(null))
                    .withUser(request.user)
                    .withGroups(request.groups)
                    .withContext(request.context.orElse(null))
                    .withPayload(request.payload.orElse(null));

            return HttpRequester.performRequest(configuration, missingRequest)
                    .thenApply(featureResponse -> {
                        if(featureResponse.isError()) {
                            String errorMsg = featureResponse.error.get();
                            LOGGER.error("Failed to retrieve features : {}", errorMsg);
                            missingFeatures.forEach(f -> {
                                var errorStrategy = missingRequest.errorStrategyFor(f.feature).orElseGet(() -> configuration.errorStrategy);
                                activation.put(f.feature, errorOrLastKnown(f.feature, missingRequest, errorStrategy, errorMsg));
                            });
                        } else {
                            Map<String, Feature<?>> featuresById = featureResponse.value;
                            if(!missingRequest.getProjects().isEmpty()) {
                                boolean hasProjectId = featuresById.values().stream().anyMatch(f -> f.projectId.isPresent());
                                if(hasProjectId) {
                                    // TODO deduplicate
                                    featuresById.entrySet().stream().filter(entry -> {
                                        return FeatureEvaluation.belongsToProject(entry.getValue(), missingProjects);
                                    }).forEach(entry -> {
                                        cache.put(entry.getKey(), entry.getValue());
                                        if(!activation.containsKey(entry.getKey())) {
                                            var result = FeatureEvaluation.evaluate(entry.getValue(), request);
                                            activation.put(entry.getKey(), result.orElseGet(() -> new Success(entry.getValue().active)));
                                        }
                                    });
                                    requestedProjects.addAll(missingProjects);
                                } else if (featuresById.isEmpty()) {
                                    requestedProjects.addAll(missingProjects);
                                } else {
                                    LOGGER.error("Izanami client requested flags by project, however distant Izanami instance is no in required version for this feature to work correctly. Therefore each project request will trigger an Izanami call.");
                                    featuresById.entrySet().stream().forEach(entry -> {
                                        if(!activation.containsKey(entry.getKey())) {
                                            var result = FeatureEvaluation.evaluate(entry.getValue(), request);
                                            activation.put(entry.getKey(), result.orElseGet(() -> new Success(entry.getValue().active)));
                                        }
                                    });
                                }
                            }
                            missingFeatures.forEach(f -> {
                                if(featuresById.containsKey(f.feature)) {
                                    var feature = featuresById.get(f.feature);
                                    cache.put(f.feature, feature);
                                    activation.put(f.feature, new Success(feature.active));
                                } else {
                                    var errorStrategy = request.errorStrategyFor(f.feature).orElseGet(() -> configuration.errorStrategy);
                                    String errorMessage = FeatureEvaluation.missingFeatureMessage(f.feature);
                                    activation.put(f.feature, errorOrLastKnown(f.feature, request, errorStrategy, errorMessage));
                                }
                            });
                        }
                        return new IzanamiResult(activation, request.castStrategy.orElse(configuration.castStrategy), request.errorStrategy.orElse(configuration.errorStrategy));
                    }).exceptionally(ex -> {
                        LOGGER.error("Failed to query remote Izanami", ex);
                        missingFeatures.forEach(f -> {
                            var errorStrategy = request.errorStrategyFor(f.feature).orElseGet(() -> configuration.errorStrategy);
                            String errorMessage = FeatureEvaluation.missingFeatureMessage(f.feature);
                            activation.put(f.feature, errorOrLastKnown(f.feature, request, errorStrategy, errorMessage));
                        });
                        return new IzanamiResult(activation, request.castStrategy.orElse(configuration.castStrategy), request.errorStrategy.orElse(configuration.errorStrategy));
                    });
        }
    }
}
