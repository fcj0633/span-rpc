package edu.swu.fcj.spanrpc.codec;

import java.lang.invoke.MethodHandle;
import java.util.List;
import java.util.Map;

public final class BeanAccess {
    private final Class<?> beanClass;
    private final MethodHandle constructor;
    private final List<PropertySlot> properties;
    private final Map<String, Integer> names;

    BeanAccess(Class<?> beanClass, MethodHandle constructor, List<PropertySlot> properties, Map<String, Integer> names) {
        this.beanClass = beanClass;
        this.constructor = constructor;
        this.properties = List.copyOf(properties);
        this.names = Map.copyOf(names);
    }

    public Class<?> beanClass() { return beanClass; }
    public List<PropertySlot> properties() { return properties; }
    public int slotOf(String name) { return names.getOrDefault(name, -1); }
    public Object create() throws Throwable { return constructor.invoke(); }
}
