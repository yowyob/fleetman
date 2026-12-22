package com.yowyob.fleet.testsupport;

import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.FetchSpec;
import org.springframework.r2dbc.core.RowsFetchSpec;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Small in-memory stand-in for {@link DatabaseClient}: SQL statements are matched by fragment
 * (the last registered matching rule wins) and return canned rows or update counts. Every
 * executed statement is recorded with its bindings so tests can assert on side effects.
 */
public final class FakeDb {

    private record Rule(String fragment, List<Map<String, Object>> rows, Long updated, RuntimeException error) {
    }

    /** A statement that reached a terminal operation (one/all/first/rowsUpdated/then). */
    public record Executed(String sql, Map<String, Object> bindings) {
    }

    private final List<Rule> rules = new ArrayList<>();
    private final List<Executed> executed = new ArrayList<>();
    public final DatabaseClient client = Mockito.mock(DatabaseClient.class, this::answerClient);

    /** Rows returned by any statement containing {@code fragment}. */
    @SafeVarargs
    public final FakeDb on(String fragment, Map<String, Object>... rows) {
        rules.add(new Rule(fragment, Arrays.asList(rows), null, null));
        return this;
    }

    public FakeDb onRows(String fragment, List<Map<String, Object>> rows) {
        rules.add(new Rule(fragment, rows, null, null));
        return this;
    }

    /** Update count returned by statements containing {@code fragment}. */
    public FakeDb onUpdate(String fragment, long count) {
        rules.add(new Rule(fragment, List.of(), count, null));
        return this;
    }

    /** Statements containing {@code fragment} fail with {@code error}. */
    public FakeDb onError(String fragment, RuntimeException error) {
        rules.add(new Rule(fragment, List.of(), null, error));
        return this;
    }

    public List<Executed> executed() {
        return executed;
    }

    public boolean ran(String fragment) {
        return executed.stream().anyMatch(e -> e.sql().contains(fragment));
    }

    public Executed last(String fragment) {
        for (int i = executed.size() - 1; i >= 0; i--) {
            if (executed.get(i).sql().contains(fragment)) return executed.get(i);
        }
        throw new AssertionError("No statement containing: " + fragment + " in " + executed);
    }

