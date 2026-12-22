package yov.defaults;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DefaultVariablesTest {
    @Test
    void acceptsQuotedNullAndScalarValues() {
        assertDoesNotThrow(() -> DefaultVariables.validateMapping("""
                player_variables:
                  literal: "null"
                  number: 123
                  empty: ""
                  flag: true
                """));
        assertDoesNotThrow(() -> DefaultVariables.validateMapping("player_variables: {}"));
    }

    @Test
    void detectsValuesWhichBukkitWouldSilentlyDrop() {
        for (String invalid : new String[]{"player_variables: null", "player_variables: {x: 1, x: 2}",
                "player_variables: {watch: null}", "player_variables: {null: 5}",
                "player_variables: {}\nplayer_variables: {}"}) {
            assertThrows(IllegalArgumentException.class, () -> DefaultVariables.validateMapping(invalid));
        }
    }
}
