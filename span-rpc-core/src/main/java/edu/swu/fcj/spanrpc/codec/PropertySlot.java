package edu.swu.fcj.spanrpc.codec;

import edu.swu.fcj.spanrpc.model.TypeShape;
import java.lang.invoke.MethodHandle;

public final class PropertySlot {
    private final String name;
    private final TypeShape type;
    private final MethodHandle read;
    private final MethodHandle write;

    PropertySlot(String name, TypeShape type, MethodHandle read, MethodHandle write) {
        this.name = name;
        this.type = type;
        this.read = read;
        this.write = write;
    }

    public String name() { return name; }
    public TypeShape type() { return type; }
    public Object get(Object bean) throws Throwable { return read.invoke(bean); }
    public void set(Object bean, Object value) throws Throwable { write.invoke(bean, value); }
}
