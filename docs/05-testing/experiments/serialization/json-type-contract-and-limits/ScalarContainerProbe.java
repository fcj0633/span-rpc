package edu.swu.fcj.spanrpc.experiment;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.swu.fcj.spanrpc.model.*;
import edu.swu.fcj.spanrpc.model.TypeShape.*;

import java.io.*;
import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;

import static com.fasterxml.jackson.core.JsonToken.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** S/A/K: candidate value rules for limited fixtures. No production codec or generic DTO binder. */
public final class ScalarContainerProbe {
    public enum Flag {
        ONE { @Override public String toString() { return "alias"; } },
        TWO
    }
    public static final class CustomList<T> extends ArrayList<T> {}
    public interface Api {
        void zero();
        void nullable(String s);
        void varargs(String... s);
        void primitive(int n);
        Void boxedVoid();
        List<Long>[] genericArray();
        ArrayList<Long>[] concreteArray();
        int[][] matrix();
        Probe.Bean[] beans();
        List<List<String>> nested();
        List<String> list();
        ArrayList<String> arrayList();
        Set<String> set();
        HashSet<String> hashSet();
        LinkedHashSet<String> linkedSet();
        Set<Double> zeros();
        Set<int[]> arraySet();
        Map<String,List<Long>> map();
        HashMap<String,String> hashMap();
        LinkedHashMap<String,String> linkedMap();
        List<Probe.Bean> beanList();
        LinkedList<String> linkedList();
        TreeSet<String> treeSet();
        TreeMap<String,String> treeMap();
        SortedSet<String> sorted();
        Collection<String> collection();
        CustomList<String> custom();
        List raw();
        List<?> wildcard();
        Map<Integer,String> complexKey();
        List<Number> unknownElement();
    }

