package com.sympauthy.testcontainers.flow;

import java.util.ArrayList;
import java.util.List;

/** Reads the values of a parsed Flow API response the way every step resource does. */
final class FlowValues {

    private FlowValues() {
    }

    /** The value as a string, or {@code null} when it is absent. */
    static String str(Object value) {
        return value == null ? null : value.toString();
    }

    /**
     * The value's elements as strings, in order and without the {@code null}s, or an empty list when the
     * value is not a list. The list is immutable.
     */
    static List<String> strings(Object value) {
        List<String> strings = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object element : list) {
                if (element != null) {
                    strings.add(element.toString());
                }
            }
        }
        return List.copyOf(strings);
    }
}
