package fr.maif.requests;

import fr.maif.FeatureClientErrorStrategy;
import fr.maif.errors.IzanamiError;
import fr.maif.features.Feature;
import fr.maif.features.results.IzanamiResult;
import fr.maif.features.values.FeatureValue;
import fr.maif.features.values.NullValue;

import java.util.Optional;
import java.util.Set;

final class FeatureEvaluation {
    private FeatureEvaluation() {
    }

    static Optional<IzanamiResult.Result> evaluate(Feature<?> feature, FeatureRequest request) {
        Optional<? extends FeatureValue> value = evaluateValue(feature, request);
        if (value == null) {
            // A null Optional represents a null value; an empty Optional requires remote evaluation.
            return Optional.of(new IzanamiResult.Success(new NullValue()));
        }
        return value.map(IzanamiResult.Success::new);
    }

    static Optional<? extends FeatureValue> evaluateValue(Feature<?> feature, FeatureRequest request) {
        return feature.value(request.context.orElse(null), request.user, request.groups);
    }

    static boolean belongsToProject(Feature<?> feature, Set<String> projects) {
        return feature.projectId.filter(projects::contains).isPresent();
    }

    static String missingFeatureMessage(String feature) {
        return "Missing feature in Izanami response : " + feature
                + ". Either this feature has been deleted or your key is not authorized for it.";
    }

    static IzanamiResult.Error error(FeatureClientErrorStrategy<?> strategy, String message) {
        return new IzanamiResult.Error(strategy, new IzanamiError(message));
    }
}
