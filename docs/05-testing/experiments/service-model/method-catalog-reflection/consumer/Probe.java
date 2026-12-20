package consumer;
import probe.Fixtures.*;
import probe.Fixtures;
import java.lang.reflect.*;
import java.util.*;
public class Probe {
 static void show(Class<?> c) {System.out.println("--"+c.getSimpleName()+"--"); Arrays.stream(c.getMethods()).sorted(Comparator.comparing(Method::toString)).forEach(m->System.out.printf("%s.%s%s -> %s generic=%s/%s default=%s bridge=%s synthetic=%s%n",m.getDeclaringClass().getSimpleName(),m.getName(),Arrays.toString(m.getParameterTypes()),m.getReturnType().getTypeName(),Arrays.toString(m.getGenericParameterTypes()),m.getGenericReturnType().getTypeName(),m.isDefault(),m.isBridge(),m.isSynthetic()));}
 static Object proxy(Class<?> c){return Proxy.newProxyInstance(c.getClassLoader(),new Class[]{c},(p,m,a)->{System.out.printf("handler %s.%s%s -> %s bridge=%s default=%s%n",m.getDeclaringClass().getSimpleName(),m.getName(),Arrays.toString(m.getParameterTypes()),m.getReturnType().getTypeName(),m.isBridge(),m.isDefault());return m.getReturnType()==Integer.class||m.getReturnType()==Number.class?1:null;});}
 public static void main(String[] args)throws Exception {for(Class<?> c:List.of(Inherited.class,Specialized.class,Child.class,Diamond.class,Merged.class,DefaultSpecialized.class,Deep.class,PublicChild.class))show(c);
 Specialized s=(Specialized)proxy(Specialized.class); s.set("x"); ((Base<String>)s).set("x"); s.set(1); s.get(); ((Base<String>)s).get();
 Child c=(Child)proxy(Child.class); c.n(); ((Parent)c).n(); c.blocked(); ((Parent)c).blocked();
 Diamond d=(Diamond)proxy(Diamond.class); ((A)d).n(); ((B)d).n();
 Merged m=(Merged)proxy(Merged.class); ((GenericA<String>)m).put("x"); ((ConcreteB)m).put("x");
 DefaultSpecialized z=(DefaultSpecialized)proxy(DefaultSpecialized.class);z.put("x");((GenericA<String>)z).put("x");
 Method p=PublicChild.class.getMethod("ping"); Object target=Fixtures.target(); System.out.println("access declaring="+p.getDeclaringClass().getSimpleName()+" canAccess="+p.canAccess(target));try{p.invoke(target);}catch(IllegalAccessException e){System.out.println("direct invocation="+e.getClass().getSimpleName());}System.out.println("trySetAccessible="+p.trySetAccessible()+" result="+p.invoke(target));
 }
}
