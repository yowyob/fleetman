package com.yowyob.fleet.testsupport;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.TreeMap;

/** Reads every public no-argument accessor of an object (getX/isX/record components). */
public final class Accessors {

    private Accessors() {
    }

    public static Map<String, Object> read(Object target) {
        Map<String, Object> values = new TreeMap<>();
        for (Method m : target.getClass().getMethods()) {
            if (m.getParameterCount() != 0 || Modifier.isStatic(m.getModifiers())
                    || m.getDeclaringClass() == Object.class || m.getReturnType() == void.class) {
                continue;
            }
            String n = m.getName();
            boolean accessor = n.startsWith("get") || n.startsWith("is")
                    || (target.getClass().isRecord() && !n.equals("hashCode") && !n.equals("toString"));
            if (!accessor) continue;
            try {
                values.put(n, m.invoke(target));
            } catch (ReflectiveOperationException e) {
                throw new AssertionError("Accessor " + n + " failed", e);
            }
        }
        return values;
    }
}
