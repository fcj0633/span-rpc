package consumer;
import java.lang.reflect.*;
import java.util.*;
import probe.Fixtures.*;
public class ResolutionProbe {
 static String shape(Type t,Map<TypeVariable<?>,String> e){
  if(t instanceof TypeVariable<?> v)return e.getOrDefault(v,v.getGenericDeclaration()+":"+v.getName());
  if(t instanceof ParameterizedType p)return p.getRawType().getTypeName()+"<"+String.join(",",Arrays.stream(p.getActualTypeArguments()).map(a->shape(a,e)).toList())+">";
  if(t instanceof GenericArrayType a)return shape(a.getGenericComponentType(),e)+"[]";
  if(t instanceof Class<?> c)return c.isArray()?shape(c.getComponentType(),e)+"[]":c.getName();
  return t.getTypeName();
 }
 static void walk(Class<?> c,Map<TypeVariable<?>,String> e,Map<Class<?>,Map<TypeVariable<?>,String>> all){
  if(all.putIfAbsent(c,Map.copyOf(e))!=null){if(!all.get(c).equals(e))throw new AssertionError("conflicting binding");return;}
  for(Type t:c.getGenericInterfaces()){Class<?> p=t instanceof ParameterizedType pt?(Class<?>)pt.getRawType():(Class<?>)t;Map<TypeVariable<?>,String> next=new HashMap<>();if(t instanceof ParameterizedType pt){Type[] a=pt.getActualTypeArguments();TypeVariable<?>[] v=p.getTypeParameters();for(int i=0;i<v.length;i++)next.put(v[i],shape(a[i],e));}walk(p,next,all);}
 }
 static Map<Class<?>,Map<TypeVariable<?>,String>> env(Class<?> root){Map<Class<?>,Map<TypeVariable<?>,String>> all=new HashMap<>();walk(root,Map.of(),all);return all;}
 static List<String> params(Method m,Map<Class<?>,Map<TypeVariable<?>,String>> env){return Arrays.stream(m.getGenericParameterTypes()).map(t->shape(t,env.get(m.getDeclaringClass()))).toList();}
 static void aliases(Class<?> root){var e=env(root);for(Method b:root.getMethods()){if(!b.isBridge())continue;List<Method> hits=new ArrayList<>();for(Class<?> a:e.keySet()){if(a==b.getDeclaringClass()||!a.isAssignableFrom(b.getDeclaringClass()))continue;for(Method o:a.getDeclaredMethods()){if(o.isBridge()||o.isSynthetic()||Modifier.isStatic(o.getModifiers())||!Modifier.isPublic(o.getModifiers())||!o.getName().equals(b.getName())||!Arrays.equals(o.getParameterTypes(),b.getParameterTypes())||o.getReturnType()!=b.getReturnType())continue;for(Method c:b.getDeclaringClass().getDeclaredMethods()){if(c.isBridge()||c.isSynthetic()||!Modifier.isPublic(c.getModifiers())||Modifier.isStatic(c.getModifiers())||!c.getName().equals(b.getName())||!params(o,e).equals(params(c,e))||!b.getReturnType().isAssignableFrom(c.getReturnType()))continue;if(!hits.contains(c))hits.add(c);}}}System.out.println(root.getSimpleName()+" bridge="+b.getName()+Arrays.toString(b.getParameterTypes())+" targets="+hits.stream().map(m->m.getName()+Arrays.toString(m.getParameterTypes())+"/"+m.getReturnType().getSimpleName()+" default="+m.isDefault()).toList());if(hits.size()!=1)throw new AssertionError("ambiguous");}}
 public static void main(String[] args){for(Class<?> c:List.of(Inherited.class,Deep.class,Extra.OverString.class,Merged.class)){var e=env(c);for(Method m:c.getMethods())System.out.println(c.getSimpleName()+" "+m.getName()+Arrays.toString(m.getParameterTypes())+" => "+params(m,e)+" -> "+shape(m.getGenericReturnType(),e.get(m.getDeclaringClass())));}
 for(Class<?> c:List.of(Specialized.class,Child.class,DefaultSpecialized.class,Extra.ReAbstract.class,BridgeExtra.D.class,BridgeExtra.H.class,BridgeExtra.L.class))aliases(c);}
}
