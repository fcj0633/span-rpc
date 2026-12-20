package probe;
import java.util.*;
public class Fixtures {
 public interface Base<T>{ T get(); void set(T x); List<T[]> nested(Map<String,List<T>> p); }
 public interface Inherited extends Base<String>{}
 public interface Specialized extends Base<String>{ @Override String get(); @Override void set(String x); void set(Integer x); }
 public interface Parent { Number n(); void blocked(); void allowed(); }
 public interface Child extends Parent { Integer n(); default void blocked() {} }
 public interface A {Number n();}
 public interface B {Integer n();}
 public interface Diamond extends A,B{}
 public interface GenericA<T>{void put(T x);}
 public interface ConcreteB{void put(String x);}
 public interface Merged extends GenericA<String>,ConcreteB{}
 public interface DefaultSpecialized extends GenericA<String>{default void put(String x){} void allowed();}
 public interface OtherGeneric<T>{T read();}
 public interface Layer<X> extends OtherGeneric<List<X>>{}
 public interface Deep extends Layer<String>{}
 interface Hidden {String ping();}
 public interface PublicChild extends Hidden{}
 public static PublicChild target(){return ()->"ok";}
 public static Class<?> hidden(){return Hidden.class;}
}
