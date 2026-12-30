package tech.starryapi.proxy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * One event of an HTTP exchange that crosses between the host and a plugin, in either direction ({@link PluginUpstream}
 * answers a request this way, and {@link PluginEgress} hands a plugin the answer of a remote server this way). An
 * exchange is one {@link Head} followed by zero or more {@link Data} chunks; a body is never buffered whole on the way.
 *
 * <p>Failure is told by the stream, not by an event: a stream that fails before its {@link Head} has no answer at all, one
 * that fails after it has an answer that was cut short.
 */
public sealed interface PluginWireEvent {

    /**
     * The status line and the headers of the answer. Names keep the case they were written in, and every lookup of one, in
     * {@link #headers()} as well as in {@link #header} and {@link #headers(String)}, is case-insensitive: HTTP header names
     * are, and a server that answers {@code Retry-After} is no less the server that answers {@code retry-after}. Two names that
     * differ only in case are one header, with the values of both.
     */
    record Head(int status, Map<String, List<String>> headers) implements PluginWireEvent {

        /** @throws IllegalArgumentException when {@code status} is not an HTTP status code (100 to 599) */
        public Head {
            if (status < 100 || status > 599) {
                throw new IllegalArgumentException("HTTP status out of range: " + status);
            }
            headers = immutableCopy(headers);
        }

        /** The first value of the header {@code name}, in any case, or null when the answer has none. */
        public String header(String name) {
            List<String> values = headers(name);
            return values.isEmpty() ? null : values.getFirst();
        }

        /** The values of the header {@code name}, in any case, in the order they were given; empty when the answer has none. */
        public List<String> headers(String name) {
            List<String> values = name == null ? null : headers.get(name);
            return values == null ? List.of() : values;
        }

        /** The names of the headers and no value: an answer carries cookies and credentials, and an event ends up in logs and failure messages. */
        @Override
        public String toString() {
            return "Head[status=" + status + ", headers=" + headers.keySet() + "]";
        }

        /** Equal when the status and the headers are, and the case of the names is no difference: they are the same headers. */
        @Override
        public boolean equals(Object other) {
            return other instanceof Head head && status == head.status && lowerCased().equals(head.lowerCased());
        }

        @Override
        public int hashCode() {
            return 31 * status + lowerCased().hashCode();
        }

        /** The headers by lower-case name: what equality and the hash code read, so that they agree whatever case the names were written in. */
        private Map<String, List<String>> lowerCased() {
            Map<String, List<String>> view = new HashMap<>(headers.size() * 2);
            headers.forEach((name, values) -> view.put(name.toLowerCase(Locale.ROOT), values));
            return view;
        }

        private static Map<String, List<String>> immutableCopy(Map<String, List<String>> source) {
            if (source == null || source.isEmpty()) {
                return Map.of();
            }
            Map<String, List<String>> copy = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            source.forEach((name, values) -> {
                List<String> merged = copy.computeIfAbsent(Objects.requireNonNull(name, "header name"), key -> new ArrayList<>());
                if (values != null) {
                    merged.addAll(values);
                }
            });
            copy.replaceAll((name, values) -> List.copyOf(values));
            return Collections.unmodifiableMap(copy);
        }
    }

    /** A chunk of the body. The array is copied on the way in and on the way out, so neither side can change what the other holds. */
    record Data(byte[] bytes) implements PluginWireEvent {

        public Data {
            bytes = Objects.requireNonNull(bytes, "bytes").clone();
        }

        @Override
        public byte[] bytes() {
            return bytes.clone();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Data data && java.util.Arrays.equals(bytes, data.bytes);
        }

        @Override
        public int hashCode() {
            return java.util.Arrays.hashCode(bytes);
        }

        /** The length only: a body can hold a prompt or a token, and an event ends up in logs and failure messages. */
        @Override
        public String toString() {
            return "Data[length=" + bytes.length + "]";
        }
    }
}
