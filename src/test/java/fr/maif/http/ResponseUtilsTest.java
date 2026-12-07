package fr.maif.http;

import fr.maif.errors.IzanamiException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResponseUtilsTest {
    @Test
    void rejects_non_object_or_missing_feature_conditions() {
        for (String active : new String[] {"true", "\"value\"", "1", "null"}) {
            for (String conditions : new String[] {"", ",\"conditions\":null", ",\"conditions\":[]"}) {
                String json = "{\"flag\":{\"name\":\"flag\",\"project\":\"p\",\"active\":"
                        + active + conditions + "}}";
                assertThatThrownBy(() -> ResponseUtils.parseFeatureResponse(json))
                        .isInstanceOf(IzanamiException.class)
                        .hasMessage("Invalid feature conditions: expected an object");
            }
        }
    }
}
