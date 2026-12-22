package com.yowyob.fleet.testsupport;

import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Mocks whose unstubbed reactive methods complete empty (Mono.empty / Flux.empty) instead of
 * returning null, so a test only stubs the calls that matter for the rule under test.
 */
public final class Reactive {

    public static final Answer<Object> EMPTY = Reactive::answer;

    private Reactive() {
    }

    public static <T> T mock(Class<T> type) {
        return Mockito.mock(type, Mockito.withSettings().defaultAnswer(EMPTY).lenient());
    }

    private static Object answer(InvocationOnMock inv) throws Throwable {
        Class<?> rt = inv.getMethod().getReturnType();
        if (rt == Mono.class) return Mono.empty();
        if (rt == Flux.class) return Flux.empty();
        return Mockito.RETURNS_DEFAULTS.answer(inv);
    }
}
