package consumer;
import java.util.*; import java.lang.reflect.*;
public class BridgeExtra {
 interface A<T>{T m(T x);}
 interface B {String m(String x);}
 interface C extends A<String>,B{}
 interface D extends C { @Override String m(String x); }
 interface E extends A<String>{ @Override String m(String x); }
 interface F extends E { @Override String m(String x); }
 interface G<T extends CharSequence> extends A<T>{ @Override T m(T x); }
 interface H extends G<String>{}
 interface J<T> {T get();} interface K<T extends CharSequence> extends J<T>{ T get(); } interface L extends K<String>{String get();}
 public static void main(String[]x){ for(Class<?> c:List.of(C.class,D.class,E.class,F.class,G.class,H.class,L.class)){System.out.println("--"+c.getSimpleName());for(Method m:c.getMethods())System.out.println(m+" bridge="+m.isBridge()+" default="+m.isDefault()+" generic="+m.toGenericString());}}
}
