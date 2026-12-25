package yov.husksync;

import java.math.BigDecimal;
import java.util.Objects;

public record YovDeltaOperation(Type type, String variable, String operand) {

    public YovDeltaOperation {
        type = Objects.requireNonNull(type, "type");
        switch (type) {
            case SET, COMPARE_AND_SET -> {
                if (variable == null || variable.isBlank()) {
                    throw new IllegalArgumentException("SET requires a variable name.");
                }
                Objects.requireNonNull(operand, "SET requires a value.");
            }
            case DELETE -> {
                if (variable == null || variable.isBlank()) {
                    throw new IllegalArgumentException("DELETE requires a variable name.");
                }
                operand = null;
            }
            case ADD, REMOVE -> {
                if (variable == null || variable.isBlank()) {
                    throw new IllegalArgumentException(type + " requires a variable name.");
                }
                if (operand == null) {
                    throw new IllegalArgumentException(type + " requires an amount.");
                }
                // Parse once on the owner, after checking its configured input limit.
            }
            case CLEAR, READ -> {
                variable = null;
                operand = null;
            }
        }
    }

    public static YovDeltaOperation set(String variable, String value) {
        return new YovDeltaOperation(Type.SET, variable, value);
    }

    /** One length-prefixed pair, including a distinct encoding for an absent variable. */
    public record Replacement(String expected, String value) {
        public Replacement { Objects.requireNonNull(value); }
        String encode() {
            return (expected == null ? "-1:" : expected.length() + ":" + expected) + value;
        }
        public static Replacement decode(String input) {
            int boundary = input.indexOf(':');
            if (boundary < 1 || boundary > 10) throw new IllegalArgumentException("Invalid conditional edit");
            int length = Integer.parseInt(input.substring(0, boundary));
            int start = boundary + 1;
            if (length < -1 || length > input.length() - start || !input.substring(0, boundary).equals(Integer.toString(length)))
                throw new IllegalArgumentException("Invalid conditional edit length");
            return new Replacement(length == -1 ? null : input.substring(start, start + length),
                    input.substring(start + Math.max(length, 0)));
        }
        public boolean matches(String current) { return Objects.equals(current, expected); }
    }

    public static YovDeltaOperation conditional(String variable, Replacement change) {
        return new YovDeltaOperation(Type.COMPARE_AND_SET, variable, change.encode());
    }

    public static YovDeltaOperation delete(String variable) {
        return new YovDeltaOperation(Type.DELETE, variable, null);
    }

    public static YovDeltaOperation add(String variable, BigDecimal amount) {
        return new YovDeltaOperation(Type.ADD, variable, amount.toString());
    }

    public static YovDeltaOperation remove(String variable, BigDecimal amount) {
        return new YovDeltaOperation(Type.REMOVE, variable, amount.toString());
    }

    public static YovDeltaOperation clear() {
        return new YovDeltaOperation(Type.CLEAR, null, null);
    }

    static YovDeltaOperation read() {
        return new YovDeltaOperation(Type.READ, null, null);
    }

    public enum Type {
        SET,
        DELETE,
        ADD,
        REMOVE,
        CLEAR,
        READ,
        COMPARE_AND_SET
    }
}
