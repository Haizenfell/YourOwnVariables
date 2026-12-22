package yov.placeholder;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static yov.placeholder.RoundedPlaceholder.round;

class RoundedPlaceholderTest {
    @Test
    void exactFitAndRoundingCarry() {
        assertEquals("123", round("123", 0, 3));
        assertEquals("12", round("12", 0, 3));
        assertEquals("-12", round("-12", 0, 3));
        assertEquals("null", round("999.9", 0, 3));
        assertEquals("10.00", round("9.995", 2, 5));
        assertEquals("-1.01", round("-1.005", 2, 5));
        assertEquals("null", round("9.995", 2, 4));
    }

    @Test
    void refuseExtremeScalesAndInvalidValues() {
        for (String value : new String[]{null, "nan", "0.1.2", "1e2147483647", "1e-2147483647"}) {
            assertEquals("null", round(value, 2, 16384));
        }
    }
}
