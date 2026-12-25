package yov.husksync;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConditionalEditTest {
    @Test void preservesNullEmptyAndArbitraryVariableText() {
        for (String expected : new String[]{null, "", "#", "🗺:A B\nB:C", "null", "0"}) {
            var change = new YovDeltaOperation.Replacement(expected, ":U:😊");
            var remote = YovDeltaOperation.conditional("lang_list", change);
            assertEquals(YovDeltaOperation.Type.COMPARE_AND_SET, remote.type());
            var decoded = YovDeltaOperation.Replacement.decode(remote.operand());
            assertEquals(change, decoded);
            assertTrue(decoded.matches(expected));
            assertFalse(decoded.matches(expected + "changed"));
        }
    }

    @Test void rejectsBadBounds() {
        for (String broken : new String[]{"", "x", "0", "999:abc", "-2:hello", "00:xyz", "2147483647:e"})
            assertThrows(IllegalArgumentException.class, () -> YovDeltaOperation.Replacement.decode(broken));
    }
}