    static final MethodCatalog CATALOG = MethodCatalog.inspect(Api.class);
    static TypeShape root(String name) {
        return CATALOG.entries().values().stream().filter(m -> m.signature().methodName().equals(name))
                .findFirst().orElseThrow().canonicalView().returnType();
    }
    static List<TypeShape> params(String name) {
        return CATALOG.entries().values().stream().filter(m -> m.signature().methodName().equals(name))
                .findFirst().orElseThrow().canonicalView().parameterTypes();
    }
    static final Map<Class<?>,Class<?>> BOX = Map.of(boolean.class, Boolean.class, byte.class, Byte.class,
            short.class, Short.class, int.class, Integer.class, long.class, Long.class,
            char.class, Character.class, float.class, Float.class, double.class, Double.class);
    static final Set<Class<?>> SCALARS = Set.copyOf(BOX.values());
    static final Map<Class<?>,Class<?>> RECOVER = Map.of(List.class, ArrayList.class, ArrayList.class, ArrayList.class,
            Set.class, LinkedHashSet.class, HashSet.class, LinkedHashSet.class, LinkedHashSet.class, LinkedHashSet.class,
            Map.class, LinkedHashMap.class, HashMap.class, LinkedHashMap.class, LinkedHashMap.class, LinkedHashMap.class);
    static final JsonFactory JSON = JsonFactory.builder()
            .disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES)
            .disable(JsonFactory.Feature.INTERN_FIELD_NAMES)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32)
                    .maxNameLength(65536).maxStringLength(65536).maxNumberLength(32).build())
            .disable(StreamWriteFeature.AUTO_CLOSE_CONTENT).build();

    static void check(boolean ok, String reason) { if (!ok) throw new AssertionError(reason); }
    static void need(boolean ok, String reason) throws IOException { if (!ok) throw new IOException(reason); }
    interface Action { void run() throws Exception; }
    static void reject(String reason, Action action) throws Exception {
        try { action.run(); }
        catch (IOException ex) {
            check(reason.equals(ex.getMessage()) || reason.equals(ex.getClass().getSimpleName()),
                    "expected " + reason + ", got " + ex);
            return;
        }
        throw new AssertionError("accepted " + reason);
    }
    static TypeShape named(Class<?> cls) { return new Named(cls); }
    static Class<?> raw(TypeShape shape) throws IOException {
        return switch (shape) {
            case Named n -> n.type();
            case Parameterized p -> p.rawClass();
            case TypeShape.Array a -> raw(a.component()).arrayType();
            default -> throw new IOException("declaration");
        };
    }
    static Class<?> boxed(Class<?> c) { return BOX.getOrDefault(c,c); }
    static void admit(TypeShape shape) throws IOException {
        if (shape instanceof TypeShape.Array a) { admit(a.component()); return; }
        if (shape instanceof Parameterized p) {
            need(RECOVER.containsKey(p.rawClass()) && p.owner() == null, "declaration");
            if (Map.class.isAssignableFrom(p.rawClass())) {
                need(p.arguments().size() == 2 && p.arguments().getFirst().equals(named(String.class)), "declaration");
                admit(p.arguments().get(1));
            } else {
                need(p.arguments().size() == 1, "declaration");
                admit(p.arguments().getFirst());
            }
            return;
        }
        need(shape instanceof Named, "declaration");
        Class<?> c = raw(shape);
        need(SCALARS.contains(boxed(c)) || c == String.class || c == Flag.class || c == Probe.Bean.class, "declaration");
    }

    record Limits(int depth, int items, int values, int chars) {}
    static final Limits FULL = new Limits(32,4096,16384,65536);
    static final class Trial {
        final Limits limits;
        int remaining;
        int arrays, beans, scalarValues;
        final Set<Object> path = Collections.newSetFromMap(new IdentityHashMap<>());
        Trial(Limits limits) { this.limits=limits; remaining=limits.values(); }
        void charge() throws IOException { need(remaining > 0,"values"); remaining--; }
        void enter(int depth) throws IOException { need(depth <= limits.depth(),"depth"); }
        void item(int index) throws IOException { need(index < limits.items(),"items"); }
        String text(JsonParser p) throws IOException {
            need(p.currentToken() == VALUE_STRING, "string");
            String s = p.getText();
            need(s.length() <= limits.chars(), "chars");
            return s;
        }
        Object readScalar(JsonParser p, Class<?> c) throws IOException {
            scalarValues++;
            Class<?> t = boxed(c);
            if (t == String.class) return text(p);
            if (t.isEnum()) {
                try { return Flag.valueOf(text(p)); }
                catch (IllegalArgumentException e) { throw new IOException("enum"); }
            }
            if (t == Boolean.class) {
                need(p.currentToken() == VALUE_TRUE || p.currentToken() == VALUE_FALSE, "boolean");
                return p.getBooleanValue();
            }
            if (t == Float.class || t == Double.class) {
                need(p.currentToken() == VALUE_NUMBER_FLOAT, "decimal");
                String s = p.getText();
                need(s.length()<=32,"number-length");
                Number n;
                if (t == Float.class) n = Float.valueOf(s);
                else n = Double.valueOf(s);
                need(Double.isFinite(n.doubleValue()) && n.toString().equals(s), "float");
                return n;
            }
            need(p.currentToken() == VALUE_NUMBER_INT, "integer");
            String s = p.getText();
            need(s.length()<=32,"number-length");
            try {
                if (t == Byte.class) return Byte.valueOf(s);
                if (t == Short.class) return Short.valueOf(s);
                if (t == Integer.class) return Integer.valueOf(s);
                if (t == Long.class) return Long.valueOf(s);
                if (t == Character.class) {
                    int n = Integer.parseInt(s);
                    need(n>=0 && n<=65535,"char");
                    return (char)n;
                }
            } catch (NumberFormatException e) { throw new IOException("range"); }
            throw new AssertionError(t);
        }
        void writeScalar(JsonGenerator g, Class<?> c, Object value) throws IOException {
            Class<?> t = boxed(c);
            if (t.isEnum()) {
                need(value instanceof Enum<?> e && e.getDeclaringClass() == t, "type");
                g.writeString(((Enum<?>)value).name());
                return;
            }
            need(value.getClass() == t, "type");
            if (value instanceof String s) {
                need(s.length()<=limits.chars(),"chars"); g.writeString(s);
            } else if (value instanceof Boolean b) g.writeBoolean(b);
            else if (value instanceof Character ch) g.writeNumber((int)ch);
            else if (value instanceof Number n) {
                if (t == Float.class || t == Double.class) need(Double.isFinite(n.doubleValue()), "float");
                g.writeNumber(n.toString());
            } else throw new AssertionError(t);
            scalarValues++;
        }
        // Small segmented temporary storage. Allocate the target array only after the closing token.
        final class ArraySlots {
            final List<Object[]> chunks = new ArrayList<>();
            int size;
            void add(Object value) {
                if (size%128==0) chunks.add(new Object[Math.min(128,limits.items()-size)]);
                chunks.getLast()[size%128] = value;
                size++;
            }
            Object finish(Class<?> component) {
                Object result = Array.newInstance(component,size);
                arrays++;
                for(int i=0;i<size;i++) Array.set(result,i,chunks.get(i/128)[i%128]);
                return result;
            }
        }
        Object read(JsonParser p, TypeShape t, int depth) throws IOException {
            charge();
            Class<?> c = raw(t);
            if (p.currentToken() == VALUE_NULL) { need(!c.isPrimitive(),"null"); return null; }
            if (t instanceof TypeShape.Array a) {
                enter(depth);
                need(p.currentToken()==START_ARRAY,"array");
                var slots = new ArraySlots();
                while(p.nextToken()!=END_ARRAY) {
                    item(slots.size);
                    slots.add(read(p,a.component(),depth+1));
                }
                return slots.finish(raw(a.component()));
            }
            if (t instanceof Parameterized a) {
                enter(depth);
                need(p.currentToken()==START_ARRAY,"array");
                if (Map.class.isAssignableFrom(c)) {
                    var result = new LinkedHashMap<String,Object>();
                    int i=0;
                    while(p.nextToken()!=END_ARRAY) {
                        item(i++);
                        String k = (String)read(p,a.arguments().getFirst(),depth+1);
                        need(k!=null,"key");
                        need(!result.containsKey(k),"duplicate-key");
                        need(p.nextToken()!=END_ARRAY,"odd");
                        result.put(k,read(p,a.arguments().get(1),depth+1));
                    }
                    return result;
                }
                Collection<Object> result = Set.class.isAssignableFrom(c) ? new LinkedHashSet<>() : new ArrayList<>();
                int i=0;
                while(p.nextToken()!=END_ARRAY) {
                    item(i++);
                    need(result.add(read(p,a.arguments().getFirst(),depth+1)),"duplicate-set");
                }
                return result;
            }
            if (c == Probe.Bean.class) {
                enter(depth); item(0);
                need(p.currentToken()==START_OBJECT,"bean");
                need(remaining>0,"values");
                need(p.nextToken()==FIELD_NAME && p.currentName().equals("id"),"property");
                p.nextToken();
                int id=(int)read(p,named(int.class),depth+1);
                need(p.nextToken()==END_OBJECT,"property");
                var bean = new Probe.Bean(); bean.setId(id); beans++;
                return bean;
            }
            return readScalar(p,c);
        }
        void write(JsonGenerator g, TypeShape t, Object value, int depth) throws IOException {
            charge();
            Class<?> c = raw(t);
            if(value==null){need(!c.isPrimitive(),"null");g.writeNull();return;}
            if (t instanceof TypeShape.Array || t instanceof Parameterized || c==Probe.Bean.class) {
                enter(depth);
                need(c.isInstance(value),"type");
                need(path.add(value),"cycle");
                try {
                    if (t instanceof TypeShape.Array a) {
                        g.writeStartArray();
                        for(int i=0;i<Array.getLength(value);i++) {
                            item(i);
                            write(g,a.component(),Array.get(value,i),depth+1);
                        }
                        g.writeEndArray();
                    } else if(t instanceof Parameterized a) {
                        g.writeStartArray();
                        int i=0;
                        if(value instanceof Map<?,?> map) {
                            var keys=new HashSet<String>();
                            for(var entry:map.entrySet()){
                                item(i++);
                                Object k=entry.getKey();
                                need(k instanceof String,"key");
                                need(keys.add((String)k),"duplicate-key");
                                write(g,a.arguments().getFirst(),k,depth+1);
                                write(g,a.arguments().get(1),entry.getValue(),depth+1);
                            }
                        } else {
                            var set = value instanceof Set<?> ? new HashSet<>() : null;
                            for(var v:(Collection<?>)value) {
                                item(i++);
                                write(g,a.arguments().getFirst(),v,depth+1);
                                if(set!=null) need(set.add(v),"duplicate-set"); // after checking its complete value
                            }
                        }
                        g.writeEndArray();
                    } else {
                        need(value.getClass()==c,"subtype");
                        item(0); need(remaining>0,"values");
                        g.writeStartObject(); g.writeFieldName("id");
                        write(g,named(int.class),((Probe.Bean)value).getId(),depth+1);
                        g.writeEndObject();
                    }
                } finally { path.remove(value); }
            } else writeScalar(g,c,value);
        }
        String encode(TypeShape t,Object v) throws IOException {
            admit(t);
            var sink = new Probe.Sink(131072);
            try(var g=JSON.createGenerator(sink)) { write(g,t,v,1); }
            finally { check(path.isEmpty(),"path cleanup"); }
            return new String(sink.data,0,sink.used,UTF_8);
        }
        JsonParser reader(String s) throws IOException {
            return JSON.createParser(new InputStreamReader(new ByteArrayInputStream(s.getBytes(UTF_8)),UTF_8.newDecoder()));
        }
        Object decode(TypeShape t,String s) throws IOException {
            admit(t);
            try(var p=reader(s)) {
                need(p.nextToken()!=null,"missing");
                Object v=read(p,t,1);
                need(p.nextToken()==null,"trailing");
                return v;
            }
        }
        String args(List<TypeShape> types,Object[] vals) throws IOException {
            for(var t:types) admit(t);
            need(vals.length==types.size(),"arity");
            charge(); enter(1);
            var sink=new Probe.Sink(131072);
            try(var g=JSON.createGenerator(sink)) {
                g.writeStartArray();
                for(int i=0;i<vals.length;i++){item(i);write(g,types.get(i),vals[i],2);}
                g.writeEndArray();
            }
            return new String(sink.data,0,sink.used,UTF_8);
        }
        Object[] args(List<TypeShape> types,String s) throws IOException {
            for(var t:types) admit(t);
            charge();enter(1);
            try(var p=reader(s)){
                need(p.nextToken()==START_ARRAY,"array");
                Object[] result=new Object[types.size()];
                int count=0;
                while(p.nextToken()!=END_ARRAY){
                    need(count<types.size(),"arity");item(count);
                    result[count]=read(p,types.get(count),2);count++;
                }
                need(count==types.size(),"arity");need(p.nextToken()==null,"trailing");
                return result;
            }
        }
    }
    static Trial trial(){return new Trial(FULL);}
    static Object round(TypeShape t,Object v)throws IOException {return trial().decode(t,trial().encode(t,v));}
    static void equal(Object a,Object b,String msg){ check(Objects.deepEquals(a,b),msg); }
    static void wrong(TypeShape t,String s,String reason)throws Exception {reject(reason,()->trial().decode(t,s));}

    static void scalars() throws Exception {
        var values=Map.<Class<?>,List<?>>of(boolean.class,List.of(false,true),
                byte.class,List.of(Byte.MIN_VALUE,(byte)0,Byte.MAX_VALUE),
                short.class,List.of(Short.MIN_VALUE,(short)0,Short.MAX_VALUE),
                int.class,List.of(Integer.MIN_VALUE,0,Integer.MAX_VALUE),
                long.class,List.of(Long.MIN_VALUE,0L,Long.MAX_VALUE,9007199254740993L),
                char.class,List.of((char)0,'中',(char)0xd800,(char)0xdfff,(char)65535),
                float.class,List.of(-Float.MAX_VALUE,-Float.MIN_VALUE,-Float.MIN_NORMAL,Float.MIN_VALUE,Float.MIN_NORMAL,-0.0f,0.0f,Float.MAX_VALUE),
                double.class,List.of(-Double.MAX_VALUE,-Double.MIN_VALUE,-Double.MIN_NORMAL,Double.MIN_VALUE,Double.MIN_NORMAL,-0.0d,0.0d,Double.MAX_VALUE));
        int samples=0;
        for(var row:values.entrySet()) {
            for(Class<?> c:List.of(row.getKey(),boxed(row.getKey()))) {
                for(Object v:row.getValue()){equal(round(named(c),v),v,c.getName());samples++;}
                Object bad = c==String.class ? 1 : "x";
                reject("type",()->trial().encode(named(c),bad));
            }
            wrong(named(row.getKey()),"null","null");
            reject("null",()->trial().encode(named(row.getKey()),null));
            check(round(named(boxed(row.getKey())),null)==null,"wrapper null");
            TypeShape number=named(row.getKey());
            if(row.getKey()!=boolean.class) wrong(number,"\"1\"",row.getKey()==float.class||row.getKey()==double.class?"decimal":"integer");
            else wrong(number,"1","boolean");
        }
        for(var c:List.of(byte.class,Byte.class,short.class,Short.class,int.class,Integer.class,long.class,Long.class)){
            String[] bad = boxed(c)==Byte.class?new String[]{"-129","128","255"}:
                    boxed(c)==Short.class?new String[]{"-32769","32768"}:
                    boxed(c)==Integer.class?new String[]{"-2147483649","2147483648"}:
                    new String[]{"-9223372036854775809","9223372036854775808"};
            for(String s:bad) wrong(named(c),s,"range");
            wrong(named(c),"1.0","integer");
        }
        check(round(named(long.class),9007199254740993L).equals(9007199254740993L),"beyond binary53");
        check(trial().decode(named(int.class),"-0").equals(0),"integer -0");
        for(var c:List.of(char.class,Character.class)){wrong(named(c),"-1","char");wrong(named(c),"65536","char");}
        for(int base=0;base<65536;base+=4096) {
            char[] part=new char[4096];for(int j=0;j<part.length;j++)part[j]=(char)(base+j);
            equal(round(new TypeShape.Array(named(char.class)),part),part,"all char codes");
        }
        for(var c:List.of(float.class,Float.class,double.class,Double.class)){
            for(String s:List.of("1","1.00","1e0","-0","1e999","1e-999","1.0000000000000001"))
                wrong(named(c),s,s.equals("1")||s.equals("-0")?"decimal":"float");
            boolean f=boxed(c)==Float.class;
            for(int i=0;i<3;i++){
                Object n;
                if(f)n=List.of(Float.NaN,Float.POSITIVE_INFINITY,Float.NEGATIVE_INFINITY).get(i);
                else n=List.of(Double.NaN,Double.POSITIVE_INFINITY,Double.NEGATIVE_INFINITY).get(i);
                reject("float",()->trial().encode(named(c),n));
            }
            wrong(named(c),"\"NaN\"","decimal");
        }
        String codes="a\0\n中"+(char)0xd800+"x"+(char)0xdc00+"😀";
        equal(round(named(String.class),codes),codes,"UTF16 code units");
        equal(new Trial(new Limits(1,1,1,2)).decode(named(String.class),"\"😀\""),"😀","two UTF16 units");
        reject("chars",()->new Trial(new Limits(1,1,1,1)).decode(named(String.class),"\"😀\""));
        reject("chars",()->new Trial(new Limits(1,1,1,1)).encode(named(String.class),"😀"));
        equal(round(named(String.class),"a".repeat(65536)),"a".repeat(65536),"string exact");
        reject("chars",()->trial().encode(named(String.class),"a".repeat(65537)));
        try { trial().decode(named(String.class),"\""+ "a".repeat(65537)+"\""); throw new AssertionError("string cap"); }
        catch(IOException e){check(e.getMessage().equals("chars")||e.getClass().getSimpleName().equals("StreamConstraintsException"),"string cap cause");}
        equal(round(named(Flag.class),Flag.ONE),Flag.ONE,"enum subclass");
        check(trial().encode(named(Flag.class),Flag.ONE).equals("\"ONE\""),"enum name");
        wrong(named(Flag.class),"\"alias\"","enum");wrong(named(Flag.class),"\"UNKNOWN\"","enum");wrong(named(Flag.class),"0","string");
        reject("type",()->trial().encode(named(Flag.class),Thread.State.NEW));
        wrong(named(String.class),"1","string");
        reject("type",()->trial().encode(named(String.class),1));
        check(round(named(Flag.class),null)==null && round(named(String.class),null)==null,"null refs");
        var mapper=new ObjectMapper();
        System.out.println("S Databind byte255="+mapper.readValue("255",Byte.class)
                +" int1.5="+mapper.readValue("1.5",Integer.class)
                +" float1e0="+mapper.readValue("1e0",Float.class)
                +" primitiveNull="+mapper.readValue("null",int.class)
                +" char="+mapper.readValue("\"a\"",char.class));
        try(var p=trial().reader("255")){
            p.nextToken();
            check(p.getByteValue()==-1,"Jackson Core convenience byte");
            System.out.println("S Core getByteValue(255)="+p.getByteValue());
        }
        check(new BigDecimal("1e0").compareTo(new BigDecimal("1.0"))==0,"equivalent decimal");
        System.out.println("S primitive/wrapper samples="+samples+"; char=65536; finite extremes/-0 exact; nonfinite and noncanonical rejected");
    }


    static void arrays() throws Exception {
        for(Object a:List.of(new boolean[]{true,false},new byte[]{-128,0,127},new short[]{-2,32767},
                new int[]{Integer.MIN_VALUE,Integer.MAX_VALUE},new long[]{Long.MIN_VALUE,Long.MAX_VALUE},
                new char[]{0,'中',0xd800,0xdfff,65535},new float[]{-0.0f,Float.MIN_VALUE},
                new double[]{-0.0d,Double.MAX_VALUE},new Boolean[]{true,null},new Byte[]{1,null},
                new Short[]{1,null},new Integer[]{1,null,3},new Long[]{1L,null},new Character[]{'a',null},
                new Float[]{-0.0f,null},new Double[]{0.0d,null},new String[]{"",null},new Flag[]{Flag.ONE,null},
                new int[][]{{1,2},null,{}})){
            Class<?> c=a.getClass();
            TypeShape t=arrayShape(c);
            Object back=round(t,a);
            check(back.getClass()==c,"array class");equal(back,a,"array contents");
        }
        byte[] allBytes=new byte[256];for(int i=0;i<256;i++)allBytes[i]=(byte)i;
        equal(round(arrayShape(byte[].class),allBytes),allBytes,"signed byte array all values");
        @SuppressWarnings("unchecked") List<Long>[] input=(List<Long>[])new ArrayList<?>[]{new ArrayList<>(List.of(3L,4L))};
        Object recovered=round(root("genericArray"),input);
        check(recovered.getClass()==List[].class&&((List<?>[])recovered)[0].getFirst() instanceof Long,"generic array");
        Object concrete=round(root("concreteArray"),input);
        check(concrete.getClass()==ArrayList[].class,"concrete array");
        reject("type",()->trial().encode(root("genericArray"),new Object[]{List.of(1L)}));
        @SuppressWarnings("unchecked") List<Long>[] polluted=(List<Long>[])new List<?>[]{List.of("1")};
        reject("type",()->trial().encode(root("genericArray"),polluted));
        wrong(root("genericArray"),"[[\"1\"]]","integer");
        wrong(arrayShape(int[].class),"[null]","null");
        reject("type",()->trial().encode(arrayShape(int[].class),new long[]{1}));
        check(((Probe.Bean[])round(root("beans"),new Probe.Extra[]{null})).getClass()==Probe.Bean[].class,"null covariant");
        reject("subtype",()->trial().encode(root("beans"),new Probe.Extra[]{new Probe.Extra()}));

        var exact=new Trial(new Limits(32,129,130,64));
        int[] a=new int[129];
        String wire=trial().encode(arrayShape(int[].class),a);
        equal(exact.decode(arrayShape(int[].class),wire),a,"two segments");
        check(exact.arrays==1,"one final array");
        var shortItems=new Trial(new Limits(32,128,130,64));
        reject("items",()->shortItems.decode(arrayShape(int[].class),wire));
        check(shortItems.arrays==0&&shortItems.scalarValues==128,"reject before target");
        var shortValues=new Trial(new Limits(32,129,129,64));
        reject("values",()->shortValues.decode(arrayShape(int[].class),wire));
        check(shortValues.arrays==0&&shortValues.scalarValues==128,"value cap before target");
        reject("items",()->new Trial(new Limits(32,128,130,64)).encode(arrayShape(int[].class),a));
        reject("values",()->new Trial(new Limits(32,129,129,64)).encode(arrayShape(int[].class),a));
        equal(round(root("matrix"),new int[][]{{1},null,{}}),new int[][]{{1},null,{}},"ragged");
        reject("depth",()->new Trial(new Limits(1,5,8,64)).decode(root("matrix"),"[[1]]"));

        check(root("zero").equals(named(void.class)) && root("boxedVoid").equals(named(Void.class)),"void shapes");
        reject("declaration",()->trial().decode(root("boxedVoid"),"null"));
        reject("declaration",()->trial().decode(root("zero"),"null"));
        String zero=trial().args(params("zero"),new Object[]{});
        String nul=trial().args(params("nullable"),new Object[]{null});
        String empty=trial().args(params("varargs"),new Object[]{new String[0]});
        check(zero.equals("[]")&&nul.equals("[null]")&&empty.equals("[[]]"),"envelopes");
        check(trial().args(params("zero"),zero).length==0&&trial().args(params("nullable"),nul)[0]==null,"round args");
        equal(trial().args(params("varargs"),empty)[0],new String[0],"varargs array");
        reject("arity",()->trial().args(params("varargs"),"[[],\"b\"]"));
        reject("arity",()->trial().args(params("zero"),"[null]"));
        reject("null",()->trial().args(params("primitive"),"[null]"));
        checkVoid(root("zero"),"");
        reject("void",()->checkVoid(root("zero"),"null"));
        reject("void",()->checkVoid(named(String.class),""));
        check(trial().decode(named(String.class),"null")==null,"VALUE null");
        wrong(named(String.class),"","missing");
        System.out.println("A all primitive arrays; ragged, generic and covariant arrays; 129 segments target=1, E/N short target=0; zero/null/varargs distinct");
    }
    static void checkVoid(TypeShape result,String body)throws IOException {
        need(result.equals(named(void.class))&&body.isEmpty(),"void");
    }
    static TypeShape arrayShape(Class<?> c){return c.isArray()?new TypeShape.Array(arrayShape(c.componentType())):named(c);}
    static void containers() throws Exception {
        var list=new ArrayList<>(Arrays.asList("a",null,"a"));
        var hashSet=new LinkedHashSet<>(Arrays.asList("a",null,"b"));
        var hashMap=new LinkedHashMap<String,String>();hashMap.put("x",null);hashMap.put("y","z");
        for(String name:List.of("list","arrayList","set","hashSet","linkedSet","hashMap","linkedMap")){
            TypeShape t=root(name);
            Object value=List.class.isAssignableFrom(raw(t))?list:Set.class.isAssignableFrom(raw(t))?hashSet:hashMap;
            Object back=round(t,value);
            check(back.getClass()==RECOVER.get(raw(t)) && raw(t).isInstance(back),"assignable "+name);
            check(Api.class.getMethod(name).getReturnType().isInstance(back),"declared method result "+name);
            equal(back,value,"container "+name);
        }
        var map = new LinkedHashMap<String,List<Long>>();
        map.put("null",null);map.put("@type",List.of(1L,1L));map.put(""+(char)0xd800,Arrays.asList(2L,null));
        Object mapBack=round(root("map"),map);
        check(mapBack.getClass()==LinkedHashMap.class,"Map recovery class");
        equal(mapBack,map,"key units, null values, list repeat");
        wrong(root("map"),"[null,[]]","key");
        wrong(root("map"),"[1,[]]","string");
        wrong(root("map"),"[\"a\"]","odd");
        wrong(root("map"),"[\"a\",null,\"\\u0061\",[\"not a number\"]]","duplicate-key");
        wrong(root("map"),"{\"a\":[]}","array");
        var duplicateMap=new IdentityHashMap<String,List<Long>>();
        duplicateMap.put(new String("x"),null);duplicateMap.put(new String("x"),List.of(1L));
        reject("duplicate-key",()->trial().encode(root("map"),duplicateMap));
        var nullKey=new HashMap<String,List<Long>>();nullKey.put(null,List.of());
        reject("key",()->trial().encode(root("map"),nullKey));
        wrong(root("set"),"[\"x\",\"x\"]","duplicate-set");
        wrong(root("set"),"[null,null]","duplicate-set");
        var identitySet=Collections.newSetFromMap(new IdentityHashMap<String,Boolean>());
        identitySet.add(new String("x"));identitySet.add(new String("x"));
        reject("duplicate-set",()->trial().encode(root("set"),identitySet));
        equal(round(root("zeros"),Set.of(-0.0,0.0)),Set.of(-0.0,0.0),"signed zero membership");
        wrong(root("zeros"),"[-0.0,-0.0]","duplicate-set");
        var arraySet=new LinkedHashSet<int[]>();arraySet.add(new int[]{1});arraySet.add(new int[]{1});
        var back=(Set<?>)round(root("arraySet"),arraySet);
        check(back.size()==2&&back.stream().allMatch(a->Arrays.equals((int[])a,new int[]{1})),"array identity equality");

        for(String unsupported:List.of("linkedList","treeSet","treeMap","sorted","collection","custom","raw","wildcard","complexKey","unknownElement")){
            reject("declaration",()->trial().decode(root(unsupported),"null"));
            reject("declaration",()->trial().encode(root(unsupported),null));
        }
        var same=List.of("shared");
        equal(round(root("nested"),List.of(same,same)),List.of(same,same),"shared by value");
        var cycle=new ArrayList<Object>();cycle.add(cycle);
        reject("cycle",()->trial().encode(root("nested"),cycle));

        var exact=new Trial(new Limits(2,2,5,64));
        Object restored=exact.decode(root("map"),"[\"a\",null,\"b\",[]]");
        check(((Map<?,?>)restored).size()==2 && exact.remaining==0,"map pair count");
        var exactWrite=new Trial(new Limits(2,2,5,64));
        check(exactWrite.encode(root("map"),restored).equals("[\"a\",null,\"b\",[]]")&&exactWrite.remaining==0,"map exact write");
        reject("items",()->new Trial(new Limits(2,1,5,64)).encode(root("map"),restored));
        reject("values",()->new Trial(new Limits(2,2,4,64)).encode(root("map"),restored));
        reject("values",()->new Trial(new Limits(2,2,4,64)).decode(root("map"),"[\"a\",null,\"b\",[]]"));
        var limited=new Trial(new Limits(2,1,5,64));
        reject("items",()->limited.decode(root("map"),"[\"a\",null,\"b\",[\"wrong\"]]"));
        check(limited.scalarValues==1,"stop before second key");
        var oneBean=new Trial(new Limits(3,1,8,64));
        reject("items",()->oneBean.decode(root("beanList"),"[{\"id\":1},{\"id\":2}]"));
        check(oneBean.beans==1,"stop before second bean");
        var duplicate=new Trial(FULL);
        reject("duplicate-key",()->duplicate.decode(root("map"),"[\"a\",null,\"a\",[\"wrong\"]]"));
        check(duplicate.scalarValues==2,"duplicate checked before value");
        var m=new ObjectMapper();
        System.out.println("K Databind duplicate set/map: "+m.readValue("[\"a\",\"a\"]",Set.class)+" / "+m.readValue("{\"k\":null,\"k\":1}",Map.class));
        System.out.println("K Databind defaults: "+m.readValue("[]",List.class).getClass().getSimpleName()
                +"/"+m.readValue("[]",Set.class).getClass().getSimpleName()
                +"/"+m.readValue("{}",Map.class).getClass().getSimpleName());
        System.out.println("K standard concrete declarations=5 and interfaces=3; 10 unsupported types; identity duplicates rejected, array identity and signed zero preserved; limits verified");
    }
    static void concurrent()throws Exception {
        try(var pool=Executors.newFixedThreadPool(4)){
            var barrier=new CyclicBarrier(4);
            var futures=new ArrayList<Future<Void>>();
            for(int i=0;i<4;i++){
                int base=i*100;
                futures.add(pool.submit(()->{
                    barrier.await(10,TimeUnit.SECONDS);
                    for(int j=0;j<100;j++){
                        wrong(root("map"),"[\"a\",null,\"a\",[]]","duplicate-key");
                        long n=base+j;
                        equal(round(root("map"),Map.of("id",List.of(n))),Map.of("id",List.of(n)),"parallel");
                    }
                    return null;
                }));
            }
            for(var f:futures)f.get(30,TimeUnit.SECONDS);
        }
        System.out.println("K parallel=4x100 invalid/valid pairs");
    }
    public static void main(String[] args)throws Exception {
        check(Runtime.version().feature()==21 && JSON.version().toString().equals("2.21.10"),"baseline");
        scalars();arrays();containers();concurrent();
    }
}
