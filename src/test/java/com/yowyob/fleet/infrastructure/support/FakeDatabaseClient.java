package com.yowyob.fleet.infrastructure.support;

import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.FetchSpec;
import org.springframework.r2dbc.core.RowsFetchSpec;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Minimal in-memory stand-in for Spring's {@link DatabaseClient}: records each SQL statement and its
 * bindings, and answers queries with canned rows chosen by a substring of the SQL.
 */
public final class FakeDatabaseClient {

    /** One executed statement with its named bindings (null bindings are stored as null). */
    public record Executed(String sql, Map<String, Object> binds) {}

    private final DatabaseClient client = mock(DatabaseClient.class);
    private final Map<String, List<Map<String, Object>>> rowsBySqlFragment = new LinkedHashMap<>();
    private final Map<String, Long> updatedBySqlFragment = new LinkedHashMap<>();
    private final Map<String, Throwable> errorBySqlFragment = new LinkedHashMap<>();
    public final List<Executed> executed = new ArrayList<>();
    private long defaultRowsUpdated = 1;

    public FakeDatabaseClient() {
        when(client.sql(anyString())).thenAnswer(inv -> spec(inv.getArgument(0)));
    }

    public DatabaseClient client() {
        return client;
    }

    /** Rows returned for any statement whose SQL contains {@code fragment} (first match wins). */
    public FakeDatabaseClient rows(String fragment, List<Map<String, Object>> rows) {
        rowsBySqlFragment.put(fragment, rows);
        return this;
    }

    public FakeDatabaseClient updated(String fragment, long count) {
        updatedBySqlFragment.put(fragment, count);
        return this;
    }

    public FakeDatabaseClient error(String fragment, Throwable error) {
        errorBySqlFragment.put(fragment, error);
        return this;
    }

    public FakeDatabaseClient defaultRowsUpdated(long count) {
        this.defaultRowsUpdated = count;
        return this;
    }

    public static Map<String, Object> row(Object... keyValues) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            m.put((String) keyValues[i], keyValues[i + 1]);
        }
        return m;
    }

    public Executed last() {
        return executed.get(executed.size() - 1);
    }

    public Executed find(String fragment) {
        return executed.stream().filter(e -> e.sql().contains(fragment)).findFirst()
                .orElseThrow(() -> new AssertionError("No SQL executed containing: " + fragment + " in " + executed));
    }

    private <V> V match(Map<String, V> map, String sql, V fallback) {
        return map.entrySet().stream().filter(e -> sql.contains(e.getKey())).map(Map.Entry::getValue)
                .findFirst().orElse(fallback);
    }

    private static Row toRow(Map<String, Object> values) {
        Row row = mock(Row.class);
        when(row.get(anyString(), any(Class.class))).thenAnswer(inv -> convert(values.get((String) inv.getArgument(0)), inv.getArgument(1)));
        when(row.get(anyString())).thenAnswer(inv -> values.get((String) inv.getArgument(0)));
        return row;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object convert(Object value, Class<?> type) {
        if (value == null || type.isInstance(value)) return value;
        if (value instanceof Number n) {
            if (type == Long.class) return n.longValue();
            if (type == Integer.class) return n.intValue();
            if (type == Double.class) return n.doubleValue();
            if (type == java.math.BigDecimal.class) return new java.math.BigDecimal(n.toString());
        }
        return value;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private DatabaseClient.GenericExecuteSpec spec(String sql) {
        Map<String, Object> binds = new LinkedHashMap<>();
        executed.add(new Executed(sql, binds));
        DatabaseClient.GenericExecuteSpec spec = mock(DatabaseClient.GenericExecuteSpec.class);
        when(spec.bind(anyString(), any())).thenAnswer(inv -> {
            binds.put(inv.getArgument(0), inv.getArgument(1));
            return spec;
        });
        when(spec.bindNull(anyString(), any())).thenAnswer(inv -> {
            binds.put(inv.getArgument(0), null);
            return spec;
        });
        Throwable error = match(errorBySqlFragment, sql, null);
        List<Map<String, Object>> rows = match(rowsBySqlFragment, sql, List.of());
        long updated = match(updatedBySqlFragment, sql, defaultRowsUpdated);

        when(spec.map(any(Function.class))).thenAnswer(inv -> {
            Function fn = inv.getArgument(0);
            return rowsSpec(error, () -> rows.stream().map(r -> fn.apply(toRow(r))).toList());
        });
        when(spec.map(any(BiFunction.class))).thenAnswer(inv -> {
            BiFunction fn = inv.getArgument(0);
            return rowsSpec(error, () -> rows.stream().map(r -> fn.apply(toRow(r), mock(RowMetadata.class))).toList());
        });
        FetchSpec<Map<String, Object>> fetch = mock(FetchSpec.class);
        when(fetch.rowsUpdated()).thenAnswer(inv -> error != null ? Mono.error(error) : Mono.just(updated));
        when(fetch.all()).thenAnswer(inv -> error != null ? Flux.error(error) : Flux.fromIterable(rows));
        when(fetch.one()).thenAnswer(inv -> error != null ? Mono.error(error) : Mono.justOrEmpty(rows.stream().findFirst()));
        when(fetch.first()).thenAnswer(inv -> error != null ? Mono.error(error) : Mono.justOrEmpty(rows.stream().findFirst()));
        when(spec.fetch()).thenReturn(fetch);
        when(spec.then()).thenAnswer(inv -> error != null ? Mono.error(error) : Mono.empty());
        return spec;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static RowsFetchSpec rowsSpec(Throwable error, java.util.function.Supplier<List> mapped) {
        RowsFetchSpec s = mock(RowsFetchSpec.class);
        when(s.all()).thenAnswer(inv -> error != null ? Flux.error(error)
                : Flux.defer(() -> Flux.fromIterable((List<Object>) mapped.get().stream().filter(java.util.Objects::nonNull).toList())));
        when(s.one()).thenAnswer(inv -> error != null ? Mono.error(error)
                : Mono.defer(() -> Mono.justOrEmpty(((List<Object>) mapped.get()).stream().filter(java.util.Objects::nonNull).findFirst())));
        when(s.first()).thenAnswer(inv -> error != null ? Mono.error(error)
                : Mono.defer(() -> Mono.justOrEmpty(((List<Object>) mapped.get()).stream().filter(java.util.Objects::nonNull).findFirst())));
        return s;
    }
}