    /** Builds a row map from alternating key/value pairs (null values allowed). */
    public static Map<String, Object> row(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) map.put((String) kv[i], kv[i + 1]);
        return map;
    }

    private Rule match(String sql) {
        for (int i = rules.size() - 1; i >= 0; i--) {
            if (sql.contains(rules.get(i).fragment())) return rules.get(i);
        }
        return null;
    }

    private Object answerClient(InvocationOnMock inv) throws Throwable {
        String name = inv.getMethod().getName();
        if (name.equals("sql")) {
            Object arg = inv.getArgument(0);
            String sql = arg instanceof Supplier<?> s ? String.valueOf(s.get()) : String.valueOf(arg);
            return spec(sql);
        }
        return Mockito.RETURNS_DEFAULTS.answer(inv);
    }

    private DatabaseClient.GenericExecuteSpec spec(String sql) {
        Map<String, Object> bindings = new LinkedHashMap<>();
        DatabaseClient.GenericExecuteSpec[] self = new DatabaseClient.GenericExecuteSpec[1];
        self[0] = Mockito.mock(DatabaseClient.GenericExecuteSpec.class, inv -> {
            String name = inv.getMethod().getName();
            switch (name) {
                case "bind" -> {
                    bindings.put(String.valueOf((Object) inv.getArgument(0)), inv.getArgument(1));
                    return self[0];
                }
                case "bindNull" -> {
                    bindings.put(String.valueOf((Object) inv.getArgument(0)), null);
                    return self[0];
                }
                case "fetch" -> {
                    return fetchSpec(sql, bindings, m -> m);
                }
                case "map" -> {
                    Object fn = inv.getArgument(0);
                    return fetchSpec(sql, bindings, rowMap -> {
                        Row r = row(rowMap);
                        if (fn instanceof BiFunction<?, ?, ?> bf) {
                            @SuppressWarnings("unchecked")
                            BiFunction<Row, RowMetadata, Object> f = (BiFunction<Row, RowMetadata, Object>) bf;
                            return f.apply(r, Mockito.mock(RowMetadata.class));
                        }
                        @SuppressWarnings("unchecked")
                        Function<Object, Object> f = (Function<Object, Object>) fn;
                        return f.apply(r);
                    });
                }
                case "mapValue" -> {
                    Class<?> type = inv.getArgument(0);
                    return fetchSpec(sql, bindings, rowMap -> convert(rowMap.values().iterator().next(), type));
                }
                case "then" -> {
                    return Mono.defer(() -> {
                        Rule rule = record(sql, bindings);
                        return rule != null && rule.error() != null ? Mono.error(rule.error()) : Mono.empty();
                    });
                }
                default -> {
                    if (inv.getMethod().getReturnType().isInstance(self[0])) return self[0];
                    return Mockito.RETURNS_DEFAULTS.answer(inv);
                }
            }
        });
        return self[0];
    }

    private Rule record(String sql, Map<String, Object> bindings) {
        executed.add(new Executed(sql, new LinkedHashMap<>(bindings)));
        return match(sql);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private FetchSpec<Object> fetchSpec(String sql, Map<String, Object> bindings,
                                        Function<Map<String, Object>, Object> mapper) {
        FetchSpec spec = Mockito.mock(FetchSpec.class, inv -> {
            String name = inv.getMethod().getName();
            Supplier<Flux<Object>> rows = () -> {
                Rule rule = record(sql, bindings);
                if (rule != null && rule.error() != null) return Flux.error(rule.error());
                List<Map<String, Object>> data = rule == null ? List.of() : rule.rows();
                return Flux.fromIterable(data).map(mapper::apply);
            };
            return switch (name) {
                case "one", "first" -> Mono.defer(() -> rows.get().next());
                case "all" -> Flux.defer(rows);
                case "rowsUpdated" -> Mono.defer(() -> {
                    Rule rule = record(sql, bindings);
                    if (rule != null && rule.error() != null) return Mono.error(rule.error());
                    return Mono.just(rule == null || rule.updated() == null ? 1L : rule.updated());
                });
                default -> Mockito.RETURNS_DEFAULTS.answer(inv);
            };
        });
        return (FetchSpec<Object>) spec;
    }

    /** Wraps a map as an R2DBC row (get by name, with light type conversion). */
    public static Row row(Map<String, Object> values) {
        List<String> keys = new ArrayList<>(values.keySet());
        return Mockito.mock(Row.class, inv -> {
            String name = inv.getMethod().getName();
            if (!name.equals("get")) return Mockito.RETURNS_DEFAULTS.answer(inv);
            Object key = inv.getArgument(0);
            Object value = key instanceof Integer idx ? values.get(keys.get(idx)) : values.get(key);
            if (inv.getArguments().length == 2) return convert(value, inv.getArgument(1));
            return value;
        });
    }

    static Object convert(Object value, Class<?> type) {
        if (value == null || type == null || type.isInstance(value)) return value;
        if (value instanceof Number n) {
            if (type == Long.class || type == long.class) return n.longValue();
            if (type == Integer.class || type == int.class) return n.intValue();
            if (type == Double.class || type == double.class) return n.doubleValue();
            if (type == BigDecimal.class) return new BigDecimal(n.toString());
            if (type == Short.class) return n.shortValue();
        }
        if (type == String.class) return value.toString();
        return value;
    }

    /** Convenience: a {@link RowsFetchSpec}-free check used by some tests. */
    public int count(String fragment) {
        return (int) executed.stream().filter(e -> e.sql().contains(fragment)).count();
    }
}
