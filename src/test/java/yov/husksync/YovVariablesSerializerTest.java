package yov.husksync;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class YovVariablesSerializerTest {
    @Test
    void acceptsEmptyAndNormalizesValidKeys() {
        assertTrue(YovVariablesSerializer.decode("{\"variables\":{}}").getVariables().isEmpty());
        var data = YovVariablesSerializer.decode("{\"variables\":{\" CoinS \":\"200\",\"имя\":\"Иван\"}}");
        assertEquals(Map.of("coins", "200", "имя", "Иван"), data.getVariables());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "null", "{}", "{invalid", "{\"variables\":null}", "{\"variables\":[]}",
            "{\"variables\":{\"x\":null}}", "{\"variables\":{\" \":\"1\"}}",
            "{\"variables\":{\"Coins\":\"123\",\"coins\":\"456\"}}",
            "{\"variables\":{\"x\":\"123\",\"x\":\"456\"}}",
            "{\"variables\":{},\"variables\":{}}", "{\"variables\":{}} {}"
    })
    void malformedSectionsCannotBeReplacedWithDefaults(String payload) {
        assertThrows(IllegalArgumentException.class, () -> YovVariablesSerializer.decode(payload));
        var serializer = new YovVariablesSerializer(null);
        var marker = serializer.deserialize(payload);
        assertThrows(IllegalStateException.class, marker::getVariables);
        assertThrows(IllegalStateException.class, () -> serializer.serialize(marker));
    }

    @Test
    void invalidReplacementLeavesPreviousMapIntact() {
        var data = new YovVariablesData(Map.of("coins", "500"));
        assertThrows(IllegalArgumentException.class,
                () -> data.setVariables(Map.of("Coins", "1", "coins", "2")));
        assertEquals(Map.of("coins", "500"), data.getVariables());
    }
}
