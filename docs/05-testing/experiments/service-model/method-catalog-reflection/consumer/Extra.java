package consumer;
import java.util.*;
import java.lang.reflect.*;
public class Extra {
 interface Over<T>{void f(T x); void f(String x);}
 interface OverString extends Over<String>{}
 interface P { default Number n(){return 1;} }
 interface ReAbstract extends P { Integer n(); }
 interface R<T> { void x(List<T> v); }
 interface R2 { void x(List<String> v); }
 interface R3 extends R<String>,R2{}
 interface Raw { void x(List v); }
 interface Typed { void x(List<String> v); }
 interface Both extends Raw,Typed{}
 interface G<T>{ <X extends T> X r(X v); }
 interface GS extends G<String>{}
 interface A<T> { T a(); }
 interface B { String a(); }
 interface AB extends A<String>,B{}
 interface Var {void f(String... v);}
 interface Arr {void f(String[] v);}
 interface VarArr extends Var,Arr{}
 public static void main(String[] z) {for(Class<?> c:List.of(OverString.class,ReAbstract.class,R3.class,Both.class,GS.class,AB.class,VarArr.class)) {System.out.println("--"+c.getSimpleName()+"--");for(Method m:c.getMethods())System.out.printf("%s raw=%s generic=%s ret=%s varargs=%s bridge=%s default=%s%n",m.getDeclaringClass().getSimpleName()+"."+m.getName(),Arrays.toString(m.getParameterTypes()),Arrays.toString(m.getGenericParameterTypes()),m.getGenericReturnType(),m.isVarArgs(),m.isBridge(),m.isDefault());}}
}
