import java.lang.reflect.*;
import java.util.*;
public class ReflectionProbe {
  public static class User {}
  public static class Box<T> { public T value; }
  public static class Outer<T> { public class Inner<U> { public T outer; public U inner; } public static class Nested<U> { public U value; } }
  interface Base<T> { Map<String,List<T[]>> nested(); Box<T> box(); }
  interface Svc extends Base<User> { Outer<String>.Inner<Integer> first(); Outer<Long>.Inner<Integer> second(); Outer.Nested<User> staticNested(); List<?> wildcard(); List raw(); }
  public static void main(String[] args) throws Exception {
    System.out.println("base edge="+Svc.class.getGenericInterfaces()[0]);
    for(String name: List.of("nested","box","first","second","staticNested","wildcard","raw")) {
      Method m=Svc.class.getMethod(name); Type t=m.getGenericReturnType();
      System.out.println(name+" raw="+m.getReturnType().getTypeName()+" declaration="+t.getTypeName());
      if(t instanceof ParameterizedType p) System.out.println("  owner="+p.getOwnerType()+" args="+Arrays.toString(p.getActualTypeArguments()));
    }
    var a=(ParameterizedType)Svc.class.getMethod("first").getGenericReturnType(); var b=(ParameterizedType)Svc.class.getMethod("second").getGenericReturnType();
    if(a.equals(b)||!a.getRawType().equals(b.getRawType())||!Arrays.equals(a.getActualTypeArguments(),b.getActualTypeArguments())||a.getOwnerType().equals(b.getOwnerType())) throw new AssertionError("owner distinction lost");
    System.out.println("owner collision if ignored: confirmed");
  }
}
