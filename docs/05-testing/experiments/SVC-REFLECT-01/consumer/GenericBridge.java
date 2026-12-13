package consumer;
import java.lang.reflect.*; import java.util.*;
public class GenericBridge {
 interface P<T>{<U> T m(U v); void other();}
 interface C extends P<String>{@Override <V> String m(V v);}
 interface RawP<T>{T m(List<T> v);}
 interface RawC extends RawP<String>{@Override String m(List v);}
 interface P2<T>{<U> T m(T v,U u);}
 interface C2 extends P2<String>{@Override <V> String m(String v,V u);}
 public static void main(String[] args){for(Class<?> c:List.of(C.class,RawC.class,C2.class)){System.out.println("--"+c.getSimpleName());for(Method m:c.getMethods())System.out.println(m.toGenericString()+" bridge="+m.isBridge());try{ResolutionProbe.aliases(c);}catch(AssertionError e){System.out.println("exact-shape-only matcher fails: "+e.getMessage());}}}
}
